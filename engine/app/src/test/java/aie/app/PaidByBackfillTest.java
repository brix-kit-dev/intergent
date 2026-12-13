package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.TestDatabase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Point 53-5-3-1: every model call before who pays was kept went with the platform's key, so the uses metered then are
 * the platform's (metering's V3), and the audit's entries from then name no model key (trust's V4). Metering is migrated
 * up to V2 and the audit up to V3 first, as migrate does it, each with a row of a call; then migrate runs the whole way.
 * From then on a use says who pays itself, as the column has no default.
 */
@Testcontainers
class PaidByBackfillTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @Test
    void theUsesFromBeforeTheScriptsAreThePlatformsAndTheirEntriesNameNoModelKey() throws Exception {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        migrate("metering", "2");
        migrate("trust", "3");
        TestDatabase.asAdmin(DATABASE, """
                SET search_path = engine;
                INSERT INTO metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd)
                VALUES ('use_old', 'ten_1', 'app_1', 'msg_1', 'customer_chat', 'openai/gpt-6-luna', 10, 5, 0.0000035);
                INSERT INTO trust_audit_records (record_id, tenant_id, application_id, end_user_id, conv_id, message_id, task,
                    event, data_class, model, prompt)
                VALUES ('aud_old', 'ten_1', 'app_1', 'eu_1', 'conv_1', 'msg_1', 'customer_chat', 'completed', 'internal',
                    'openai/gpt-6-luna', 'customer_chat/gpt/v1');
                """);

        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT use_id || ' ' || paid_by FROM engine.metering_usage"))
                .containsExactly("use_old platform");
        assertThat(TestDatabase.firstColumn(DATABASE,
                        "SELECT record_id || ' ' || coalesce(model_key_id, '-') FROM engine.trust_audit_records"))
                .containsExactly("aud_old -");
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT table_name || '.' || column_name || ' ' || is_nullable || ' ' || coalesce(column_default, 'no default')
                FROM information_schema.columns
                WHERE table_schema = 'engine' AND (table_name, column_name)
                    IN (('metering_usage', 'paid_by'), ('trust_audit_records', 'model_key_id'))
                ORDER BY table_name
                """)).containsExactly("metering_usage.paid_by NO no default", "trust_audit_records.model_key_id YES no default");
    }

    /** Runs one module's scripts up to this version, as the owner, the way migrate runs them. */
    private static void migrate(String module, String version) {
        PGSimpleDataSource owner = new PGSimpleDataSource();
        owner.setUrl(DATABASE.getJdbcUrl());
        owner.setUser("engine_owner");
        owner.setPassword(TestDatabase.OWNER_PASSWORD);
        owner.setOptions("-c row_security=off");
        Flyway.configure().dataSource(owner).schemas("engine").createSchemas(false).table("flyway_history_" + module)
                .locations("classpath:db/migration/" + module).baselineOnMigrate(true).baselineVersion("0")
                .target(version).load().migrate();
    }
}
