package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.metering.api.Metering;
import aie.core.metering.internal.DatabaseMetering;
import aie.ports.DatabaseException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * M3-6-1: metering on the real scripts, as engine_app through a pool. Each use is kept as it came, its cost the exact
 * decimal it was given and who pays for it by name (point 53-5-3-1), and nothing engine_app may do changes, deletes or
 * locks a use once recorded. That each tenant reads only its own uses, TenantIsolationTest shows for every tenant table.
 */
@Testcontainers
class DatabaseMeteringTest {

    private static final String TENANT = "ten_a";
    /** Each use as one line, in the order it was recorded. */
    private static final String USES = """
            SELECT concat_ws(' ', tenant_id, coalesce(request_id, '-'), application_id, message_id, task, model, input_tokens,
                output_tokens, cost_usd, paid_by)
            FROM engine.metering_usage ORDER BY created_at, use_id
            """;
    /** Uses of 1 dollar each, as whoever adds old ones by SQL does it: how far apart they are, and how many. */
    private static final String USES_OF_MANY_HOURS = """
            INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                output_tokens, cost_usd, created_at, paid_by)
            SELECT 'use_' || n, 'ten_a', 'app_a', 'msg_a', 'customer_chat', 'fake', 1, 1, 1,
                timestamptz '2024-01-01T00:00:00Z' + n * interval '%s', 'platform'
            FROM generate_series(1, %d) n
            """;

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgPool pool;
    private static Metering metering;

