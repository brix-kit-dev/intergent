package aie.adapters.storepg;

import aie.ports.DatabasePort;
import aie.ports.VectorStorePort;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Keeps the vectors in PostgreSQL with pgvector, of half precision, which finds as well in half the room. */
public final class PgVectors implements VectorStorePort {

    private static final String ADD = """
            INSERT INTO knowledge_vectors
                (tenant_id, document_id, version, space, position, application_id, data_class, acl, embedding) VALUES
            """;
    private static final String PIECE = "(?, ?, ?, ?, ?, ?, ?, string_to_array(?, ' '), ?::extensions.halfvec)";
    /** Two runs of one job may come together, and each has made its own of the same texts. */
    private static final String ONCE = " ON CONFLICT DO NOTHING";
    private static final String LAST = """
            SELECT coalesce(max(position), 0) AS last FROM knowledge_vectors
            WHERE tenant_id = ? AND document_id = ? AND version = ? AND space = ?
            """;

    private final PgDatabase database;

    public PgVectors(PgDatabase database) {
        this.database = database;
    }

    public PgVectors(PgPool pool) {
        this(pool.database());
    }

    @Override
    public void add(String tenantId, Version version, String space, long first, List<float[]> vectors) {
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < vectors.size(); i++) {
            values.addAll(List.of(tenantId, version.documentId(), version.number(), space, first + i, version.applicationId(),
                    version.dataClass(), String.join(" ", version.acl()), text(vectors.get(i))));
        }
        // They are paid for, so they are not given up at once while the database is busy.
        database.inTenantTx(tenantId, DatabasePort.UNDER_WAY,
                tx -> tx.update(ADD + String.join(", ", Collections.nCopies(vectors.size(), PIECE)) + ONCE, values.toArray()));
    }

    @Override
    public long last(String tenantId, String documentId, long version, String space) {
        return database.inTenantTx(tenantId, tx -> tx.query(LAST, row -> row.number("last"), tenantId, documentId, version, space))
                .getFirst();
    }

    /** As pgvector reads it. */
    private static String text(float[] vector) {
        StringBuilder text = new StringBuilder(vector.length * 13).append('[');
        for (float number : vector) {
            text.append(number).append(',');
        }
        text.setCharAt(text.length() - 1, ']');
        return text.toString();
    }
}
