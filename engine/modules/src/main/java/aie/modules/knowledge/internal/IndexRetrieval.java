package aie.modules.knowledge.internal;

import aie.core.LogContext;
import aie.core.gateway.api.Embeddings;
import aie.core.gateway.api.Gateway;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.Applications;
import aie.core.trust.api.DataClass;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.api.Retrieval;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.SearchPort;
import aie.ports.SearchPort.Hit;
import aie.ports.SearchPort.Which;
import aie.ports.Tx;
import aie.ports.VectorStorePort;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * {@link Retrieval} by the words of a question and by what it means (blueprint 11.2). Each finds pieces of its own, which are
 * merged by the places they take. A question without a vector, as while the model is down or the tenant's budget is spent, is
 * searched for by its words, and so is a document that has no vectors yet (ADR-0006).
 *
 * <p>Neither index takes part in a transaction, so what they find is looked up in the
 * documents, and only what is of the version that is searchable now is returned: nothing of a removed document, nor of one
 * version beside another. What is not searchable is left out of the next search, however many pieces it has in the index.
 */
public final class IndexRetrieval implements Retrieval {

    private static final Logger LOG = LoggerFactory.getLogger(IndexRetrieval.class);

    private static final String READ = """
            SELECT hit.place, b.external_id AS knowledge_base, d.external_id, v.title, v.url, v.locale, v.version, v.data_class,
                c.content
            FROM (VALUES %s) AS hit (place, document_id, version, position)
            JOIN knowledge_documents d ON d.document_id = hit.document_id AND d.searchable_version = hit.version
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
                    AND b.removed_at IS NULL
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.searchable_version
            JOIN knowledge_chunks c
                ON c.tenant_id = v.tenant_id AND c.document_id = v.document_id AND c.version = v.version AND c.position = hit.position
            WHERE d.tenant_id = ? AND d.application_id = ?
            ORDER BY hit.place
            """;
    private static final String HIT = "(?::integer, ?, ?::integer, ?::integer)";
    /**
     * Those of the named knowledge bases that are there, and whether a search would find anything in each. Both tables are asked
     * for the caller's IDs, not one for the other's: the older one sorts its IDs by language and the newer by bytes, and its
     * index would not serve a comparison of the two.
     */
    private static final String BASES = """
            SELECT b.external_id, b.knowledge_base_id, EXISTS (
                    SELECT FROM knowledge_documents d
                    WHERE d.tenant_id = ? AND d.application_id = ? AND d.knowledge_base_id = b.knowledge_base_id
                        AND d.searchable_version IS NOT NULL) AS has_any
            FROM knowledge_bases b
            WHERE b.tenant_id = ? AND b.application_id = ? AND b.external_id = ANY (string_to_array(?, ' ')) AND b.removed_at IS NULL
            """;
    /** The versions that these documents have searchable now. */
    private static final String SEARCHABLE = """
            SELECT d.document_id, d.searchable_version FROM knowledge_documents d
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
                    AND b.removed_at IS NULL
            WHERE d.tenant_id = ? AND d.application_id = ? AND d.document_id = ANY (string_to_array(?, ' '))
                AND d.searchable_version IS NOT NULL
            """;
    /** How many of the best pieces of each search count. */
    private static final int CANDIDATES = 50;
    /**
     * A piece in place n of a search counts 1/(2 + n), which is how reciprocal rank fusion merges searches whose scores do
     * not compare (Cormack and others, 2009), and what a question means counts twice as much as its words do. So the first
     * piece that the words alone find, such as an article's number or a document that has no vectors yet, comes fourth or
     * before. With the 60 that is usual, which is meant for lists of a thousand, it would come after all 50 that mean
     * something. Over a shop's 90 questions the right document is among the first five 90 times, and 88 times with 60 (V-5).
     */
    private static final int RANK = 2;
    private static final int OF_MEANING = 2;
    /** How long a question waits for its vector. A model takes a fraction of a second. */
    private static final Duration FOR_THE_VECTOR = Duration.ofSeconds(2);
    /** How many searches one question takes at most, and how long after the first one more may begin. */
    private static final int TRIES = 5;
    private static final Duration TRYING = Duration.ofSeconds(3);

    private final DatabasePort database;
    private final Applications applications;
    private final SearchPort index;
    private final VectorStorePort vectors;
    private final Optional<Embeddings> embeddings;
    private final List<String> dataClasses;

    /**
     * @param index finds by words
     * @param vectors finds by meaning
     * @param embeddings makes the vector of a question, or empty where the region offers none
     * @param ceiling the highest class that a model which answers may read
     */
    public IndexRetrieval(DatabasePort database, Applications applications, SearchPort index, VectorStorePort vectors,
            Optional<Embeddings> embeddings, DataClass ceiling) {
        this.database = database;
        this.applications = applications;
        this.index = index;
        this.vectors = vectors;
        this.embeddings = embeddings;
        this.dataClasses = Arrays.stream(DataClass.values()).filter(dataClass -> dataClass.compareTo(ceiling) <= 0)
                .map(DataClass::wireName).toList();
    }

