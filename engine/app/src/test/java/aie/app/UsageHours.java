package aie.app;

import aie.adapters.storepg.TestDatabase;
import aie.ports.DatabasePort;
import aie.ports.Tx;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What the tests ask of the sums of each hour's uses, metering_usage_hours (point 55). */
final class UsageHours {

    /** Every sum that differs from its uses, or stands on one side alone, as the hour, whose it is, and both. */
    private static final String DIFFERENCES = """
            SELECT concat_ws(' ', hour, tenant_id, application_id, paid_by, model, u.sums, '<>', h.sums)
            FROM (
                SELECT date_trunc('hour', created_at, 'UTC') AS hour, tenant_id, application_id, paid_by, model,
                    (sum(input_tokens), sum(output_tokens), sum(cost_usd)) AS sums
                FROM engine.metering_usage GROUP BY 1, 2, 3, 4, 5
            ) u
            FULL JOIN (
                SELECT hour, tenant_id, application_id, paid_by, model,
                    (sum(input_tokens), sum(output_tokens), sum(cost_usd)) AS sums
                FROM engine.metering_usage_hours GROUP BY 1, 2, 3, 4, 5
            ) h USING (hour, tenant_id, application_id, paid_by, model)
            WHERE u.sums IS DISTINCT FROM h.sums
            """;
    /** The rows of the uses that this connection read, by PostgreSQL's own count. */
    private static final String USES_READ = """
            SELECT seq_tup_read + idx_tup_fetch AS uses FROM pg_stat_xact_user_tables
            WHERE schemaname = 'engine' AND relname = 'metering_usage'
            """;

    private UsageHours() {
    }

    /** Where the sums do not say what the uses do: nowhere, if each use was added to its hour once. */
    static List<String> differences(PostgreSQLContainer database) throws SQLException {
        return TestDatabase.firstColumn(database, DIFFERENCES);
    }

    /** The database, which adds to {@code read} how many rows of the uses the work of each tenant transaction read. */
    static DatabasePort countingTheUsesRead(DatabasePort database, AtomicLong read) {
        return (DatabasePort) Proxy.newProxyInstance(DatabasePort.class.getClassLoader(), new Class<?>[] {DatabasePort.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("inTenantTx")) {
                        @SuppressWarnings("unchecked")
                        Function<Tx, Object> work = (Function<Tx, Object>) arguments[arguments.length - 1];
                        arguments[arguments.length - 1] = (Function<Tx, Object>) tx -> {
                            long before = usesRead(tx);
                            Object result = work.apply(tx);
                            read.addAndGet(usesRead(tx) - before);
                            return result;
                        };
                    }
                    try {
                        return method.invoke(database, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static long usesRead(Tx tx) {
        return tx.query(USES_READ, row -> row.number("uses")).getFirst();
    }
}