    @BeforeAll
    static void createRolesMigrateAndOpenAPool() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        pool = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 2);
        metering = new DatabaseMetering(pool);
    }

    @AfterAll
    static void closeThePool() {
        pool.close();
    }

    @BeforeEach
    void emptyTheUsage() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.metering_usage, engine.metering_usage_hours");
    }

    private static Metering.Use use(String requestId, long in, long out, String cost) {
        return use(requestId, in, out, cost, Metering.Payer.PLATFORM);
    }

    private static Metering.Use use(String requestId, long in, long out, String cost, Metering.Payer paidBy) {
        return new Metering.Use(requestId, TENANT, "app_a", "msg_a", "customer_chat", "fake", in, out, new BigDecimal(cost),
                paidBy);
    }

    /**
     * Each use is kept as it came, with an ID of its own and the time the database recorded it, and its cost exactly as
     * it was given, however many places it has: a sum of costs in the database is the sum of what the calls cost. Who
     * pays is kept by its name (point 53-5-3-1).
     */
    @Test
    void eachUseIsKeptAsItCameAndItsCostExactly() throws SQLException {
        metering.record(use("req_1", 1234, 567, "0.012207"));
        metering.record(use(null, 1, 1, "0.000000375", Metering.Payer.TENANT));
        metering.record(use("req_3", 0, 0, "0"));
        metering.record(use("req_4", 9_000_000_000_000L, 8_000_000_000_000L, "147000000.000000", Metering.Payer.TENANT));

        assertThat(TestDatabase.firstColumn(DATABASE, USES)).containsExactly(
                "ten_a req_1 app_a msg_a customer_chat fake 1234 567 0.012207 platform",
                "ten_a - app_a msg_a customer_chat fake 1 1 0.000000375 tenant",
                "ten_a req_3 app_a msg_a customer_chat fake 0 0 0 platform",
                "ten_a req_4 app_a msg_a customer_chat fake 9000000000000 8000000000000 147000000.000000 tenant");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT sum(cost_usd) || ' ' || count(DISTINCT use_id) || ' '"
                + " || bool_and(use_id ~ '^use_[0-9A-Z]{26}$') || ' ' || bool_and(created_at > now() - interval '1 minute')"
                + " FROM engine.metering_usage")).containsExactly("147000000.012207375 4 true true");
    }

    /** The sums of the hours, over the hours of a test, as one line for each application, payer and model. */
    private static List<String> sums() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', tenant_id, application_id, paid_by, model, sum(input_tokens), sum(output_tokens), sum(cost_usd))
                FROM engine.metering_usage_hours GROUP BY tenant_id, application_id, paid_by, model ORDER BY 1
                """);
    }

    /**
     * Point 55-1: each use is added to the sum of its hour as it is recorded, with every place of its cost, and each
     * application, payer and model has a sum of its own.
     */
    @Test
    void eachUseIsAddedToTheSumOfItsHour() throws SQLException {
        metering.record(use("req_1", 1234, 567, "0.012207"));
        metering.record(use("req_2", 1, 2, "0.000000375"));
        metering.record(use(null, 3, 4, "0.5", Metering.Payer.TENANT));
        metering.record(new Metering.Use("req_4", TENANT, "app_b", "msg_a", "customer_chat", "fake", 5, 6, BigDecimal.ONE,
                Metering.Payer.PLATFORM));
        metering.record(new Metering.Use("req_5", TENANT, "app_a", "msg_a", "customer_chat", "fake/backup", 7, 8, BigDecimal.TWO,
                Metering.Payer.PLATFORM));
        metering.record(use("req_6", 0, 0, "0"));

        assertThat(sums()).containsExactly(
                "ten_a app_a platform fake 1235 569 0.012207375",
                "ten_a app_a platform fake/backup 7 8 2",
                "ten_a app_a tenant fake 3 4 0.5",
                "ten_a app_b platform fake 5 6 1");
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
    }

    /**
     * Point 55-1: a use waits for no other one, though both go into the sum of one hour. Once the instance stops, a
     * transaction waits only a moment for a lock and is not tried again, and a use that is not recorded then is lost (point
     * 106). So the second use is recorded here as an instance that stops does it, while the first use's transaction is still
     * open, with the hour's sum in its hands. Whether the first then stays or not, the hour holds exactly the uses that did.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aUseWaitsForNoOtherOfItsHour(boolean stays) throws SQLException {
        metering.record(use("req_1", 1, 1, "1"));
        try (Connection first = TestDatabase.connect(DATABASE, "engine_app", TestDatabase.APP_PASSWORD);
                Statement statement = first.createStatement();
                PgPool stopping = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 1)) {
            first.setAutoCommit(false);
            statement.execute("SELECT set_config('app.tenant_id', 'ten_a', true)");
            statement.execute("INSERT INTO metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,"
                    + " output_tokens, cost_usd, paid_by) VALUES ('use_open', 'ten_a', 'app_a', 'msg_a', 'customer_chat', 'fake',"
                    + " 10, 10, 10, 'platform')");
            stopping.stopWaiting();

            new DatabaseMetering(stopping).record(use("req_2", 100, 100, "100"));

            if (stays) {
                first.commit();
            } else {
                first.rollback();
            }
        }

        assertThat(sums()).containsExactly("ten_a app_a platform fake " + (stays ? "111 111 111" : "101 101 101"));
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
    }

    /**
     * Point 55-1: the uses that many answers record at once are all in the sum of their hour, which has no more parts than
     * uses were ever added at once.
     */
    @Test
    void usesRecordedAtOnceAreAllInTheSumOfTheirHour() throws Exception {
        int atOnce = 8;
        ExecutorService threads = Executors.newFixedThreadPool(atOnce);
        try (PgPool wide = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, atOnce)) {
            Metering busy = new DatabaseMetering(wide);
            List<Future<?>> recording = new ArrayList<>();
            for (int i = 0; i < atOnce; i++) {
                recording.add(threads.submit(() -> {
                    for (int j = 0; j < 40; j++) {
                        busy.record(use(null, 1, 2, "0.000001"));
                    }
                }));
            }
            for (Future<?> one : recording) {
                one.get(60, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
        }

        assertThat(sums()).containsExactly("ten_a app_a platform fake 320 640 0.000320");
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT max(count) <= " + atOnce + " FROM (SELECT count(*) FROM"
                + " engine.metering_usage_hours GROUP BY hour) hours")).containsExactly("t");
    }

    /** Point 55-1: the hours are those of UTC, whatever the session's time zone, which is the one its server is set to. */
    @Test
    void theHoursAreThoseOfUtcInASessionOfAnyTimeZone() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "SET TIME ZONE 'Asia/Kolkata'; " + USES_OF_MANY_HOURS.formatted("20 minutes", 6));

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT to_char(hour AT TIME ZONE 'UTC', 'HH24:MI') || ' ' || cost_usd"
                + " FROM engine.metering_usage_hours ORDER BY 1")).containsExactly("00:00 2", "01:00 3", "02:00 1");
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
    }

    /**
     * Point 55-1: one transaction may add uses of any number of hours, as whoever adds old ones by SQL does. Each is added to
     * its own hour, and the database's locks, which all its sessions share, do not run out.
     */
    @Test
    void usesOfManyHoursMayBeAddedInOneTransaction() throws SQLException {
        TestDatabase.asAdmin(DATABASE, USES_OF_MANY_HOURS.formatted("1 hour", 20_000));

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) || ' ' || sum(cost_usd) FROM engine.metering_usage_hours"))
                .containsExactly("20000 20000");
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
    }

    /**
     * Point 55-1: a use that is corrected by hand, which engine_app cannot do, does not change the sum of its hour. The sums
     * can be made again from the uses, with the statement of the script that made them first, as the README says.
     */
    @Test
    void theSumsCanBeMadeAgainFromTheUses() throws SQLException, IOException {
        metering.record(use("req_1", 5, 2, "0.000045"));
        metering.record(use("req_2", 1, 1, "0.000005"));
        String script;
        try (InputStream v5 = DatabaseMetering.class.getResourceAsStream("/db/migration/metering/V5__hourly_usage.sql")) {
            script = new String(v5.readAllBytes(), StandardCharsets.UTF_8);
        }
        int start = script.indexOf("INSERT INTO metering_usage_hours (");
        String addUp = script.substring(start, script.indexOf(';', start));

        TestDatabase.asAdmin(DATABASE, "UPDATE engine.metering_usage SET cost_usd = 1 WHERE request_id = 'req_1'");
        assertThat(UsageHours.differences(DATABASE)).as("the sum of a use that was changed").hasSize(1);
        TestDatabase.asAdmin(DATABASE, "BEGIN; SET LOCAL search_path = engine; LOCK TABLE metering_usage IN EXCLUSIVE MODE;"
                + " TRUNCATE metering_usage_hours; " + addUp + "; COMMIT");

        assertThat(UsageHours.differences(DATABASE)).isEmpty();
        assertThat(sums()).containsExactly("ten_a app_a platform fake 6 3 1.000005");
        metering.record(use("req_3", 1, 1, "2"));
        assertThat(sums()).containsExactly("ten_a app_a platform fake 7 4 3.000005");
    }

    /**
     * Point 55-1: the sums change with their uses alone. The table grants engine_app adding rows and changing the sums, as the
     * trigger on the uses does both as engine_app, but refuses what engine_app writes itself; the rest of a row, and
     * deleting one, it is not granted. So what was used cannot be changed there either.
     */
    @Test
    void aSumChangesWithItsUsesAlone() throws SQLException {
        metering.record(use("req_1", 5, 2, "0.000045"));
        List<String> before = sums();
        String byHand = "The sums of an hour change only with its uses";
        Map<String, String> refusals = Map.of(
                "UPDATE metering_usage_hours SET cost_usd = 0", byHand,
                "UPDATE metering_usage_hours SET input_tokens = input_tokens + 1, output_tokens = 0", byHand,
                "INSERT INTO metering_usage_hours (tenant_id, hour, application_id, paid_by, model, part, input_tokens, output_tokens,"
                        + " cost_usd) VALUES ('ten_a', now(), 'app_a', 'platform', 'fake', 0, 0, 0, 0)", byHand,
                "UPDATE metering_usage_hours SET hour = hour - interval '1 month'", "permission denied",
                "DELETE FROM metering_usage_hours", "permission denied",
                "TRUNCATE metering_usage_hours", "permission denied",
                "ALTER TABLE metering_usage_hours DISABLE TRIGGER USER", "must be owner",
                "ALTER TABLE metering_usage DISABLE TRIGGER USER", "must be owner");

        refusals.forEach((sql, refusal) -> assertThatThrownBy(() -> pool.inTenantTx(TENANT, tx -> tx.update(sql))).as(sql)
                .isInstanceOf(DatabaseException.class).hasStackTraceContaining(refusal));

        assertThat(sums()).isEqualTo(before);
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
    }

    /**
     * The table refuses a use below 0 tokens or a cost below nothing, one without the application or what was called, and
     * one that does not say who pays, the platform or the tenant (point 53-5-3-1): the column has no default to fall back
     * on.
     */
    @Test
    void aUseThatDoesNotFitIsRefused() throws SQLException {
        String add = "INSERT INTO metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,"
                + " output_tokens, cost_usd, paid_by) VALUES ('use_x', 'ten_a', %s, 'msg_a', 'customer_chat', 'fake', %s, %s, %s,"
                + " %s)";
        Map<String, String> refusals = Map.of(
                add.formatted("'app_a'", "-1", "0", "0", "'platform'"), "metering_usage_input_tokens_check",
                add.formatted("'app_a'", "0", "-1", "0", "'platform'"), "metering_usage_output_tokens_check",
                add.formatted("'app_a'", "0", "0", "-0.000001", "'platform'"), "metering_usage_cost_usd_check",
                add.formatted("NULL", "0", "0", "0", "'platform'"), "null value in column \"application_id\"",
                add.formatted("'app_a'", "0", "0", "0", "'someone'"), "metering_usage_paid_by_check",
                add.formatted("'app_a'", "0", "0", "0", "'Tenant'"), "metering_usage_paid_by_check",
                add.formatted("'app_a'", "0", "0", "0", "NULL"), "null value in column \"paid_by\"",
                "INSERT INTO metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,"
                        + " output_tokens, cost_usd) VALUES ('use_x', 'ten_a', 'app_a', 'msg_a', 'customer_chat', 'fake', 0, 0,"
                        + " 0)", "null value in column \"paid_by\"");
        refusals.forEach((sql, refusal) -> assertThatThrownBy(() -> pool.inTenantTx(TENANT, tx -> tx.update(sql))).as(sql)
                .isInstanceOf(DatabaseException.class).hasStackTraceContaining(refusal));

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.metering_usage")).containsExactly("0");
        assertThat(sums()).as("sums of refused uses").isEmpty();
    }

    /**
     * A use is only recorded: engine_app may read and add uses, and every way it might change, delete or lock one is
     * refused, by the table's grants or because it does not own the table. The use stays as it was.
     */
    @Test
    void aUseCannotBeChangedDeletedOrLocked() throws SQLException {
        metering.record(use("req_1", 5, 2, "0.000045"));
        List<String> before = TestDatabase.firstColumn(DATABASE, USES);
        Map<String, String> refusals = Map.of(
                "UPDATE metering_usage SET cost_usd = 0", "permission denied",
                "DELETE FROM metering_usage", "permission denied",
                "TRUNCATE metering_usage", "permission denied",
                "SELECT use_id FROM metering_usage FOR UPDATE", "permission denied",
                "ALTER TABLE metering_usage DISABLE ROW LEVEL SECURITY", "must be owner",
                "DROP TABLE metering_usage", "must be owner");

        refusals.forEach((sql, refusal) -> assertThatThrownBy(() -> pool.inTenantTx(TENANT, tx -> sql.startsWith("SELECT")
                        ? tx.query(sql, row -> row.string("use_id")).size() : tx.update(sql)))
                .as(sql).isInstanceOf(DatabaseException.class).hasStackTraceContaining(refusal));

        assertThat(TestDatabase.firstColumn(DATABASE, USES)).isEqualTo(before);
    }
}
