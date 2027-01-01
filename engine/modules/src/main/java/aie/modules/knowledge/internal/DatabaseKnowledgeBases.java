package aie.modules.knowledge.internal;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.util.List;
import java.util.Optional;

/**
 * {@link KnowledgeBases} on the database. Row-level security keeps each tenant to its own rows, and every lookup also names
 * the caller's application. An application has {@link #DEFAULT} without having made it: the first that asks for it adds its
 * row.
 */
public final class DatabaseKnowledgeBases implements KnowledgeBases {

    private static final String FIND = """
            SELECT knowledge_base_id, external_id, name, created_at FROM knowledge_bases
            WHERE tenant_id = ? AND application_id = ? AND external_id = ?
            """;
    private static final String LIST = """
            SELECT external_id, name, created_at FROM knowledge_bases
            WHERE tenant_id = ? AND application_id = ? AND external_id > ? ORDER BY external_id LIMIT ?
            """;
    private static final String COUNT = """
            SELECT count(*) AS others FROM knowledge_bases WHERE tenant_id = ? AND application_id = ? AND external_id <> 'default'
            """;
    /** Adds one that is not there. It waits for another caller that is adding the same, and then adds none. */
    private static final String ADD = """
            INSERT INTO knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, application_id, external_id) DO NOTHING
            """;
    private static final String NAME = """
            UPDATE knowledge_bases SET name = ? WHERE tenant_id = ? AND application_id = ? AND external_id = ?
            """;

    private final DatabasePort database;

    public DatabaseKnowledgeBases(DatabasePort database) {
        this.database = database;
    }

    /** The limit is there to keep lists short, so it is not exact: two that are made at the same moment do not see each other. */
    @Override
    public Put put(Owner caller, String externalId, String name) {
        if (!Documents.EXTERNAL_ID.matcher(externalId).matches()) {
            throw new IllegalArgumentException("A knowledge base needs an ID of the host's");
        }
        return database.inTenantTx(caller.tenantId(), tx -> {
            // Counted before the look, so that one which another request makes in between is found, and not refused for itself.
            long others = tx.query(COUNT, row -> row.number("others"), caller.tenantId(), caller.applicationId()).getFirst();
            if (find(tx, caller, externalId).isEmpty()) {
                if (others >= MOST - 1) {
                    return new Put.OverLimit();
                }
                if (add(tx, caller, externalId, name)) {
                    return new Put.Made(find(tx, caller, externalId).orElseThrow().base());
                }
            }
            tx.update(NAME, name, caller.tenantId(), caller.applicationId(), externalId);
            return new Put.Named(find(tx, caller, externalId).orElseThrow().base());
        });
    }

    @Override
    public Optional<KnowledgeBase> find(Owner caller, String externalId) {
        return database.inTenantTx(caller.tenantId(), tx -> find(tx, caller, externalId)).map(Found::base);
    }

    @Override
    public List<KnowledgeBase> list(Owner caller, String after, int limit) {
        return database.inTenantTx(caller.tenantId(), tx -> {
            find(tx, caller, DEFAULT);
            return tx.query(LIST, DatabaseKnowledgeBases::base, caller.tenantId(), caller.applicationId(), after, limit);
        });
    }

    /** The engine's own ID of the caller's application's knowledge base, or empty. */
    static Optional<String> id(Tx tx, Owner caller, String externalId) {
        return find(tx, caller, externalId).map(Found::id);
    }

    private static Optional<Found> find(Tx tx, Owner caller, String externalId) {
        List<Found> found = tx.query(FIND, Found::of, caller.tenantId(), caller.applicationId(), externalId);
        if (found.isEmpty() && externalId.equals(DEFAULT)) {
            add(tx, caller, DEFAULT, DEFAULT);
            found = tx.query(FIND, Found::of, caller.tenantId(), caller.applicationId(), externalId);
        }
        return found.stream().findFirst();
    }

    private static boolean add(Tx tx, Owner caller, String externalId, String name) {
        return tx.update(ADD, Ids.next("kb"), caller.tenantId(), caller.applicationId(), externalId, name) == 1;
    }

    private static KnowledgeBase base(Row row) {
        return new KnowledgeBase(row.string("external_id"), row.string("name"), row.time("created_at"));
    }

    private record Found(String id, KnowledgeBase base) {

        static Found of(Row row) {
            return new Found(row.string("knowledge_base_id"), DatabaseKnowledgeBases.base(row));
        }
    }
}
