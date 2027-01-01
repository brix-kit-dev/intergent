package aie.modules.conversation.internal;

import aie.core.tenancy.api.Acl;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.EndUsers;
import aie.modules.conversation.api.Assistants;
import aie.modules.knowledge.api.Documents;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.ports.DatabasePort;
import aie.ports.Row;
import aie.ports.Tx;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@link Assistants} on the database. */
public final class DatabaseAssistants implements Assistants {

    private static final String FIND = """
            SELECT external_id, bases, filter, acl, created_at, updated_at FROM conversation_assistants
            WHERE tenant_id = ? AND application_id = ? AND external_id = ?
            """;
    private static final String LIST = """
            SELECT external_id, bases, filter, acl, created_at, updated_at FROM conversation_assistants
            WHERE tenant_id = ? AND application_id = ? AND external_id > ? ORDER BY external_id LIMIT ?
            """;
    private static final String COUNT = """
            SELECT count(*) AS others FROM conversation_assistants
            WHERE tenant_id = ? AND application_id = ? AND external_id <> 'default'
            """;
    private static final String CHANGE = """
            UPDATE conversation_assistants SET bases = ?, filter = ?, acl = ?, updated_at = now()
            WHERE tenant_id = ? AND application_id = ? AND external_id = ?
            """;
    /** Adds one that is not there. It waits for another caller that is adding the same, and then adds none. */
    private static final String ADD = """
            INSERT INTO conversation_assistants (tenant_id, application_id, external_id, bases, filter, acl)
            VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
            """;
    private static final String REMOVE = """
            DELETE FROM conversation_assistants WHERE tenant_id = ? AND application_id = ? AND external_id = ?
            """;
    private static final String ANSWERING_FROM = """
            SELECT external_id FROM conversation_assistants
            WHERE tenant_id = ? AND application_id = ? AND ? = ANY (bases) ORDER BY external_id
            """;

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseAssistants.class);

    private final DatabasePort database;
    private final EndUsers endUsers;
    private final KnowledgeBases knowledgeBases;

    public DatabaseAssistants(DatabasePort database, EndUsers endUsers, KnowledgeBases knowledgeBases) {
        this.database = database;
        this.endUsers = endUsers;
        this.knowledgeBases = knowledgeBases;
    }

    /** The limit is there to keep lists short, so it is not exact: two that are made at the same moment do not see each other. */
    @Override
    public Put put(Owner caller, String externalId, Settings settings) {
        if (!Documents.EXTERNAL_ID.matcher(externalId).matches() || !Acl.isOne(settings.acl())) {
            throw new IllegalArgumentException("An assistant needs an ID of the host's, and an acl");
        }
        Optional<String> missing = knowledgeBases.missing(caller, settings.knowledgeBases());
        if (missing.isPresent()) {
            return new Put.NoKnowledgeBase(missing.get());
        }
        Put put = database.inTenantTx(caller.tenantId(), tx -> {
            if (externalId.equals(DEFAULT)) {
                add(tx, caller, DEFAULT, DEFAULT_SETTINGS); // It is there from the start, so it is changed and not made.
            }
            while (true) {
                // Counted before the change, so that one which another request makes in between is changed, and not refused for itself.
                long others = tx.query(COUNT, row -> row.number("others"), caller.tenantId(), caller.applicationId()).getFirst();
                // What was there is not read, as this version may not know all that a newer one wrote. So it can be put right.
                if (tx.update(CHANGE, settings.knowledgeBases(), StoredFilter.written(settings.filter()), settings.acl(),
                        caller.tenantId(), caller.applicationId(), externalId) == 1) {
                    return new Put.Changed(find(tx, caller, externalId).orElseThrow());
                }
                if (others >= MOST - 1) {
                    return new Put.OverLimit();
                }
                if (add(tx, caller, externalId, settings)) {
                    return new Put.Made(find(tx, caller, externalId).orElseThrow());
                }
            }
        });
        if (!(put instanceof Put.OverLimit)) {
            // Nothing else tells afterwards whose key opened it to everyone, or to what.
            LOG.info("The assistant {} of the application {} was set with the key {}: it is for {}, and answers from {}", externalId,
                    caller.applicationId(), caller.keyId(), settings.acl().contains(Acl.PUBLIC) ? "everyone" : "those in its acl",
                    settings.knowledgeBases());
        }
        return put;
    }

    @Override
    public Optional<Assistant> find(Owner caller, String externalId) {
        return database.inTenantTx(caller.tenantId(), tx -> find(tx, caller, externalId));
    }

    @Override
    public List<Assistant> list(Owner caller, String after, int limit) {
        return database.inTenantTx(caller.tenantId(), tx -> {
            find(tx, caller, DEFAULT);
            return tx.query(LIST, DatabaseAssistants::assistant, caller.tenantId(), caller.applicationId(), after, limit);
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
            LOG.info("The assistant {} of the application {} was removed with the key {}", externalId, caller.applicationId(),
                    caller.keyId());
        }
        return removed;
    }

    @Override
    public List<String> answeringFrom(Owner caller, String knowledgeBase) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(ANSWERING_FROM, row -> row.string("external_id"),
                caller.tenantId(), caller.applicationId(), knowledgeBase));
    }

    /** It asks for the user first, whether or not there is such an assistant, so that the time it takes does not tell. */
    @Override
    public Optional<Settings> open(Owner caller, String externalId, String endUserId, List<String> groups) {
        List<String> entries = Acl.entriesFor(endUsers.externalId(caller, endUserId), groups);
        return database.inTenantTx(caller.tenantId(), tx -> kept(tx, caller, externalId)).map(Assistant::settings)
                .or(() -> externalId.equals(DEFAULT) ? Optional.of(DEFAULT_SETTINGS) : Optional.empty())
                .filter(settings -> !Collections.disjoint(settings.acl(), entries));
    }

    private static Optional<Assistant> find(Tx tx, Owner caller, String externalId) {
        Optional<Assistant> kept = kept(tx, caller, externalId);
        if (kept.isEmpty() && externalId.equals(DEFAULT)) {
            add(tx, caller, DEFAULT, DEFAULT_SETTINGS);
            return kept(tx, caller, DEFAULT);
        }
        return kept;
    }

    private static Optional<Assistant> kept(Tx tx, Owner caller, String externalId) {
        return tx.query(FIND, DatabaseAssistants::assistant, caller.tenantId(), caller.applicationId(), externalId).stream()
                .findFirst();
    }

    private static boolean add(Tx tx, Owner caller, String externalId, Settings settings) {
        return tx.update(ADD, caller.tenantId(), caller.applicationId(), externalId, settings.knowledgeBases(),
                StoredFilter.written(settings.filter()), settings.acl()) == 1;
    }

    private static Assistant assistant(Row row) {
        return new Assistant(row.string("external_id"),
                new Settings(row.strings("bases"), StoredFilter.read(row.strings("filter")), row.strings("acl")),
                row.time("created_at"), row.time("updated_at"));
    }
}
