package aie.modules.knowledge.internal;

import aie.core.gateway.api.Embeddings;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.api.Jobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.VectorStorePort;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the vectors of a version that searches find (blueprint 11.1), by a job of its own that {@link DocumentIngestion}
 * starts. So a document is found by its words at once, and by what it means a little later: a model takes a second for what
 * the database does in a moment, may be down, and costs money that the tenant may have spent for this month.
 *
 * <p>Each run makes as many as one call of the model does, and keeps them. So what is paid for stays, whatever happens to
 * the next run, and between two runs the jobs of other tenants have their turn.
 */
public final class DocumentVectors implements JobHandler {

    public static final String TYPE = "document_vectors";

    private static final Logger LOG = LoggerFactory.getLogger(DocumentVectors.class);

    private static final String READ = """
            SELECT v.document_id, v.version, v.title, v.data_class, d.application_id
            FROM knowledge_vector_jobs j
            JOIN knowledge_documents d
                ON d.tenant_id = j.tenant_id AND d.document_id = j.document_id AND d.searchable_version = j.version
            JOIN knowledge_bases b
                ON b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.knowledge_base_id = d.knowledge_base_id
                    AND b.removed_at IS NULL
            JOIN knowledge_document_versions v
                ON v.tenant_id = j.tenant_id AND v.document_id = j.document_id AND v.version = j.version
            WHERE j.tenant_id = ? AND j.job_id = ?
            """;
    private static final String PIECES = """
            SELECT content FROM knowledge_chunks
            WHERE tenant_id = ? AND document_id = ? AND version = ? AND position > ? ORDER BY position LIMIT ?
            """;
    private static final String HAS_JOB = """
            SELECT job_id FROM knowledge_vector_jobs WHERE tenant_id = ? AND document_id = ? AND version = ?
            """;
    /** Adds none for a version that has one, or that is there no more. */
    private static final String ADD_JOB = """
            INSERT INTO knowledge_vector_jobs (tenant_id, document_id, version, job_id)
            SELECT v.tenant_id, v.document_id, v.version, ? FROM knowledge_document_versions v
            WHERE v.tenant_id = ? AND v.document_id = ? AND v.version = ? FOR KEY SHARE
            ON CONFLICT DO NOTHING
            """;

    /** Most runs change nothing. */
    private static final String SET_WAITS = """
            UPDATE knowledge_vector_jobs SET waits_for_budget = ? WHERE tenant_id = ? AND job_id = ? AND waits_for_budget <> ?
            """;

    private final DatabasePort database;
    private final Jobs jobs;
    private final Embeddings embeddings;
    private final VectorStorePort store;

    public DocumentVectors(DatabasePort database, Jobs jobs, Embeddings embeddings, VectorStorePort store) {
        this.database = database;
        this.jobs = jobs;
        this.embeddings = embeddings;
        this.store = store;
    }

    /**
     * Starts the job of a version, unless it has one. One of a class that the model does not take has a job too, which waits:
     * the host may say at any time that the document is of a lower class.
     */
    void startFor(String tenantId, String applicationId, String documentId, long version) {
        if (!database.inTenantTx(tenantId, tx -> tx.query(HAS_JOB, row -> row.string("job_id"), tenantId, documentId, version))
                .isEmpty()) {
            return;
        }
        Owner application = new Owner(null, tenantId, applicationId);
        String jobId = jobs.start(application, TYPE);
        if (database.inTenantTx(tenantId, tx -> tx.update(ADD_JOB, jobId, tenantId, documentId, version)) == 0) {
            jobs.cancel(application, jobId);
        }
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Outcome run(String tenantId, String jobId) {
        List<Version> searchable = read(tenantId, jobId);
        if (searchable.isEmpty()) {
            return Outcome.MISSING;
        }
        Version version = searchable.getFirst();
        VectorStorePort.Version of = version.stored();
        long last = store.last(tenantId, of, embeddings.space());
        List<String> pieces = database.inTenantTx(tenantId, tx -> tx.query(PIECES, row -> row.string("content"), tenantId,
                of.documentId(), of.number(), last, Embeddings.MOST_TEXTS));
        if (pieces.isEmpty()) {
            waitsForBudget(tenantId, jobId, false); // The run before may have been killed in between.
            return Outcome.DONE;
        }
        if (version.dataClass().compareTo(embeddings.ceiling()) > 0) {
            waitsForBudget(tenantId, jobId, false);
            LOG.info("Document {} waits for its vectors: the model takes nothing of the class {}", of.documentId(),
                    version.dataClass().wireName());
            return Outcome.LATER;
        }
        // A piece alone often does not say what it is about, such as the hours of which shop.
        List<String> texts = pieces.stream().map(piece -> version.title() + "\n" + piece).toList();
        switch (embeddings.embed(new Embeddings.Request(tenantId, of.applicationId(), version.dataClass(), texts))) {
            case Embeddings.Vectors made -> {
                try {
                    store.add(tenantId, of, embeddings.space(), last + 1, made.vectors());
                } catch (DatabaseException e) {
                    if (read(tenantId, jobId).isEmpty()) {
                        return Outcome.MISSING; // It was removed or replaced meanwhile, and then the store refuses them.
                    }
                    throw e;
                }
                waitsForBudget(tenantId, jobId, false);
                return pieces.size() < Embeddings.MOST_TEXTS ? Outcome.DONE : Outcome.MORE;
            }
            case Embeddings.NoVectors none -> {
                waitsForBudget(tenantId, jobId, none.why() == Embeddings.Why.OVER_BUDGET);
                if (none.why() == Embeddings.Why.REJECTED) {
                    // Pieces are never too long for it, so it is set up wrongly, and takes them once that is put right.
                    LOG.warn("The model does not take the pieces of {} from {} on", of.documentId(), last + 1);
                }
                return Outcome.LATER;
            }
        }
    }

    private void waitsForBudget(String tenantId, String jobId, boolean waits) {
        database.inTenantTx(tenantId, DatabasePort.UNDER_WAY, tx -> tx.update(SET_WAITS, waits, tenantId, jobId, waits));
    }

    private List<Version> read(String tenantId, String jobId) {
        return database.inTenantTx(tenantId, tx -> tx.query(READ, Version::of, tenantId, jobId));
    }

    /** @param stored what the store is told of it */
    private record Version(VectorStorePort.Version stored, String title, DataClass dataClass) {

        static Version of(Row row) {
            return new Version(new VectorStorePort.Version(row.string("application_id"), row.string("document_id"),
                    row.number("version")), row.string("title"), DataClass.fromWireName(row.string("data_class")).orElseThrow());
        }
    }
}
