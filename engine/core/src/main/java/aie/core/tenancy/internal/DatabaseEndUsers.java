package aie.core.tenancy.internal;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.SessionTokens;
import aie.ports.DatabasePort;
import java.time.Duration;
import java.util.Optional;

/**
 * {@link EndUsers} on the database. A host's ID is in one of two columns, by whether the host has checked the user, and
 * each has a unique key. The key decides between two requests that bring a new ID at the same moment: the second one's
 * insert waits for the first, does nothing, and then reads the first one's row.
 */
public final class DatabaseEndUsers implements EndUsers {

    private static final String ADD = """
            INSERT INTO tenancy_end_users (end_user_id, tenant_id, application_id, external_id)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (tenant_id, application_id, external_id) DO NOTHING
            """;
    private static final String FIND = "SELECT end_user_id FROM tenancy_end_users WHERE application_id = ? AND external_id = ?";
    private static final String ADD_UNVERIFIED = """
            INSERT INTO tenancy_end_users (end_user_id, tenant_id, application_id, unverified_external_id)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (tenant_id, application_id, unverified_external_id) WHERE unverified_external_id IS NOT NULL DO NOTHING
            """;
    private static final String FIND_UNVERIFIED =
            "SELECT end_user_id FROM tenancy_end_users WHERE application_id = ? AND unverified_external_id = ?";
    private static final String EXTERNAL_ID = """
            SELECT external_id FROM tenancy_end_users WHERE application_id = ? AND end_user_id = ? AND external_id IS NOT NULL
            """;
    private static final String ADD_ANONYMOUS =
            "INSERT INTO tenancy_end_users (end_user_id, tenant_id, application_id) VALUES (?, ?, ?)";

    /**
     * How long an anonymous end user is kept (ADR-0006). A visitor's last token is over an hour after
     * {@link SessionTokens#RENEWAL_LIMIT} at the latest, and nothing else names them.
     */
    public static final Duration ANONYMOUS_KEPT = Duration.ofDays(31);
    /** How many end users a transaction removes. */
    private static final int BATCH = 1_000;
    /** The oldest are picked once: as a subquery the database may run the pick for each row, and then the limit limits nothing. */
    private static final String REMOVE_ANONYMOUS = """
            WITH old AS MATERIALIZED (
                SELECT end_user_id FROM tenancy_end_users
                WHERE tenant_id = ? AND external_id IS NULL AND unverified_external_id IS NULL AND created_at <= now() - ?::interval
                ORDER BY created_at LIMIT ?
                FOR UPDATE SKIP LOCKED)
            DELETE FROM tenancy_end_users u USING old WHERE u.end_user_id = old.end_user_id
            """;

    private final DatabasePort database;

    public DatabaseEndUsers(DatabasePort database) {
        this.database = database;
    }

    @Override
    public String resolve(Owner caller, String externalId) {
        return resolve(caller, externalId, ADD, FIND);
    }

    @Override
    public String resolveUnverified(Owner caller, String externalId) {
        return resolve(caller, externalId, ADD_UNVERIFIED, FIND_UNVERIFIED);
    }

    /**
     * A null ID would go in as an anonymous end user, which the lookup after it could never find. One with a NUL would
     * fail in the database, so it is refused here with the reason.
     */
    private String resolve(Owner caller, String externalId, String add, String find) {
        if (externalId == null) {
            throw new IllegalArgumentException("An end user found by the host's ID needs the ID");
        }
        if (externalId.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("A host's ID cannot hold a NUL character");
        }
        return database.inTenantTx(caller.tenantId(), tx -> {
            tx.update(add, Ids.next("eu"), caller.tenantId(), caller.applicationId(), externalId);
            return tx.query(find, row -> row.string("end_user_id"), caller.applicationId(), externalId).getFirst();
        });
    }

    @Override
    public String anonymous(Owner caller) {
        String endUserId = Ids.next("eu");
        database.inTenantTx(caller.tenantId(),
                tx -> tx.update(ADD_ANONYMOUS, endUserId, caller.tenantId(), caller.applicationId()));
        return endUserId;
    }

    @Override
    public Optional<String> externalId(Owner caller, String endUserId) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(
                EXTERNAL_ID, row -> row.string("external_id"), caller.applicationId(), endUserId)).stream().findFirst();
    }

    /**
     * Removes a tenant's anonymous end users that are older than {@link #ANONYMOUS_KEPT}, and returns how many (point 27).
     * What they said stays as long as any conversation does. An interrupted thread stops between two batches.
     */
    public int removeAnonymous(String tenantId) {
        int removed = 0;
        int batch = BATCH;
        while (batch == BATCH && !Thread.currentThread().isInterrupted()) {
            batch = database.inTenantTx(tenantId, tx -> tx.update(REMOVE_ANONYMOUS, tenantId, ANONYMOUS_KEPT.toString(), BATCH));
            removed += batch;
        }
        return removed;
    }
}
