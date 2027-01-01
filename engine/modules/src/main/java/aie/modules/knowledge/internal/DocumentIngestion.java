package aie.modules.knowledge.internal;

import aie.core.jobs.api.JobHandler;
import aie.core.trust.api.DataClass;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.SearchPort;
import aie.ports.Tx;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Takes a pushed version of a document in (blueprint 11.1): cuts it into pieces, puts them into the search index, and then
 * publishes them in place of the ones before, all in one transaction. A search returns only what is published ({@link
 * IndexRetrieval}), so it finds one version whole and never two or none.
 */
public final class DocumentIngestion implements JobHandler {

    public static final String TYPE = "document_ingestion";

    private static final String READ = """
            SELECT v.document_id, v.version, v.title, v.content, v.data_class, d.application_id
            FROM knowledge_document_versions v
            JOIN knowledge_documents d ON d.tenant_id = v.tenant_id AND d.document_id = v.document_id
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
                    AND b.removed_at IS NULL
            WHERE v.tenant_id = ? AND v.job_id = ?
            """;
    /** Holds the document until the transaction ends, as a push does, so neither comes between the other's statements. */
    private static final String HOLD = """
            SELECT version, searchable_version IS NOT DISTINCT FROM version AS searchable
            FROM knowledge_documents WHERE tenant_id = ? AND document_id = ? FOR UPDATE
            """;
    private static final String ADD_CHUNKS = """
            INSERT INTO knowledge_chunks (tenant_id, document_id, version, position, content) VALUES
            """;
    /** How many pieces one statement adds: the largest document has thousands, and a transaction ends within seconds. */
    private static final int AT_ONCE = 200;
    private static final String MAKE_SEARCHABLE = """
            UPDATE knowledge_documents SET searchable_version = ?, pieces = ? WHERE tenant_id = ? AND document_id = ?
            """;
    /** Who may see it, by which searches find it: each entry of its acl. What is not published has none. */
    private static final String LET_IN = """
            INSERT INTO knowledge_readers (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class)
            SELECT d.tenant_id, d.application_id, d.knowledge_base_id, a.reader, v.document_id, v.version, v.data_class
            FROM knowledge_documents d
            JOIN knowledge_document_versions v
                ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.searchable_version,
                unnest(v.acl) AS a (reader)
            WHERE d.tenant_id = ? AND d.document_id = ?
            """;
    /** Its pieces go with it, and so does who might see it. */
    private static final String REMOVE_BEFORE = """
            DELETE FROM knowledge_document_versions WHERE tenant_id = ? AND document_id = ? AND version < ?
            """;

    private final DatabasePort database;
    private final SearchPort index;
    private final ToLongFunction<String> tokens;
    private final Optional<DocumentVectors> vectors;

    /**
     * @param tokens counts the tokens of a text
     * @param vectors makes the vectors of what is published, or empty where the region offers none
     */
    public DocumentIngestion(DatabasePort database, SearchPort index, ToLongFunction<String> tokens,
            Optional<DocumentVectors> vectors) {
        this.database = database;
        this.index = index;
        this.tokens = tokens;
        this.vectors = vectors;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Outcome run(String tenantId, String jobId) {
        List<Version> pushed = read(tenantId, jobId);
        if (pushed.isEmpty()) {
            return Outcome.MISSING;
        }
        Version version = pushed.getFirst();
        List<String> chunks = Chunks.of(version.text(), tokens);
        try {
            index.add(tenantId, version.source(), chunks);
        } catch (DatabaseException e) {
            if (read(tenantId, jobId).isEmpty()) {
                return Outcome.MISSING; // It was removed or pushed again meanwhile, and then the index refuses it.
            }
            throw e;
        }
        Outcome published = database.inTenantTx(tenantId, tx -> publish(tx, tenantId, version, chunks));
        if (published == Outcome.DONE) {
            // Should this fail, the job runs again, finds the version published, and comes here once more.
            vectors.ifPresent(made -> made.startFor(tenantId, version.source().applicationId(), version.documentId(), version.number(),
                    version.dataClass()));
        }
        return published;
    }

    private List<Version> read(String tenantId, String jobId) {
        return database.inTenantTx(tenantId, tx -> tx.query(READ, Version::of, tenantId, jobId));
    }

    /** Nothing changes when the document was removed or pushed again meanwhile, or when another run was first. */
    private static Outcome publish(Tx tx, String tenantId, Version version, List<String> chunks) {
        List<Held> held = tx.query(HOLD, Held::of, tenantId, version.documentId());
        if (held.isEmpty() || held.getFirst().version() != version.number()) {
            return Outcome.MISSING;
        }
        if (!held.getFirst().searchable()) {
            for (int from = 0; from < chunks.size(); from += AT_ONCE) {
                add(tx, tenantId, version, chunks.subList(from, Math.min(chunks.size(), from + AT_ONCE)), from + 1);
            }
            tx.update(MAKE_SEARCHABLE, version.number(), chunks.size(), tenantId, version.documentId());
            tx.update(LET_IN, tenantId, version.documentId());
            tx.update(REMOVE_BEFORE, tenantId, version.documentId(), version.number());
        }
        return Outcome.DONE;
    }

    /** @param first the position of the first of these pieces */
    private static void add(Tx tx, String tenantId, Version version, List<String> chunks, int first) {
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            values.addAll(List.of(tenantId, version.documentId(), version.number(), first + i, chunks.get(i)));
        }
        tx.update(ADD_CHUNKS + String.join(", ", Collections.nCopies(chunks.size(), "(?, ?, ?, ?, ?)")), values.toArray());
    }

    /** @param source what the index is told of it */
    private record Version(SearchPort.Version source, String text, DataClass dataClass) {

        static Version of(Row row) {
            return new Version(new SearchPort.Version(row.string("application_id"), row.string("document_id"), row.number("version"),
                    row.string("title")), row.string("content"), DataClass.fromWireName(row.string("data_class")).orElseThrow());
        }

        String documentId() {
            return source.documentId();
        }

        long number() {
            return source.number();
        }
    }

    private record Held(long version, boolean searchable) {

        static Held of(Row row) {
            return new Held(row.number("version"), row.flag("searchable"));
        }
    }
}
