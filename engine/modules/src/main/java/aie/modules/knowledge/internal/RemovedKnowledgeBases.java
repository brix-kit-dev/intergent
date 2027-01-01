package aie.modules.knowledge.internal;

import aie.ports.DatabasePort;
import aie.ports.Row;
import java.util.List;

/**
 * Deletes removed knowledge bases with the documents in them (point 158-3). Nothing finds any of them since the removal, so
 * nobody waits for this, and what one run leaves, as when it is stopped, the next one deletes.
 */
public final class RemovedKnowledgeBases {

    private static final String REMOVED = """
            SELECT application_id, knowledge_base_id FROM knowledge_bases WHERE tenant_id = ? AND removed_at IS NOT NULL
            """;
    /** How many documents go in one transaction, which so takes moments, however many a knowledge base has. */
    private static final int AT_ONCE = 10;
    /**
     * Their versions and pieces go with them, and so do these in the index, by their foreign keys. They are picked once: as a
     * subquery the database may run the pick for each row, and then the limit limits nothing.
     */
    private static final String DELETE_DOCUMENTS = """
            WITH batch AS MATERIALIZED (
                SELECT document_id FROM knowledge_documents WHERE tenant_id = ? AND application_id = ? AND knowledge_base_id = ? LIMIT ?)
            DELETE FROM knowledge_documents d USING batch WHERE d.document_id = batch.document_id
            """;
    /** Nobody can add a document while this lock is held. Whoever is adding one now keeps the knowledge base until the next run. */
    private static final String HOLD = """
            SELECT knowledge_base_id FROM knowledge_bases WHERE tenant_id = ? AND knowledge_base_id = ? FOR UPDATE SKIP LOCKED
            """;
    /** It looks again, as a push that was on its way may have added one, or another worker may be deleting them. */
    private static final String DELETE_EMPTY = """
            DELETE FROM knowledge_bases WHERE tenant_id = ? AND knowledge_base_id = ? AND NOT EXISTS (
                SELECT FROM knowledge_documents WHERE tenant_id = ? AND application_id = ? AND knowledge_base_id = ?)
            """;

    private final DatabasePort database;

    public RemovedKnowledgeBases(DatabasePort database) {
        this.database = database;
    }

    /** Deletes those of a tenant, and returns how many documents went. An interrupted thread stops before the next few. */
    public int delete(String tenantId) {
        int deleted = 0;
        for (Base base : database.inTenantTx(tenantId, tx -> tx.query(REMOVED, Base::of, tenantId))) {
            int last;
            do {
                last = database.inTenantTx(tenantId, tx -> tx.update(DELETE_DOCUMENTS, tenantId, base.applicationId(), base.id(), AT_ONCE));
                deleted += last;
                if (Thread.currentThread().isInterrupted()) {
                    return deleted;
                }
            } while (last > 0);
            database.inTenantTx(tenantId, tx -> {
                List<String> held = tx.query(HOLD, row -> row.string("knowledge_base_id"), tenantId, base.id());
                return held.isEmpty() ? 0 : tx.update(DELETE_EMPTY, tenantId, base.id(), tenantId, base.applicationId(), base.id());
            });
        }
        return deleted;
    }

    private record Base(String applicationId, String id) {

        static Base of(Row row) {
            return new Base(row.string("application_id"), row.string("knowledge_base_id"));
        }
    }
}
