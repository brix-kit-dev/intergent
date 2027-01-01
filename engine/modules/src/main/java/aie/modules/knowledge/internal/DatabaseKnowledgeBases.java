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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link KnowledgeBases} on the database. Row-level security keeps each tenant to its own rows, and every lookup also names
 * the caller's application. An application has {@link #DEFAULT} without having made it: the first that asks for it adds its
 * row.
 */
public final class DatabaseKnowledgeBases implements KnowledgeBases {

    private static final String FIND = """
            SELECT knowledge_base_id, external_id, name, created_at FROM knowledge_bases
            WHERE tenant_id = ? AND application_id = ? AND external_id = ? AND removed_at IS NULL
            """;
    private static final String THERE = """
            SELECT external_id FROM knowledge_bases
            WHERE tenant_id = ? AND application_id = ? AND external_id = ANY (?) AND removed_at IS NULL
            """;
    private static final String LIST = """
            SELECT external_id, name, created_at FROM knowledge_bases
            WHERE tenant_id = ? AND application_id = ? AND external_id > ? AND removed_at IS NULL ORDER BY external_id LIMIT ?
            """;
    private static final String COUNT = """
            SELECT count(*) AS others FROM knowledge_bases
            WHERE tenant_id = ? AND application_id = ? AND external_id <> 'default' AND removed_at IS NULL
            """;
    /** Adds one that is not there. It waits for another caller that is adding the same, and then adds none. */
    private static final String ADD = """
            INSERT INTO knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, application_id, external_id) WHERE removed_at IS NULL DO NOTHING
            """;
    private static final String NAME = """
            UPDATE knowledge_bases SET name = ?
            WHERE tenant_id = ? AND application_id = ? AND external_id = ? AND removed_at IS NULL
            """;
    /** {@link RemovedKnowledgeBases} deletes it. */
    private static final String REMOVE = """
            UPDATE knowledge_bases SET removed_at = now()
            WHERE tenant_id = ? AND application_id = ? AND external_id = ? AND removed_at IS NULL
            """;

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseKnowledgeBases.class);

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
            while (true) {
                // Counted before the look, so that one which another request makes in between is found, and not refused for itself.
                long others = tx.query(COUNT, row -> row.number("others"), caller.tenantId(), caller.applicationId()).getFirst();
                if (find(tx, caller, externalId).isPresent()) {
                    if (tx.update(NAME, name, caller.tenantId(), caller.applicationId(), externalId) == 1) {
                        return new Put.Named(find(tx, caller, externalId).orElseThrow().base());
                    }
                    continue; // It was removed in between, so there is one to make after all.
                }
                if (others >= MOST - 1) {
                    return new Put.OverLimit();
                }
                if (add(tx, caller, externalId, name)) {
                    return new Put.Made(find(tx, caller, externalId).orElseThrow().base());
                }
            }
        });
    }

    @Override
    public Optional<KnowledgeBase> find(Owner caller, String externalId) {
        return database.inTenantTx(caller.tenantId(), tx -> find(tx, caller, externalId)).map(Found::base);
    }

    @Override
    public Optional<String> missing(Owner caller, List<String> externalIds) {
        List<String> there = database.inTenantTx(caller.tenantId(), tx -> tx.query(THERE, row -> row.string("external_id"),
                caller.tenantId(), caller.applicationId(), externalIds));
        // An application has the default one from the start, even while it has no row.
        return externalIds.stream().filter(named -> !named.equals(DEFAULT) && !there.contains(named)).findFirst();
    }

    @Override
    public List<KnowledgeBase> list(Owner caller, String after, int limit) {
        return database.inTenantTx(caller.tenantId(), tx -> {
            find(tx, caller, DEFAULT);
            return tx.query(LIST, DatabaseKnowledgeBases::base, caller.tenantId(), caller.applicationId(), after, limit);
        });
    }

    @Override
    public boolean remove(Owner caller, String externalId) {
        if (externalId.equals(DEFAULT)) {
            throw new IllegalArgumentException("Every application keeps " + DEFAULT);
        }
        boolean removed = database.inTenantTx(caller.tenantId(), tx ->
                tx.update(REMOVE, caller.tenantId(), caller.applicationId(), externalId)) == 1;
        if (removed) {
            // Nothing else tells afterwards whose key it was.
            LOG.info("The knowledge base {} of the application {} was removed with the key {}", externalId, caller.applicationId(),
                    caller.keyId());
        }
        return removed;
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
