package aie.core.tenancy.internal;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.SessionGroups;
import aie.ports.DatabasePort;
import java.time.Instant;
import java.util.List;

/** {@link SessionGroups} on the database, a row for each session that came with groups. */
public final class DatabaseSessionGroups implements SessionGroups {

    private static final String KEEP = """
            INSERT INTO tenancy_session_groups (session_id, tenant_id, application_id, groups, expires_at) VALUES (?, ?, ?, ?, ?)
            """;
    private static final String FIND = "SELECT groups FROM tenancy_session_groups WHERE application_id = ? AND session_id = ?";
    /** How many sessions a transaction removes. */
    private static final int BATCH = 1_000;
    /** The oldest are picked once: as a subquery the database may run the pick for each row, and then the limit limits nothing. */
    private static final String REMOVE_ENDED = """
            WITH ended AS MATERIALIZED (
                SELECT session_id FROM tenancy_session_groups WHERE tenant_id = ? AND expires_at <= now()
                ORDER BY expires_at LIMIT ?)
            DELETE FROM tenancy_session_groups g USING ended WHERE g.session_id = ended.session_id
            """;

    private final DatabasePort database;

    public DatabaseSessionGroups(DatabasePort database) {
        this.database = database;
    }

    @Override
    public void keep(Owner caller, String sessionId, List<String> groups, Instant until) {
        database.inTenantTx(caller.tenantId(),
                tx -> tx.update(KEEP, sessionId, caller.tenantId(), caller.applicationId(), groups, until));
    }

    @Override
    public List<String> of(Owner caller, String sessionId) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(FIND, row -> row.strings("groups"), caller.applicationId(), sessionId))
                .stream().findFirst().orElse(List.of());
    }

    /** Removes the groups of a tenant's sessions that have ended, and returns of how many. An interrupted thread stops between two batches. */
    public int removeEnded(String tenantId) {
        int removed = 0;
        int batch = BATCH;
        while (batch == BATCH && !Thread.currentThread().isInterrupted()) {
            batch = database.inTenantTx(tenantId, tx -> tx.update(REMOVE_ENDED, tenantId, BATCH));
            removed += batch;
        }
        return removed;
    }
}
