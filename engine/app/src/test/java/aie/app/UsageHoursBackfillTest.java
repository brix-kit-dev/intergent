package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.TestDatabase;
import java.util.TimeZone;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Point 55-1: the uses metered before their hours were summed are in the sums once the script that adds these has run
 * (metering's V5), so a budget still counts them. Metering is migrated up to V4 first, as migrate does it, with uses of
 * several hours, tenants, applications, payers and models; then migrate runs the whole way, on a server whose time zone is
 * half an hour off UTC's hours. From then on each use is added to its hour's sum, and to one from before the script as well.
 */
@Testcontainers
class UsageHoursBackfillTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @Test
    void theUsesFromBeforeTheScriptAreInTheSumsOfTheirHours() throws Exception {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        PGSimpleDataSource owner = new PGSimpleDataSource();
        owner.setUrl(DATABASE.getJdbcUrl());
        owner.setUser("engine_owner");
        owner.setPassword(TestDatabase.OWNER_PASSWORD);
        owner.setOptions("-c row_security=off");
        Flyway.configure().dataSource(owner).schemas("engine").createSchemas(false).table("flyway_history_metering")
                .locations("classpath:db/migration/metering").baselineOnMigrate(true).baselineVersion("0")
                .target("4").load().migrate();
        use("use_1", "ten_1", "app_1", "fake", 1, 10, "0.000001", "2026-11-15T03:00:00Z", "platform");
        use("use_2", "ten_1", "app_1", "fake", 2, 20, "0.0000020", "2026-11-15T03:59:59.999999Z", "platform");
        use("use_3", "ten_1", "app_1", "fake", 4, 40, "0.000004", "2026-11-15T04:00:00Z", "platform");
        use("use_4", "ten_1", "app_1", "fake", 8, 80, "0.000008", "2026-11-15T03:30:00Z", "tenant");
        use("use_5", "ten_1", "app_1", "fake/backup", 16, 160, "0.000016", "2026-11-15T03:30:00Z", "platform");
        use("use_6", "ten_1", "app_2", "fake", 32, 320, "0.000032", "2026-11-15T03:30:00Z", "platform");
        use("use_7", "ten_2", "app_1", "fake", 64, 640, "0.000064", "2026-11-15T03:30:00Z", "platform");

        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
            assertThat(MigrateRole.run(
                            "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                    .isZero();
        } finally {
            TimeZone.setDefault(before);
        }

        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', to_char(hour AT TIME ZONE 'UTC', 'HH24:MI'), tenant_id, application_id, paid_by, model,
                    input_tokens, output_tokens, cost_usd)
                FROM engine.metering_usage_hours ORDER BY 1
                """)).containsExactly(
                "03:00 ten_1 app_1 platform fake 3 30 0.0000030",
                "03:00 ten_1 app_1 platform fake/backup 16 160 0.000016",
                "03:00 ten_1 app_1 tenant fake 8 80 0.000008",
                "03:00 ten_1 app_2 platform fake 32 320 0.000032",
                "03:00 ten_2 app_1 platform fake 64 640 0.000064",
                "04:00 ten_1 app_1 platform fake 4 40 0.000004");
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT relname || ' ' || relforcerowsecurity FROM pg_class
                WHERE oid IN ('engine.metering_usage'::regclass, 'engine.metering_usage_hours'::regclass) ORDER BY relname
                """)).containsExactly("metering_usage true", "metering_usage_hours true");

        use("use_8", "ten_1", "app_1", "fake", 128, 1280, "0.000128", "2026-11-15T03:10:00Z", "platform");

        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', count(*), sum(input_tokens), sum(output_tokens), sum(cost_usd)) FROM engine.metering_usage_hours
                WHERE tenant_id = 'ten_1' AND application_id = 'app_1' AND paid_by = 'platform' AND model = 'fake'
                    AND hour = '2026-11-15T03:00:00Z'
                """)).containsExactly("1 131 1310 0.0001310");
        assertThat(UsageHours.differences(DATABASE)).isEmpty();
    }

    private static void use(String id, String tenant, String application, String model, long in, long out, String cost, String time,
            String paidBy) throws Exception {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd, created_at, paid_by)
                VALUES ('%s', '%s', '%s', 'msg_a', 'customer_chat', '%s', %d, %d, %s, '%s', '%s')
                """.formatted(id, tenant, application, model, in, out, cost, time, paidBy));
    }
}
