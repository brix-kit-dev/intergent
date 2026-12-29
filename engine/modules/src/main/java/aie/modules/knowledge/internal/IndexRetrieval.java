package aie.modules.knowledge.internal;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.Retrieval;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.SearchPort;
import aie.ports.SearchPort.Hit;
import aie.ports.SearchPort.Which;
import aie.ports.Tx;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@link Retrieval} by the search index. The index takes part in no transaction, so what it finds is looked up in the
 * documents, and only what is of the version that is searchable now is returned: nothing of a removed document, nor of one
 * version beside another. What is not searchable is left out of the next search, however many pieces it has in the index.
 */
public final class IndexRetrieval implements Retrieval {

    private static final String READ = """
            SELECT hit.place, d.external_id, v.title, v.url, v.locale, v.version, c.content
            FROM (VALUES %s) AS hit (place, document_id, version, position)
            JOIN knowledge_documents d ON d.document_id = hit.document_id AND d.searchable_version = hit.version
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.searchable_version
            JOIN knowledge_chunks c
                ON c.tenant_id = v.tenant_id AND c.document_id = v.document_id AND c.version = v.version AND c.position = hit.position
            WHERE d.tenant_id = ? AND d.application_id = ?
            ORDER BY hit.place
            """;
    private static final String HIT = "(?::integer, ?, ?::integer, ?::integer)";
    /** The versions that these documents have searchable now. */
    private static final String SEARCHABLE = """
            SELECT document_id, searchable_version FROM knowledge_documents
            WHERE tenant_id = ? AND application_id = ? AND document_id = ANY (string_to_array(?, ' '))
                AND searchable_version IS NOT NULL
            """;
    /** How many searches one question takes at most, and how long after the first one more may begin. */
    private static final int TRIES = 5;
    private static final Duration TRYING = Duration.ofSeconds(3);

    private final DatabasePort database;
    private final SearchPort index;
    private final List<String> dataClasses;

    /** @param ceiling the highest class that a model which answers may read */
    public IndexRetrieval(DatabasePort database, SearchPort index, DataClass ceiling) {
        this.database = database;
        this.index = index;
        this.dataClasses = Arrays.stream(DataClass.values()).filter(dataClass -> dataClass.compareTo(ceiling) <= 0)
                .map(DataClass::wireName).toList();
    }

    @Override
    public List<Passage> find(Owner caller, String question, int limit) {
        long start = System.nanoTime();
        Looked looked = new Looked(List.of(), Set.of(), false);
        for (int tries = 0; !looked.whole() && tries < TRIES && System.nanoTime() - start < TRYING.toNanos(); tries++) {
            Set<Which> without = looked.unpublished();
            List<Hit> hits = index.find(caller.tenantId(),
                    new SearchPort.Question(caller.applicationId(), question, Documents.PUBLIC, dataClasses, without, limit));
            looked = hits.isEmpty() && without.isEmpty() ? new Looked(List.of(), without, true)
                    : database.inTenantTx(caller.tenantId(), tx -> look(tx, caller, hits, without));
        }
        return looked.passages();
    }

    /**
     * What the hits say, and what to leave out of the next search. No other is needed when all of the hits are searchable
     * and none that this one left out has become so since: that would have taken the place of a version that was found before.
     */
    private static Looked look(Tx tx, Owner caller, List<Hit> hits, Set<Which> without) {
        List<Found> found = hits.isEmpty() ? List.of() : read(tx, caller, hits);
        Set<Which> unpublished = new HashSet<>(without);
        if (found.size() < hits.size()) {
            Set<Integer> places = found.stream().map(Found::place).collect(Collectors.toSet());
            for (int place = 0; place < hits.size(); place++) {
                if (!places.contains(place)) {
                    unpublished.add(new Which(hits.get(place).documentId(), hits.get(place).version()));
                }
            }
        }
        if (!unpublished.isEmpty()) {
            tx.query(SEARCHABLE, row -> new Which(row.string("document_id"), row.number("searchable_version")), caller.tenantId(),
                    caller.applicationId(), unpublished.stream().map(Which::documentId).distinct().collect(Collectors.joining(" ")))
                    .forEach(unpublished::remove);
        }
        return new Looked(found.stream().map(Found::passage).toList(), unpublished,
                found.size() == hits.size() && unpublished.equals(without));
    }

    private static List<Found> read(Tx tx, Owner caller, List<Hit> hits) {
        List<Object> values = new ArrayList<>();
        for (int place = 0; place < hits.size(); place++) {
            Hit hit = hits.get(place);
            values.addAll(List.of(place, hit.documentId(), hit.version(), hit.position()));
        }
        values.addAll(List.of(caller.tenantId(), caller.applicationId()));
        return tx.query(READ.formatted(String.join(", ", Collections.nCopies(hits.size(), HIT))),
                row -> new Found(Math.toIntExact(row.number("place")), passage(row)), values.toArray());
    }

    /**
     * What one search came to.
     *
     * @param unpublished what is in the index, but not searchable
     * @param whole whether the passages are all there are to the question, up to the limit
     */
    private record Looked(List<Passage> passages, Set<Which> unpublished, boolean whole) {
    }

    private record Found(int place, Passage passage) {
    }

    private static Passage passage(Row row) {
        return new Passage(row.string("external_id"), row.string("title"), row.string("url"), row.string("locale"),
                Math.toIntExact(row.number("version")), row.string("content"));
    }
}
