package aie.core.tenancy.internal;

import aie.core.tenancy.api.EveryTenant;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import java.util.function.ToIntFunction;

/** {@link EveryTenant} on the database, by a system function that tells the tenants' IDs. */
public final class DatabaseEveryTenant implements EveryTenant {

    private static final String LIST = "SELECT tenant_id FROM tenancy_list_tenants()";

    private final DatabasePort database;

    public DatabaseEveryTenant(DatabasePort database) {
        this.database = database;
    }

    @Override
    public int sum(String what, ToIntFunction<String> work) {
        int done = 0;
        int failed = 0;
        String firstFailed = null;
        RuntimeException first = null;
        for (String tenantId : database.inSystemTx("tenants", tx -> tx.query(LIST, row -> row.string("tenant_id")))) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            try {
                done += work.applyAsInt(tenantId);
            } catch (RuntimeException e) {
                failed++;
                if (first == null) {
                    firstFailed = tenantId;
                    first = e;
                }
            }
        }
        if (first != null) {
            throw new DatabaseException("The " + what + " of " + failed + " tenant(s) could not all be seen to, first of "
                    + firstFailed + "; " + done + " of others were", first);
        }
        return done;
    }
}
