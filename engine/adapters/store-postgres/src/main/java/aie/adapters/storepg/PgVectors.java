package aie.adapters.storepg;

import aie.ports.DatabasePort;
import aie.ports.SearchPort.Hit;
import aie.ports.VectorStorePort;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Keeps the vectors in PostgreSQL with pgvector, of half precision, which finds as well in half the room.
 *
 * <p>A search compares the question with every piece that it may find, of which there are 10,000 at the most (ADR-0006), so
 * it finds the closest without fail. An index for vectors would find most of them, sooner, and only pays among far more.
 * The table is in parts by application, so every statement names the application, and then reads and writes its part alone.
 */
public final class PgVectors implements VectorStorePort {

    private static final String ADD = """
            INSERT INTO knowledge_vectors
                (tenant_id, application_id, document_id, version, space, position, data_class, acl, embedding) VALUES
            """;
    private static final String PIECE = "(?, ?, ?, ?, ?, ?, ?, string_to_array(?, ' '), ?::extensions.halfvec)";
    /** Two runs of one job may come together, and each has made its own of the same texts. */
    private static final String ONCE = " ON CONFLICT DO NOTHING";
    private static final String LAST = """
            SELECT coalesce(max(position), 0) AS last FROM knowledge_vectors
            WHERE tenant_id = ? AND application_id = ? AND document_id = ? AND version = ? AND space = ?
            """;

    private static final String FIND = """
            SELECT document_id, version, position FROM knowledge_vectors
            WHERE tenant_id = ? AND application_id = ? AND space = ? AND ? = ANY (acl)
                AND data_class = ANY ((SELECT string_to_array(?, ' '))::text[])
                AND %s
                AND document_id || '/' || version <> ALL ((SELECT string_to_array(?, ' '))::text[])
            ORDER BY embedding OPERATOR(extensions.<=>) (SELECT ?::extensions.halfvec), document_id, version, position LIMIT ?
            """.formatted(PgSearch.OF_THE_BASES);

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
            values.addAll(List.of(tenantId, version.applicationId(), version.documentId(), version.number(), space, first + i,
                    version.dataClass(), String.join(" ", version.acl()), text(vectors.get(i))));
        }
        // They are paid for, so they are not given up at once while the database is busy.
        database.inTenantTx(tenantId, DatabasePort.UNDER_WAY,
                tx -> tx.update(ADD + String.join(", ", Collections.nCopies(vectors.size(), PIECE)) + ONCE, values.toArray()));
    }

    @Override
    public long last(String tenantId, Version version, String space) {
        return database.inTenantTx(tenantId, tx -> tx.query(LAST, row -> row.number("last"), tenantId, version.applicationId(),
                version.documentId(), version.number(), space)).getFirst();
    }

    @Override
    public List<Hit> find(String tenantId, Question question) {
        String without = question.without().stream().map(which -> which.documentId() + "/" + which.version())
                .collect(Collectors.joining(" "));
        return database.inSearchTx(tenantId, tx -> tx.query(FIND,
                row -> new Hit(row.string("document_id"), row.number("version"), row.number("position")), tenantId,
                question.applicationId(), question.space(), question.reader(), String.join(" ", question.dataClasses()), tenantId,
                question.applicationId(), String.join(" ", question.knowledgeBases()), without, text(question.vector()),
                question.limit()));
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