    @Override
    public Result find(Owner caller, List<String> knowledgeBases, String question, int limit) {
        List<Base> there = bases(caller, knowledgeBases);
        // An application has the default one from the start, even while it has no row.
        Optional<String> missing = knowledgeBases.stream().filter(named -> !named.equals(KnowledgeBases.DEFAULT)
                && there.stream().noneMatch(base -> base.externalId().equals(named))).findFirst();
        return missing.isPresent() ? new Result.NoKnowledgeBase(missing.get())
                : new Result.Found(find(caller, there, question, "", null, null, limit));
    }

    @Override
    public List<Passage> find(Owner caller, List<String> knowledgeBases, Gateway.Checked question, String before, DataClass dataClass,
            int limit) {
        return find(caller, bases(caller, knowledgeBases), question.text(), before, question, dataClass, limit);
    }

    private List<Base> bases(Owner caller, List<String> named) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(BASES, row -> new Base(row.string("external_id"),
                row.string("knowledge_base_id"), row.flag("has_any")), caller.tenantId(), caller.applicationId(), caller.tenantId(),
                caller.applicationId(), String.join(" ", named)));
    }

    /**
     * @param checked the gateway's receipt for the question, or null for one that nobody has checked
     * @param asked the class of the question, or null for the application's default
     */
    private List<Passage> find(Owner caller, List<Base> bases, String text, String before, Gateway.Checked checked, DataClass asked,
            int limit) {
        // Many applications have no documents, and their questions need no model.
        List<String> searched = bases.stream().filter(Base::hasAny).map(Base::id).toList();
        if (searched.isEmpty()) {
            return List.of();
        }
        DataClass floor = asked == null ? applications.defaultDataClass(caller) : asked;
        MDC.put(LogContext.DATA_CLASS, floor.wireName());
        Embeddings.Question question = new Embeddings.Question(caller.tenantId(), caller.applicationId(), floor, text, before,
                FOR_THE_VECTOR, checked);
        List<float[]> meanings = embeddings.map(made -> vectors(made, question)).orElse(List.of());
        long start = System.nanoTime();
        Looked looked = new Looked(List.of(), Set.of(), false);
        for (int tries = 0; !looked.whole() && tries < TRIES && System.nanoTime() - start < TRYING.toNanos(); tries++) {
            Set<Which> without = looked.unpublished();
            List<List<Hit>> byWords = question.texts().stream().map(words -> index.find(caller.tenantId(), new SearchPort.Question(
                    caller.applicationId(), searched, words, Documents.PUBLIC, dataClasses, without, Math.max(limit, CANDIDATES)))).toList();
            List<List<Hit>> byMeaning = List.of();
            try {
                byMeaning = meanings.stream().map(meaning -> vectors.find(caller.tenantId(), new VectorStorePort.Question(
                        caller.applicationId(), searched, embeddings.orElseThrow().space(), meaning, Documents.PUBLIC, dataClasses,
                        without, Math.max(limit, CANDIDATES)))).toList();
            } catch (DatabaseException e) {
                LOG.warn("The vectors of {} could not be searched, so the words count alone: {}", caller.applicationId(), e.toString());
                meanings = List.of();
            }
            List<Hit> hits = merged(byWords, byMeaning, limit);
            looked = hits.isEmpty() && without.isEmpty() ? new Looked(List.of(), without, true)
                    : database.inTenantTx(caller.tenantId(), tx -> look(tx, caller, hits, without));
        }
        return looked.passages();
    }

    /** None when none can be made now, or may be. {@link Embeddings} logs why. */
    private static List<float[]> vectors(Embeddings made, Embeddings.Question question) {
        return switch (made.ofQuestion(question)) {
            case Embeddings.Vectors of -> of.vectors();
            case Embeddings.NoVectors none -> List.of();
        };
    }

    /** The best of all searches. Of two that count as much, the one that the words found, or found first, comes first. */
    static List<Hit> merged(List<List<Hit>> byWords, List<List<Hit>> byMeaning, int limit) {
        Map<Hit, Double> counts = new LinkedHashMap<>();
        byWords.forEach(hits -> count(hits, 1, counts));
        byMeaning.forEach(hits -> count(hits, OF_MEANING, counts));
        return counts.entrySet().stream().sorted(Map.Entry.<Hit, Double>comparingByValue().reversed()).limit(limit)
                .map(Map.Entry::getKey).toList();
    }

    private static void count(List<Hit> hits, int weight, Map<Hit, Double> counts) {
        for (int place = 0; place < hits.size(); place++) {
            counts.merge(hits.get(place), (double) weight / (RANK + place + 1), Double::sum);
        }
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
     * A knowledge base that is there.
     *
     * @param id the engine's own ID of it
     * @param hasAny whether any of its documents is searchable
     */
    private record Base(String externalId, String id, boolean hasAny) {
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
        return new Passage(row.string("knowledge_base"), row.string("external_id"), row.string("title"), row.string("url"),
                row.string("locale"), Math.toIntExact(row.number("version")), row.string("content"),
                DataClass.fromWireName(row.string("data_class")).orElseThrow());
    }
}
