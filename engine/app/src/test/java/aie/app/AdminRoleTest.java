package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ApiKeys;
import aie.core.tenancy.api.ApiVersion;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys.PlacedKey;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.api.SiteKeys;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.core.trust.api.Audit;
import aie.core.trust.api.DataClass;
import aie.core.trust.internal.DatabaseAudit;
import aie.ports.DatabasePort;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the role as an operator would, against the real scripts, and reads the result as the superuser. The role
 * prints new keys, so {@link QuietOutput} keeps what it prints out of the CI log.
 */
@Testcontainers
@ExtendWith(QuietOutput.class)
class AdminRoleTest {

    private static final String AN_ID = "_[0-9A-HJKMNP-TV-Z]{26}";

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
    }

    @BeforeEach
    void startEmpty() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants CASCADE");
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.trust_audit_records");
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.metering_usage, engine.metering_usage_hours, engine.metering_open_calls,"
                + " engine.metering_budgets, engine.metering_own_key_budgets");
    }

    /** The settings a cell gives the role, then the command. A setting given in the command replaces the cell's. */
    private static String[] settings(String... more) {
        List<String> args = new ArrayList<>(List.of("--role=admin"));
        for (String setting : List.of(
                "--engine.database.url=" + DATABASE.getJdbcUrl(),
                "--engine.app.password=" + TestDatabase.APP_PASSWORD,
                "--engine.cell.code=jp1",
                TestApi.REGION_SETTING,
                "--engine.default.monthly.budget.usd=100")) {
            String name = setting.substring(0, setting.indexOf('=') + 1);
            if (Arrays.stream(more).noneMatch(arg -> arg.startsWith(name))) {
                args.add(setting);
            }
        }
        args.addAll(Arrays.asList(more));
        return args.toArray(String[]::new);
    }

    private static int admin(String... args) {
        return AdminRole.run(settings(args));
    }

    /** Runs a command that must succeed and returns what it printed, which must be nothing but the new ID. */
    private static String created(CapturedOutput output, String... args) {
        int before = output.getOut().length();
        assertThat(admin(args)).isZero();
        return output.getOut().substring(before).strip();
    }

    private static List<String> rows(String sql) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, sql);
    }

    @Test
    void createTenantPrintsOnlyTheNewId(CapturedOutput output) {
        assertThat(created(output, "create-tenant")).matches("ten" + AN_ID);
    }

    @Test
    void aNewTenantLivesInThisCellInThePoolWithNoParent(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");

        assertThat(rows("SELECT concat_ws(',', tenant_id, cell_id, isolation_tier, coalesce(parent_tenant_id, '-')) FROM engine.tenancy_tenants"))
                .containsExactly(tenant + ",jp1,pool,-");
    }

    @Test
    void aTenantCanHaveAParent(CapturedOutput output) throws SQLException {
        created(output, "create-tenant", "--parent=ten_elsewhere");

        assertThat(rows("SELECT parent_tenant_id FROM engine.tenancy_tenants")).containsExactly("ten_elsewhere");
    }

    @Test
    void anApplicationIsATestApplicationWithInternalDataByDefault(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);

        assertThat(application).matches("app" + AN_ID);
        assertThat(rows("SELECT concat_ws(',', application_id, tenant_id, environment, default_data_class, api_version) FROM engine.tenancy_applications"))
                .containsExactly(String.join(",", application, tenant, "test", "internal", ApiVersion.CURRENT));
    }

    @Test
    void anApplicationCanBeLiveWithAnotherDataClass(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        created(output, "create-application", "--tenant=" + tenant, "--environment=live", "--data-class=personal");

        assertThat(rows("SELECT environment || ',' || default_data_class FROM engine.tenancy_applications")).containsExactly("live,personal");
    }

    @Test
    void anApplicationNeedsAnExistingTenant(CapturedOutput output) throws SQLException {
        assertThat(admin("create-application", "--tenant=ten_unknown")).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: Tenant ten_unknown does not exist");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_applications")).containsExactly("0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"--environment=staging", "--data-class=secret"})
    void theDatabaseRefusesAValueItDoesNotKnowAndSaysWhy(String option, CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");

        assertThat(admin("create-application", "--tenant=" + tenant, option)).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: ", "violates check constraint");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_applications")).containsExactly("0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "create-everything", "create-tenant create-application"})
    void aWrongCommandIsAUsageError(String words, CapturedOutput output) {
        String[] args = words.isEmpty() ? new String[0] : words.split(" ");

        assertThat(admin(args)).isEqualTo(EngineApplication.EXIT_USAGE);
        assertThat(output.getErr()).contains("Usage: --role=admin <command>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"--tenant=ten_x", "--environmnet=live", "--parent="})
    void aWrongOptionIsAUsageError(String option, CapturedOutput output) throws SQLException {
        assertThat(admin("create-tenant", option)).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("Usage: --role=admin <command>");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_tenants")).containsExactly("0");
    }

    @Test
    void createApplicationNeedsATenant(CapturedOutput output) {
        assertThat(admin("create-application")).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("create-application needs --tenant.");
    }

    @Test
    void createTenantNeedsTheCellCode(CapturedOutput output) {
        assertThat(admin("create-tenant", "--engine.cell.code=")).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("ENGINE_CELL_CODE is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"JP1", "jp_1", "abcdefghi"})
    void aCellCodeThatWouldBreakKeysIsRefused(String cell, CapturedOutput output) throws SQLException {
        assertThat(admin("create-tenant", "--engine.cell.code=" + cell)).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("ENGINE_CELL_CODE must be 1 to 8 lowercase letters and digits");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_tenants")).containsExactly("0");
    }

    @Test
    void aRoleThatFailsTheSelfCheckChangesNothing(CapturedOutput output) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "ALTER ROLE engine_app BYPASSRLS");
        try {
            assertThat(admin("create-tenant")).isEqualTo(EngineApplication.EXIT_FAILED);
        } finally {
            TestDatabase.asAdmin(DATABASE, "ALTER ROLE engine_app NOBYPASSRLS");
        }

        assertThat(output.getErr()).contains("engine_app may not serve traffic: it has BYPASSRLS");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_tenants")).containsExactly("0");
    }

    @Test
    void aWrongPasswordIsAFailureThatDoesNotPrintIt(CapturedOutput output) {
        assertThat(admin("create-tenant", "--engine.app.password=wrong-secret-value")).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("password authentication failed");
        assertThat(output.toString()).doesNotContain("wrong-secret-value");
    }

    @Test
    void missingTheAddressIsAFailureThatNamesIt(CapturedOutput output) {
        assertThat(admin("create-tenant", "--engine.database.url=")).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("ENGINE_DATABASE_URL is required");
    }

    private static String[] issuedKey(CapturedOutput output, String environment) {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant, "--environment=" + environment);
        return created(output, "create-key", "--tenant=" + tenant, "--application=" + application).split(" ");
    }

    @Test
    void createKeyPrintsTheKeyIdAndTheKeyAndKeepsOnlyItsHash(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String[] printed = created(output, "create-key", "--tenant=" + tenant, "--application=" + application).split(" ");

        assertThat(printed).hasSize(2);
        assertThat(printed[0]).matches("key" + AN_ID);
        assertThat(printed[1]).matches("aie_test_jp1_[0-9A-Za-z]{40}");
        assertThat(rows("SELECT concat_ws(',', key_id, tenant_id, application_id, key_hash) FROM engine.tenancy_api_keys"))
                .containsExactly(String.join(",", printed[0], tenant, application, ApiKeys.hash(printed[1])));
    }

    @Test
    void aLiveApplicationGetsALiveKey(CapturedOutput output) {
        assertThat(issuedKey(output, "live")[1]).startsWith("aie_live_jp1_");
    }

    /** Every column of every table, as text: the secret part of the key appears in none of them. */
    @Test
    void theKeyItselfIsStoredNowhere(CapturedOutput output) throws SQLException {
        String secret = issuedKey(output, "test")[1].substring("aie_test_jp1_".length());

        for (String table : rows("SELECT relname FROM pg_class WHERE relnamespace = 'engine'::regnamespace AND relkind = 'r'")) {
            assertThat(rows("SELECT count(*) FROM engine." + table + " t WHERE t::text LIKE '%" + secret + "%'"))
                    .as(table).containsExactly("0");
        }
    }

    @Test
    void twoKeysOfOneApplicationDiffer(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String first = created(output, "create-key", "--tenant=" + tenant, "--application=" + application);
        String second = created(output, "create-key", "--tenant=" + tenant, "--application=" + application);

        assertThat(first.split(" ")[1]).isNotEqualTo(second.split(" ")[1]);
        assertThat(rows("SELECT count(DISTINCT key_hash) FROM engine.tenancy_api_keys")).containsExactly("2");
    }

    @Test
    void aKeyNeedsAnApplicationOfThatTenant(CapturedOutput output) throws SQLException {
        String owner = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + owner);
        String other = created(output, "create-tenant");

        assertThat(admin("create-key", "--tenant=" + other, "--application=" + application)).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: Application " + application + " does not exist in tenant " + other);
        assertThat(rows("SELECT count(*) FROM engine.tenancy_api_keys")).containsExactly("0");
    }

    @Test
    void createKeyNeedsTheApplication(CapturedOutput output) {
        assertThat(admin("create-key", "--tenant=ten_x")).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("create-key needs --application.");
    }

    /** The check behind "only a hash is kept": a key stored in the clear by mistake does not get in. */
    @Test
    void theDatabaseRefusesAKeyStoredInTheClear(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_api_keys (key_id, tenant_id, application_id, key_hash)
                VALUES ('key_x', '%s', '%s', '%s')""".formatted(tenant, application, ApiKeys.issue("test", "jp1"))))
                .hasMessageContaining("tenancy_api_keys_key_hash_check");
    }

    /** A request finds its key by the hash alone, so no two keys may share one, not even across tenants. */
    @Test
    void aHashBelongsToOneKeyOnly(CapturedOutput output) throws SQLException {
        String[] first = issuedKey(output, "test");
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_api_keys (key_id, tenant_id, application_id, key_hash)
                VALUES ('key_x', '%s', '%s', '%s')""".formatted(tenant, application, ApiKeys.hash(first[1]))))
                .hasMessageContaining("tenancy_api_keys_key_hash_key");
    }

    /** Foreign keys ignore row-level security, so this only holds because the tenant is part of the key. */
    @Test
    void aKeyCannotPointAtAnotherTenantsApplication(CapturedOutput output) throws SQLException {
        String owner = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + owner);
        String other = created(output, "create-tenant");

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_api_keys (key_id, tenant_id, application_id, key_hash)
                VALUES ('key_x', '%s', '%s', '%s')""".formatted(other, application, ApiKeys.hash("x"))))
                .hasMessageContaining("violates foreign key constraint");
    }

    @Test
    void theLauncherRunsTheRole(CapturedOutput output) {
        int before = output.getOut().length();

        assertThat(EngineApplication.launch(settings("create-tenant"))).isZero();
        assertThat(output.getOut().substring(before).strip()).matches("ten" + AN_ID);
    }

    /** A tenant and an application of the environment, then a site key for these origins. Prints the ID and the key. */
    private static String[] issuedSiteKey(CapturedOutput output, String environment, String origins) {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant, "--environment=" + environment);
        return created(output, "create-site-key", "--tenant=" + tenant, "--application=" + application, "--origins=" + origins)
                .split(" ");
    }

    /** The origins are kept as a browser writes them, in the order given, without repeats. */
    @Test
    void createSiteKeyPrintsTheIdAndTheKeyAndKeepsOnlyItsHash(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String[] printed = created(output, "create-site-key", "--tenant=" + tenant, "--application=" + application,
                "--origins=https://Shop.Example.com/, http://localhost:3000,https://shop.example.com:443").split(" ");

        assertThat(printed).hasSize(2);
        assertThat(printed[0]).matches("site" + AN_ID);
        assertThat(printed[1]).matches("aie_site_test_jp1_[0-9A-Za-z]{40}");
        assertThat(rows("""
                SELECT concat_ws(',', site_key_id, tenant_id, application_id, key_hash, array_to_string(origins, ' '),
                       revoked_at IS NULL)
                FROM engine.tenancy_site_keys"""))
                .containsExactly(String.join(",", printed[0], tenant, application, SiteKeys.hash(printed[1]),
                        "https://shop.example.com http://localhost:3000", "t"));
    }

    @Test
    void aLiveApplicationGetsALiveSiteKey(CapturedOutput output) {
        assertThat(issuedSiteKey(output, "live", "https://shop.example.com")[1]).startsWith("aie_site_live_jp1_");
    }

    @Test
    void theSiteKeyItselfIsStoredNowhere(CapturedOutput output) throws SQLException {
        String secret = issuedSiteKey(output, "test", "https://shop.example.com")[1].substring("aie_site_test_jp1_".length());

        for (String table : rows("SELECT relname FROM pg_class WHERE relnamespace = 'engine'::regnamespace AND relkind = 'r'")) {
            assertThat(rows("SELECT count(*) FROM engine." + table + " t WHERE t::text LIKE '%" + secret + "%'"))
                    .as(table).containsExactly("0");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://shop.example.com", "https://shop.example.com/cart", "https://*.example.com",
        "shop.example.com", "https://shop.example.com,ftp://shop.example.com", "https://shop.example.com,"})
    void aSiteKeyListsOnlyExactOrigins(String origins, CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);

        assertThat(admin("create-site-key", "--tenant=" + tenant, "--application=" + application, "--origins=" + origins))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: Not an origin a site key may list: ");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_site_keys")).containsExactly("0");
    }

    @Test
    void aSiteKeyListsAtMostTenOrigins(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String eleven = String.join(",", IntStream.rangeClosed(1, 11).mapToObj(i -> "https://shop" + i + ".example").toList());

        assertThat(admin("create-site-key", "--tenant=" + tenant, "--application=" + application, "--origins=" + eleven))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: A site key lists 1 to 10 origins, not 11");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_site_keys")).containsExactly("0");
    }

    @Test
    void aSiteKeyNeedsAnApplicationOfThatTenant(CapturedOutput output) throws SQLException {
        String owner = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + owner);
        String other = created(output, "create-tenant");

        assertThat(admin("create-site-key", "--tenant=" + other, "--application=" + application,
                "--origins=https://shop.example.com")).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: Application " + application + " does not exist in tenant " + other);
        assertThat(rows("SELECT count(*) FROM engine.tenancy_site_keys")).containsExactly("0");
    }

    @Test
    void createSiteKeyNeedsOrigins(CapturedOutput output) {
        assertThat(admin("create-site-key", "--tenant=ten_x", "--application=app_x")).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("create-site-key needs --origins.");
    }

    /** Point 89: every key that works stops at once, each on a line of its own, and create-key issues the next. */
    @Test
    void revokeKeysPrintsTheIdsOfAllTheKeysItStopped(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String first = created(output, "create-key", "--tenant=" + tenant, "--application=" + application).split(" ")[0];
        String second = created(output, "create-key", "--tenant=" + tenant, "--application=" + application).split(" ")[0];

        assertThat(created(output, "revoke-keys", "--tenant=" + tenant, "--application=" + application).lines())
                .containsExactlyInAnyOrder(first, second);

        assertThat(rows("SELECT count(*) FROM engine.tenancy_api_keys WHERE revoked_at IS NOT NULL")).containsExactly("2");
        int before = output.getOut().length();
        assertThat(admin("revoke-keys", "--tenant=" + tenant, "--application=" + application)).isZero();
        assertThat(output.getOut().substring(before)).as("nothing was left to revoke").isEmpty();
    }

    /** An autovacuum may hold the table for longer than a request would wait, and someone makes keys meanwhile. */
    @Test
    void revokeKeysWaitsForAVacuumOfTheTable(CapturedOutput output) throws Exception {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String key = created(output, "create-key", "--tenant=" + tenant, "--application=" + application).split(" ")[0];
        try (ExecutorService thread = Executors.newSingleThreadExecutor();
                Connection vacuum = TestDatabase.admin(DATABASE); Statement statement = vacuum.createStatement()) {
            vacuum.setAutoCommit(false);
            statement.execute("LOCK TABLE engine.tenancy_api_keys IN SHARE UPDATE EXCLUSIVE MODE");
            Future<String> revoked = thread.submit(
                    () -> created(output, "revoke-keys", "--tenant=" + tenant, "--application=" + application));

            assertThatThrownBy(() -> revoked.get(5, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            vacuum.rollback();

            assertThat(revoked.get(10, TimeUnit.SECONDS)).isEqualTo(key);
        }
    }

    @Test
    void revokeKeysNeedsAnApplicationOfThatTenant(CapturedOutput output) throws SQLException {
        String owner = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + owner);
        created(output, "create-key", "--tenant=" + owner, "--application=" + application);
        String other = created(output, "create-tenant");

        assertThat(admin("revoke-keys", "--tenant=" + owner)).isEqualTo(EngineApplication.EXIT_USAGE);
        assertThat(output.getErr()).contains("revoke-keys needs --application.");
        assertThat(admin("revoke-keys", "--tenant=" + other, "--application=" + application)).isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(output.getErr()).contains("Admin failed: Application " + application + " does not exist in tenant " + other);
        assertThat(rows("SELECT count(*) FROM engine.tenancy_api_keys WHERE revoked_at IS NULL")).containsExactly("1");
    }

    /** The row stays, with the moment it was revoked, and a key revoked once cannot be revoked again. */
    @Test
    void revokeSiteKeyPrintsTheIdAndKeepsTheRow(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String siteKeyId = created(output, "create-site-key", "--tenant=" + tenant, "--application=" + application,
                "--origins=https://shop.example.com").split(" ")[0];

        assertThat(created(output, "revoke-site-key", "--tenant=" + tenant, "--site-key=" + siteKeyId)).isEqualTo(siteKeyId);
        assertThat(rows("SELECT count(*) FROM engine.tenancy_site_keys WHERE revoked_at IS NOT NULL")).containsExactly("1");

        assertThat(admin("revoke-site-key", "--tenant=" + tenant, "--site-key=" + siteKeyId)).isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(output.getErr()).contains("Admin failed: Site key " + siteKeyId + " is not an active key of tenant " + tenant);
    }

    /** Row-level security hides another tenant's site key, so it reads as missing and stays as it was. */
    @Test
    void aTenantCannotRevokeAnotherTenantsSiteKey(CapturedOutput output) throws SQLException {
        String siteKeyId = issuedSiteKey(output, "test", "https://shop.example.com")[0];
        String other = created(output, "create-tenant");

        assertThat(admin("revoke-site-key", "--tenant=" + other, "--site-key=" + siteKeyId)).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(rows("SELECT count(*) FROM engine.tenancy_site_keys WHERE revoked_at IS NULL")).containsExactly("1");
    }

    /** The checks behind "only a hash" and "only origins": a value that slipped past the code does not get in. */
    @ParameterizedTest
    @ValueSource(strings = {
        "'%s', '{https://shop.example.com}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{NULL}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{https://shop.example.com,NULL}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{https://shop.example.com/cart}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{shop.example.com}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{\"https://a.example b\"}'",
        "'0000000000000000000000000000000000000000000000000000000000000000', '{https://a.example,https://b.example,https://c.example,"
            + "https://d.example,https://e.example,https://f.example,https://g.example,https://h.example,https://i.example,"
            + "https://j.example,https://k.example}'"
    })
    void theDatabaseRefusesASiteKeyThatIsNotAHashOrOriginsThatAreNotOrigins(String values, CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_site_keys (site_key_id, tenant_id, application_id, key_hash, origins)
                VALUES ('site_x', '%s', '%s', %s)""".formatted(tenant, application, values.formatted(SiteKeys.issue("test", "jp1")))))
                .hasMessageContaining("violates check constraint");
        assertThat(rows("SELECT count(*) FROM engine.tenancy_site_keys")).containsExactly("0");
    }

    @Test
    void theDatabaseTakesTenOriginsAsTheCodeWritesThem(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String application = created(output, "create-application", "--tenant=" + tenant);
        String ten = String.join(",", IntStream.rangeClosed(1, 10).mapToObj(i -> "https://shop" + i + ".example:8443").toList());

        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_site_keys (site_key_id, tenant_id, application_id, key_hash, origins)
                VALUES ('site_x', '%s', '%s', '%s', '{%s,http://localhost:3000}')""".formatted(
                tenant, application, "0".repeat(64), ten.substring(ten.indexOf(',') + 1)));

        assertThat(rows("SELECT cardinality(origins) FROM engine.tenancy_site_keys")).containsExactly("10");
    }

    /** What a command printed on standard output after this point, line by line. */
    private static List<String> printed(CapturedOutput output, int from) {
        return output.getOut().substring(from).lines().toList();
    }

    /** Adds an audit entry of a blocked input, with this ID and time, as the superuser, so its time is the test's. */
    private static void blockedAt(String tenant, String recordId, String time) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.trust_audit_records (record_id, tenant_id, created_at, request_id, application_id, end_user_id,
                    conv_id, task, event, rule)
                VALUES ('%s', '%s', '%s', 'req_1', 'app_a', 'eu_a', 'conv_a', 'customer_chat', 'input_blocked', 'instruction_override')
                """.formatted(recordId, tenant, time));
    }

    /**
     * M3-5-2: audit prints the tenant's entries oldest first, one line of JSON each, its fields always in the same order,
     * with null for those it does not have, and nothing else. Another tenant's entries are not among them. The ID of the
     * model key a call went with comes last, and null for the platform's key (point 53-5-3-1).
     */
    @Test
    void auditPrintsATenantsEntriesOldestFirstOneLineOfJsonEach(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String other = created(output, "create-tenant");
        blockedAt(tenant, "aud_second", "2026-11-02T09:00:00+09:00");
        blockedAt(other, "aud_other", "2026-11-01T12:00:00Z");
        blockedAt(tenant, "aud_first", "2026-11-01T00:00:00.123456Z");
        new DatabaseAudit(PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD), TestApi.AUDIT_MASTER_KEY).add(new Audit.Entry(null, tenant,
                "app_a", "eu_a", "conv_a", "msg_a", "customer_chat", Audit.Event.OUTPUT_BLOCKED, DataClass.SENSITIVE, "fake",
                "customer_chat/fake/v1", "prompt_leak", "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRA"),
                new Audit.Content(null, "What went out before the stop"));
        int from = output.getOut().length();

        assertThat(admin("audit", "--tenant=" + tenant)).isZero();

        List<String> lines = printed(output, from);
        assertThat(lines).hasSize(3);
        assertThat(lines.subList(0, 2)).containsExactly(
                "{\"record_id\":\"aud_first\",\"created_at\":\"2026-11-01T00:00:00.123456Z\",\"request_id\":\"req_1\",\"tenant_id\":\""
                        + tenant + "\",\"application_id\":\"app_a\",\"end_user_id\":\"eu_a\",\"conversation_id\":\"conv_a\","
                        + "\"message_id\":null,\"task\":\"customer_chat\",\"event\":\"input_blocked\",\"data_class\":null,"
                        + "\"model\":null,\"prompt\":null,\"rule\":\"instruction_override\",\"question_hmac\":null,"
                        + "\"answer_hmac\":null,\"key_id\":null,\"model_key_id\":null}",
                "{\"record_id\":\"aud_second\",\"created_at\":\"2026-11-02T00:00:00Z\",\"request_id\":\"req_1\",\"tenant_id\":\""
                        + tenant + "\",\"application_id\":\"app_a\",\"end_user_id\":\"eu_a\",\"conversation_id\":\"conv_a\","
                        + "\"message_id\":null,\"task\":\"customer_chat\",\"event\":\"input_blocked\",\"data_class\":null,"
                        + "\"model\":null,\"prompt\":null,\"rule\":\"instruction_override\",\"question_hmac\":null,"
                        + "\"answer_hmac\":null,\"key_id\":null,\"model_key_id\":null}");
        Map<String, Object> last = JsonMapper.builder().build().readValue(lines.get(2), new TypeReference<LinkedHashMap<String, Object>>() {
        });
        assertThat(last.keySet()).containsExactly("record_id", "created_at", "request_id", "tenant_id", "application_id",
                "end_user_id", "conversation_id", "message_id", "task", "event", "data_class", "model", "prompt", "rule",
                "question_hmac", "answer_hmac", "key_id", "model_key_id");
        assertThat(last.get("record_id").toString()).matches("aud" + AN_ID);
        assertThat(last).containsEntry("request_id", null).containsEntry("message_id", "msg_a")
                .containsEntry("event", "output_blocked").containsEntry("data_class", "sensitive").containsEntry("model", "fake")
                .containsEntry("prompt", "customer_chat/fake/v1").containsEntry("rule", "prompt_leak").containsEntry("question_hmac", null)
                .containsEntry("model_key_id", "mkey_01KCV3T5ZJ8Q9M4N2B7XWD6HRA");
        assertThat(last.get("answer_hmac").toString()).matches("[0-9a-f]{64}");
        assertThat(last.get("key_id").toString()).matches("tk" + AN_ID);
        assertThat(lines.get(2)).doesNotContain("went out");
        assertThat(output.getOut().substring(from)).doesNotContain("aud_other");
    }

    /**
     * M3-5-2: --from and --to take RFC 3339 times with any offset, and the window holds the entries from the first on and
     * before the second; either may be left out. A tenant without entries in it prints nothing.
     */
    @Test
    void auditTakesAWindowOfRfc3339Times(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        blockedAt(tenant, "aud_1", "2026-11-01T00:00:00Z");
        blockedAt(tenant, "aud_2", "2026-11-02T00:00:00Z");
        blockedAt(tenant, "aud_3", "2026-11-03T00:00:00Z");

        assertThat(auditIds(output, "--tenant=" + tenant, "--from=2026-11-02T09:00:00+09:00", "--to=2026-11-03T00:00:00Z"))
                .containsExactly("aud_2");
        assertThat(auditIds(output, "--tenant=" + tenant, "--from=2026-11-02t00:00:00.000001z")).containsExactly("aud_3");
        assertThat(auditIds(output, "--tenant=" + tenant, "--to=2026-11-02T00:00:00.000001Z")).containsExactly("aud_1", "aud_2");
        assertThat(auditIds(output, "--tenant=" + tenant, "--from=2026-11-04T00:00:00Z")).isEmpty();
        assertThat(auditIds(output, "--tenant=ten_without_entries")).isEmpty();
    }

    private static List<String> auditIds(CapturedOutput output, String... options) {
        int from = output.getOut().length();
        String[] args = new String[options.length + 1];
        args[0] = "audit";
        System.arraycopy(options, 0, args, 1, options.length);
        assertThat(admin(args)).isZero();
        JsonMapper json = JsonMapper.builder().build();
        return printed(output, from).stream().map(line -> json.readValue(line, LinkedHashMap.class).get("record_id").toString())
                .toList();
    }

    /**
     * M3-5-2: a time that is not RFC 3339, or a window that does not end after it starts, is a usage error, before the
     * role connects anywhere: here the address names no database at all.
     */
    @ParameterizedTest
    @ValueSource(strings = {"--from=2026-11-21", "--from=2026-11-21T00:00:00", "--from=2026-11-21 00:00:00Z", "--to=2026-11-21T00:00Z",
        "--to=2026-02-30T00:00:00Z", "--to=1763683200", "--from=2026-11-21T00:00:00+0900", "--from=2026-11-21T00:00:00Z --to=2026-11-21T00:00:00Z",
        "--from=2026-11-21T09:00:00+09:00 --to=2026-11-21T00:00:00Z", "--from=2026-11-22T00:00:00Z --to=2026-11-21T00:00:00Z"})
    void aTimeThatIsNotRfc3339OrAWindowThatDoesNotEndAfterItStartsIsAUsageError(String options, CapturedOutput output) {
        int from = output.getOut().length();
        List<String> args = new ArrayList<>(List.of("audit", "--tenant=ten_x", "--engine.database.url=jdbc:postgresql://127.0.0.1:1/none"));
        args.addAll(Arrays.asList(options.split(" (?=--)")));

        assertThat(admin(args.toArray(String[]::new))).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).containsAnyOf("must be an RFC 3339 time, such as 2026-11-21T09:00:00+09:00.",
                "--from must come before --to.");
        assertThat(output.getErr()).contains("Usage: --role=admin <command>", "audit --tenant=<tenant id> [--from=<RFC 3339 time>]");
        assertThat(output.getOut().substring(from)).isEmpty();
    }

    /** M3-5-2: audit needs the tenant, and takes no other option. */
    @ParameterizedTest
    @ValueSource(strings = {"", "--application=app_a", "--tenant=ten_x --since=2026-11-21T00:00:00Z"})
    void auditNeedsItsTenantAndTakesOnlyItsOptions(String options, CapturedOutput output) {
        List<String> args = new ArrayList<>(List.of("audit"));
        if (!options.isEmpty()) {
            args.addAll(Arrays.asList(options.split(" ")));
        }

        assertThat(admin(args.toArray(String[]::new))).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).containsAnyOf("audit needs --tenant.", "audit does not take --application.",
                "audit does not take one of the options it was given.");
    }

    /** This month in the tests' pack's time zone, before and after a command ran, so that a month that ends meanwhile still matches. */
    private static List<String> months(Runnable command) {
        ZoneId zone = RegionPacks.read(TestApi.REGION).policy().timeZone();
        String before = YearMonth.now(zone).toString();
        command.run();
        return List.of(before, YearMonth.now(zone).toString());
    }

    /** Where the tenant stands as one line of JSON, as budget and set-budget print it, in one of these months. */
    private static String standing(String tenant, List<String> months, String line, String limit, boolean own, String spent) {
        String month = months.stream().filter(line::contains).findFirst().orElse(months.getFirst());
        return "{\"tenant_id\":\"" + tenant + "\",\"month\":\"" + month + "\",\"monthly_limit_usd\":\"" + limit
                + "\",\"own_limit\":" + own + ",\"spent_usd\":\"" + spent + "\"}";
    }

    /** Adds a use of the tenant now, as the superuser. */
    private static void used(String tenant, String useId, String cost) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd, paid_by)
                VALUES ('%s', '%s', 'app_a', 'msg_a', 'customer_chat', 'fake', 1, 1, %s, 'platform')
                """.formatted(useId, tenant, cost));
    }

    /** Adds a use of the tenant at this time, as the superuser, so its time is the test's. */
    private static void usedAt(String tenant, String useId, String cost, java.time.Instant time) throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                    output_tokens, cost_usd, created_at, paid_by)
                VALUES ('%s', '%s', 'app_a', 'msg_a', 'customer_chat', 'fake', 1, 1, %s, '%s', 'platform')
                """.formatted(useId, tenant, cost, time));
    }

    /**
     * M3-6-2: budget prints where a tenant stands this month, as one line of JSON and nothing else: the month of the
     * region pack's time zone, the cell's default limit while the tenant has none of its own, and the exact sum of what
     * it spent from the month's first instant in that time zone on, midnight in Tokyo for jp. Another tenant's uses are
     * not its own.
     */
    @Test
    void budgetPrintsWhereATenantStandsThisMonthOneLineOfJson(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String other = created(output, "create-tenant");
        ZoneId zone = RegionPacks.read(TestApi.REGION).policy().timeZone();
        java.time.Instant start = YearMonth.now(zone).atDay(1).atStartOfDay(zone).toInstant();
        used(tenant, "use_1", "0.012207");
        used(tenant, "use_2", "0.000000375");
        usedAt(tenant, "use_start", "0.5", start);
        usedAt(tenant, "use_before", "1000", start.minusNanos(1000));
        used(other, "use_3", "7");
        int from = output.getOut().length();

        List<String> months = months(() -> assertThat(admin("budget", "--tenant=" + tenant)).isZero());

        List<String> lines = printed(output, from);
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst()).isEqualTo(standing(tenant, months, lines.getFirst(), "100", false, "0.512207375"));
    }

    /**
     * M3-6-2: set-budget sets the tenant's own monthly limit, exactly as written, and prints where the tenant stands then,
     * as budget does; setting it again changes it. Every other tenant keeps the default.
     */
    @Test
    void setBudgetSetsATenantsOwnLimitAndPrintsWhereItStands(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String other = created(output, "create-tenant");
        used(tenant, "use_1", "12.5");
        int from = output.getOut().length();

        List<String> set = months(() -> assertThat(admin("set-budget", "--tenant=" + tenant, "--monthly=12.50")).isZero());
        List<String> changed = months(() -> assertThat(admin("set-budget", "--tenant=" + tenant, "--monthly=0030.000001")).isZero());
        List<String> read = months(() -> assertThat(admin("budget", "--tenant=" + tenant)).isZero());
        List<String> others = months(() -> assertThat(admin("budget", "--tenant=" + other)).isZero());

        List<String> lines = printed(output, from);
        assertThat(lines).hasSize(4);
        assertThat(lines.get(0)).isEqualTo(standing(tenant, set, lines.get(0), "12.50", true, "12.5"));
        assertThat(lines.get(1)).isEqualTo(standing(tenant, changed, lines.get(1), "30.000001", true, "12.5"));
        assertThat(lines.get(2)).isEqualTo(standing(tenant, read, lines.get(2), "30.000001", true, "12.5"));
        assertThat(lines.get(3)).isEqualTo(standing(other, others, lines.get(3), "100", false, "0"));
        assertThat(rows("SELECT tenant_id || ' ' || monthly_limit_usd FROM engine.metering_budgets")).containsExactly(tenant + " 30.000001");
    }

    /**
     * Point 53-6-1: set-budget with an application sets that application's monthly limit for its own keys, and prints where
     * it stands; the tenant's own budget stays as it was. budget prints the tenant first, and then each application with
     * such a limit or such uses, in the order of their IDs: what each spent counts in its own line only.
     */
    @Test
    void anApplicationsLimitForItsOwnKeysIsSetAndToldBesideTheTenants(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String limited = created(output, "create-application", "--tenant=" + tenant);
        String using = created(output, "create-application", "--tenant=" + tenant);
        used(tenant, "use_1", "2");
        for (String application : List.of(limited, using)) {
            TestDatabase.asAdmin(DATABASE, """
                    INSERT INTO engine.metering_usage (use_id, tenant_id, application_id, message_id, task, model, input_tokens,
                        output_tokens, cost_usd, paid_by)
                    VALUES ('use_%2$s', '%1$s', '%2$s', 'msg_a', 'customer_chat', 'fake', 1, 1, 0.75, 'tenant')
                    """.formatted(tenant, application));
        }
        int from = output.getOut().length();

        List<String> set = months(() -> assertThat(admin("set-budget", "--tenant=" + tenant, "--application=" + limited,
                "--monthly=5.50")).isZero());
        List<String> read = months(() -> assertThat(admin("budget", "--tenant=" + tenant)).isZero());

        List<String> lines = printed(output, from);
        assertThat(lines).hasSize(4);
        assertThat(lines.get(0)).isEqualTo(ofApplication(limited, standing(tenant, set, lines.get(0), "5.50", true, "0.75")));
        assertThat(lines.get(1)).isEqualTo(standing(tenant, read, lines.get(1), "100", false, "2"));
        assertThat(lines.subList(2, 4)).containsExactly(Stream.of(limited, using).sorted().map(application -> ofApplication(application,
                standing(tenant, read, lines.get(2), application.equals(limited) ? "5.50" : "100", application.equals(limited), "0.75")))
                .toArray(String[]::new));
        assertThat(rows("SELECT application_id || ' ' || monthly_limit_usd FROM engine.metering_own_key_budgets"))
                .containsExactly(limited + " 5.50");
        assertThat(rows("SELECT tenant_id FROM engine.metering_budgets")).isEmpty();
    }

    /** The line of a tenant's standing as it is for one of its applications. */
    private static String ofApplication(String application, String line) {
        return line.replace(",\"month\":", ",\"application_id\":\"" + application + "\",\"month\":");
    }

    /** Point 53-6-1: a limit for own keys needs an application of that very tenant, so a mistyped ID sets nothing. */
    @Test
    void aLimitForOwnKeysNeedsAnApplicationOfTheTenant(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        String others = created(output, "create-application", "--tenant=" + created(output, "create-tenant"));
        int from = output.getOut().length();

        for (String application : List.of("app_nobody", others)) {
            assertThat(admin("set-budget", "--tenant=" + tenant, "--application=" + application, "--monthly=10"))
                    .isEqualTo(EngineApplication.EXIT_FAILED);
            assertThat(output.getErr()).contains("Admin failed: Tenant " + tenant + " has no application " + application);
        }

        assertThat(output.getOut().substring(from)).isEmpty();
        assertThat(rows("SELECT tenant_id FROM engine.metering_own_key_budgets")).isEmpty();
    }

    /** Point 156: how long a tenant's conversations are kept, 365 days unless it has set fewer. */
    @Test
    void howLongConversationsAreKeptIsSetAndTold(CapturedOutput output) throws SQLException {
        String tenant = created(output, "create-tenant");
        int from = output.getOut().length();

        assertThat(admin("retention", "--tenant=" + tenant)).isZero();
        assertThat(admin("set-retention", "--tenant=" + tenant, "--conversation-days=30")).isZero();
        assertThat(admin("set-retention", "--tenant=" + tenant, "--conversation-days=7")).isZero();
        assertThat(admin("retention", "--tenant=" + tenant)).isZero();
        assertThat(admin("retention", "--tenant=ten_nobody")).isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(admin("set-retention", "--tenant=ten_nobody", "--conversation-days=7")).isEqualTo(EngineApplication.EXIT_FAILED);

        String start = "{\"tenant_id\":\"" + tenant + "\",\"conversation_days\":";
        assertThat(printed(output, from)).containsExactly(start + "365,\"own_setting\":false}", start + "30,\"own_setting\":true}",
                start + "7,\"own_setting\":true}", start + "7,\"own_setting\":true}");
        assertThat(output.getErr()).contains("Admin failed: Tenant ten_nobody does not exist");
        assertThat(rows("SELECT tenant_id || ' ' || days FROM engine.conversation_retention")).containsExactly(tenant + " 7");
    }

    /** Point 156: any other number of days is a usage error, before the role connects anywhere. */
    @ParameterizedTest
    @ValueSource(strings = {"0", "6", "366", "-7", "+7", "7.5", "1 year", "99999999999", "７"})
    void aRetentionOutOfRangeIsAUsageError(String days, CapturedOutput output) {
        assertThat(admin("set-retention", "--tenant=ten_x", "--conversation-days=" + days, "--engine.database.url=jdbc:postgresql://127.0.0.1:1/none"))
                .isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("--conversation-days must be a number of days from 7 to 365.",
                "set-retention --tenant=<tenant id> --conversation-days=<7 to 365>");
    }

    /** M3-6-2: a budget is set and read for a tenant of this database only, so a mistyped ID sets nothing and prints nothing. */
    @Test
    void aBudgetNeedsAnExistingTenant(CapturedOutput output) throws SQLException {
        int from = output.getOut().length();

        assertThat(admin("set-budget", "--tenant=ten_nobody", "--monthly=10")).isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(admin("budget", "--tenant=ten_nobody")).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: Tenant ten_nobody does not exist");
        assertThat(output.getOut().substring(from)).isEmpty();
        assertThat(rows("SELECT tenant_id FROM engine.metering_budgets")).isEmpty();
    }

    /**
     * M3-6-2: a monthly budget is a plain number of US dollars, 0 or more; anything else is a usage error, before the role
     * connects anywhere: here the address names no database at all.
     */
    @ParameterizedTest
    @ValueSource(strings = {"-1", "-0.01", "1e3", "12,50", "$5", "5 USD", "USD 5", "lots", ".5", "5.", "+5", "0x10", "５"})
    void aMonthlyBudgetThatIsNoAmountIsAUsageError(String amount, CapturedOutput output) {
        int from = output.getOut().length();

        assertThat(admin("set-budget", "--tenant=ten_x", "--monthly=" + amount, "--engine.database.url=jdbc:postgresql://127.0.0.1:1/none"))
                .isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("--monthly must be a number of US dollars such as 100 or 12.50",
                "set-budget --tenant=<tenant id> [--application=<application id>] --monthly=<US dollars>");
        assertThat(output.getOut().substring(from)).isEmpty();
    }

    /**
     * M3-6-2: a budget command tells the month and the limit as the api does, so it needs the region pack and the cell's
     * default monthly budget, and refuses without them before it connects anywhere.
     */
    @ParameterizedTest
    @ValueSource(strings = {"--deploy.region=", "--deploy.region=xx", "--engine.default.monthly.budget.usd=",
        "--engine.default.monthly.budget.usd=lots", "--engine.default.monthly.budget.usd=-5"})
    void aBudgetCommandNeedsTheRegionPackAndTheDefault(String setting, CapturedOutput output) {
        int from = output.getOut().length();

        assertThat(admin("budget", "--tenant=ten_x", setting, "--engine.database.url=jdbc:postgresql://127.0.0.1:1/none"))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).containsAnyOf("Admin failed: DEPLOY_REGION is required", "Admin failed: DEPLOY_REGION must name a region",
                "Admin failed: ENGINE_DEFAULT_MONTHLY_BUDGET_USD is required",
                "Admin failed: ENGINE_DEFAULT_MONTHLY_BUDGET_USD must be a number of US dollars such as 100 or 12.50");
        assertThat(output.getErr()).doesNotContain("Connection", "127.0.0.1");
        assertThat(output.getOut().substring(from)).isEmpty();
    }

    /**
     * M3-6-2: set-budget needs the tenant and the amount, budget only the tenant, and neither takes another option but
     * set-budget the application whose own keys the limit is for (point 53-6-1).
     */
    @ParameterizedTest
    @ValueSource(strings = {"set-budget", "set-budget --tenant=ten_x", "set-budget --monthly=5", "budget", "budget --tenant=ten_x --monthly=5",
        "budget --tenant=ten_x --application=app_a", "set-budget --application=app_a --monthly=5"})
    void theBudgetCommandsNeedTheirOptionsAndTakeNoOthers(String words, CapturedOutput output) {
        assertThat(admin(words.split(" "))).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).containsAnyOf("set-budget needs --tenant.", "set-budget needs --monthly.", "budget needs --tenant.",
                "budget does not take --monthly.", "budget does not take --application.");
    }

    /** The master key that follows the tests' own (point 53-3). */
    private static final byte[] NEW_MASTER_KEY = TestApi.sessionKey(41);
    private static final String REWRAP = "rewrap-model-keys";
    /** Every row's master key and sealed key, as the superuser reads them, to show that nothing changed. */
    private static final String SEALED = "SELECT concat_ws(' ', model_key_id, master_key_id, sealed) FROM engine.tenancy_model_keys"
            + " ORDER BY model_key_id";

    private static String base64(byte[] key) {
        return Base64.getEncoder().encodeToString(key);
    }

    private static String masterKey(byte[] key) {
        return "--engine.model.keys.master.key=" + base64(key);
    }

    private static String previousMasterKey(byte[] key) {
        return "--engine.model.keys.previous.master.key=" + base64(key);
    }

    /** An application of a new tenant, with an Anthropic key of its own sealed by the master key given. */
    private record Placed(Owner owner, PlacedKey key, ModelKey modelKey) {

        static Placed by(byte[] masterKey, long seed) {
            DatabasePort database = PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD);
            Provisioning provisioning = new DatabaseProvisioning(database);
            String tenant = provisioning.createTenant("jp1", null);
            String application = provisioning.createApplication(tenant, "test", "internal");
            Owner owner = new Owner(provisioning.createKey(tenant, application).keyId(), tenant, application);
            ModelKey modelKey = ModelKey.of(FakeModelKeys.anthropic(seed));
            return new Placed(owner, new DatabaseModelKeys(database, masterKey).place(owner, "anthropic", modelKey, "2026-12-08"),
                    modelKey);
        }

        boolean opensWith(byte[] masterKey) {
            DatabaseModelKeys keys = new DatabaseModelKeys(PgRuntime.connect(DATABASE.getJdbcUrl(),
                    TestDatabase.APP_PASSWORD), masterKey);
            return TestApi.opened(keys, owner.tenantId(), owner.applicationId(), "anthropic")
                    .map(modelKey.reveal()::equals).orElse(false);
        }
    }

    /**
     * Point 53-3: rewrap-model-keys seals the keys of the previous master key again with the master key, in every tenant,
     * and prints one line of JSON: both master keys' IDs, how many keys it sealed again, of how many tenants, and how
     * many it left. Run again, it seals none. Neither master key is shown.
     */
    @Test
    void rewrapModelKeysSealsTheKeysAgainAndPrintsOneLineOfJson(CapturedOutput output) throws Exception {
        Placed first = Placed.by(TestApi.MODEL_KEYS_MASTER_KEY, 60);
        Placed second = Placed.by(TestApi.MODEL_KEYS_MASTER_KEY, 61);
        String newId = TenantKeyProbe.masterKeyId(NEW_MASTER_KEY);
        String previousId = TenantKeyProbe.masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY);

        assertThat(created(output, REWRAP, masterKey(NEW_MASTER_KEY), previousMasterKey(TestApi.MODEL_KEYS_MASTER_KEY)))
                .isEqualTo("{\"master_key_id\":\"" + newId + "\",\"previous_master_key_id\":\"" + previousId
                        + "\",\"rewrapped\":2,\"tenants\":2,\"left\":0}");
        assertThat(rows("SELECT DISTINCT master_key_id FROM engine.tenancy_model_keys")).containsExactly(newId);
        assertThat(first.opensWith(NEW_MASTER_KEY) && second.opensWith(NEW_MASTER_KEY)).isTrue();
        List<String> once = rows(SEALED);

        assertThat(created(output, REWRAP, masterKey(NEW_MASTER_KEY), previousMasterKey(TestApi.MODEL_KEYS_MASTER_KEY)))
                .isEqualTo("{\"master_key_id\":\"" + newId + "\",\"previous_master_key_id\":\"" + previousId
                        + "\",\"rewrapped\":0,\"tenants\":0,\"left\":0}");
        assertThat(rows(SEALED)).isEqualTo(once);
        assertThat(output.toString()).doesNotContain(base64(NEW_MASTER_KEY), base64(TestApi.MODEL_KEYS_MASTER_KEY));
    }

    /**
     * Keys still sealed by a master key the run was not given fail it, by that key's ID and how many, so that the api
     * keeps the master key they need; the line of JSON counts them, and no key changes.
     */
    @Test
    void rewrapModelKeysFailsWhileAMasterKeyItWasNotGivenSealsKeys(CapturedOutput output) throws Exception {
        Placed.by(TestApi.MODEL_KEYS_MASTER_KEY, 62);
        Placed.by(TestApi.MODEL_KEYS_MASTER_KEY, 63);
        List<String> before = rows(SEALED);
        int printed = output.getOut().length();

        assertThat(admin(REWRAP, masterKey(NEW_MASTER_KEY))).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getOut().substring(printed).strip()).isEqualTo("{\"master_key_id\":\""
                + TenantKeyProbe.masterKeyId(NEW_MASTER_KEY) + "\",\"previous_master_key_id\":null,\"rewrapped\":0,"
                + "\"tenants\":0,\"left\":2}");
        assertThat(output.getErr()).contains("Admin failed: model keys are still sealed by a master key this run was not "
                + "given: 2 by " + TenantKeyProbe.masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY) + ". Give that master key as "
                + "ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY, to the api as well, and run rewrap-model-keys again.");
        assertThat(rows(SEALED)).isEqualTo(before);
    }

    /** A key that does not open with the master key its row names fails the run by the key's ID, and stays as it was. */
    @Test
    void rewrapModelKeysFailsOnAKeyThatDoesNotOpen(CapturedOutput output) throws Exception {
        Placed placed = Placed.by(TestApi.MODEL_KEYS_MASTER_KEY, 64);
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.tenancy_model_keys SET sealed = overlay(sealed PLACING CASE WHEN"
                + " substr(sealed, 30, 1) = 'A' THEN 'B' ELSE 'A' END FROM 30 FOR 1)");
        List<String> before = rows(SEALED);

        assertThat(admin(REWRAP, masterKey(NEW_MASTER_KEY), previousMasterKey(TestApi.MODEL_KEYS_MASTER_KEY)))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getErr()).contains("Admin failed: The model key " + placed.key().modelKeyId() + " of application "
                + placed.owner().applicationId() + " does not open with the master key");
        assertThat(rows(SEALED)).isEqualTo(before);
    }

    /**
     * The master keys are refused as the api refuses them, by their variables, before the database, and never shown:
     * none, not base64, not 32 bytes, or a previous one that is the master key.
     */
    @Test
    void rewrapModelKeysRefusesItsMasterKeysBeforeTheDatabase(CapturedOutput output) {
        String shortKey = base64(TestApi.sessionKey(44, 16));
        String longKey = base64(TestApi.sessionKey(44, 33));
        String wrongPassword = "--engine.app.password=wrong-secret-value";

        for (List<String> keys : List.of(List.<String>of(), List.of("--engine.model.keys.master.key=not*base64*master"),
                List.of("--engine.model.keys.master.key=" + shortKey),
                List.of(masterKey(NEW_MASTER_KEY), "--engine.model.keys.previous.master.key=" + longKey),
                List.of(masterKey(NEW_MASTER_KEY), previousMasterKey(NEW_MASTER_KEY)))) {
            List<String> args = new ArrayList<>(List.of(REWRAP, wrongPassword));
            args.addAll(keys);
            assertThat(admin(args.toArray(String[]::new))).as(keys.toString()).isEqualTo(EngineApplication.EXIT_FAILED);
        }

        assertThat(output.getErr()).contains(
                "Admin failed: ENGINE_MODEL_KEYS_MASTER_KEY is required. Make one with: openssl rand -base64 32",
                "Admin failed: ENGINE_MODEL_KEYS_MASTER_KEY is not base64",
                "Admin failed: ENGINE_MODEL_KEYS_MASTER_KEY must hold 32 bytes, and this one holds 16. Make one with: "
                        + "openssl rand -base64 32",
                "Admin failed: ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY must hold 32 bytes, and this one holds 33.",
                "Admin failed: ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY is the same as ENGINE_MODEL_KEYS_MASTER_KEY. It holds the "
                        + "master key before that one, and only while admin rewrap-model-keys seals the keys it sealed again.")
                .doesNotContain("password authentication failed");
        assertThat(output.toString()).doesNotContain("not*base64*master", shortKey, longKey, base64(NEW_MASTER_KEY));
    }

    @Test
    void rewrapModelKeysTakesNoOption(CapturedOutput output) {
        assertThat(admin(REWRAP, "--tenant=ten_x", masterKey(NEW_MASTER_KEY))).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("rewrap-model-keys does not take --tenant.", "Usage: --role=admin <command>",
                "  rewrap-model-keys");
    }

    /** The audit's master key that follows the tests' own (point 73). */
    private static final byte[] NEW_AUDIT_MASTER_KEY = TestApi.sessionKey(43);
    private static final String REWRAP_AUDIT = "rewrap-audit-keys";
    /** Every tenant's audit key as its row keeps it, to show that nothing changed. */
    private static final String WRAPPED = "SELECT concat_ws(' ', k.*) FROM engine.trust_tenant_keys k ORDER BY key_id";

    private static String auditMasterKey(byte[] key) {
        return "--engine.audit.master.key=" + base64(key);
    }

    private static String previousAuditMasterKey(byte[] key) {
        return "--engine.audit.previous.master.key=" + base64(key);
    }

    /** A new tenant that said "Hello?" as something sensitive, so that it has an audit key, wrapped by this master key. */
    private static String tenantWithAnAuditKey(byte[] masterKey) {
        DatabasePort database = PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD);
        String tenant = new DatabaseProvisioning(database).createTenant("jp1", null);
        new DatabaseAudit(database, masterKey).add(new Audit.Entry(null, tenant, "app_a", "eu_a", "conv_a", "msg_a", "customer_chat",
                Audit.Event.MODEL_CALLED, DataClass.SENSITIVE, "fake", "customer_chat/fake/v1", null, null), new Audit.Content("Hello?", null));
        return tenant;
    }

    /**
     * Point 73: rewrap-audit-keys wraps every tenant's audit key of the previous master key again with the master key, and
     * prints one line of JSON. The key itself and its ID stay, so the HMACs of the entries before can still be checked. Run
     * again, it wraps none. Neither master key is shown.
     */
    @Test
    void rewrapAuditKeysWrapsTheKeysAgainAndPrintsOneLineOfJson(CapturedOutput output) throws Exception {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.trust_tenant_keys");
        created(output, "create-tenant");
        String first = tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY);
        String second = tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY);
        String since = tenantWithAnAuditKey(NEW_AUDIT_MASTER_KEY);
        byte[] key = TenantKeyProbe.key(DATABASE, first);
        String ofTheSince = "SELECT concat_ws(' ', k.*) FROM engine.trust_tenant_keys k WHERE tenant_id = '" + since + "'";
        List<String> sinceBefore = rows(ofTheSince);
        List<String> ids = rows("SELECT concat_ws(' ', key_id, tenant_id, created_at) FROM engine.trust_tenant_keys ORDER BY 1");
        String newId = TenantKeyProbe.masterKeyId(NEW_AUDIT_MASTER_KEY);
        String previousId = TenantKeyProbe.masterKeyId(TestApi.AUDIT_MASTER_KEY);

        assertThat(created(output, REWRAP_AUDIT, auditMasterKey(NEW_AUDIT_MASTER_KEY), previousAuditMasterKey(TestApi.AUDIT_MASTER_KEY)))
                .isEqualTo("{\"master_key_id\":\"" + newId + "\",\"previous_master_key_id\":\"" + previousId + "\",\"rewrapped\":2,\"left\":0,\"broken\":0}");

        assertThat(rows("SELECT DISTINCT master_key_id FROM engine.trust_tenant_keys")).containsExactly(newId);
        assertThat(TenantKeyProbe.key(DATABASE, first, NEW_AUDIT_MASTER_KEY)).isEqualTo(key);
        assertThat(TenantKeyProbe.key(DATABASE, second, NEW_AUDIT_MASTER_KEY)).isNotEqualTo(key);
        assertThat(rows(ofTheSince)).isEqualTo(sinceBefore);
        assertThat(rows("SELECT concat_ws(' ', key_id, tenant_id, created_at) FROM engine.trust_tenant_keys ORDER BY 1")).isEqualTo(ids);
        List<String> once = rows(WRAPPED);
        assertThat(created(output, REWRAP_AUDIT, auditMasterKey(NEW_AUDIT_MASTER_KEY), previousAuditMasterKey(TestApi.AUDIT_MASTER_KEY)))
                .isEqualTo("{\"master_key_id\":\"" + newId + "\",\"previous_master_key_id\":\"" + previousId + "\",\"rewrapped\":0,\"left\":0,\"broken\":0}");
        assertThat(rows(WRAPPED)).isEqualTo(once);
        assertThat(output.toString()).doesNotContain(base64(NEW_AUDIT_MASTER_KEY), base64(TestApi.AUDIT_MASTER_KEY), base64(key));
    }

    /** Keys that a master key wrapped which the run was not given fail it, by that key's ID, and stay as they were. */
    @Test
    void rewrapAuditKeysFailsWhileAMasterKeyItWasNotGivenWrapsKeys(CapturedOutput output) throws Exception {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.trust_tenant_keys");
        tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY);
        tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY);
        List<String> before = rows(WRAPPED);
        int printed = output.getOut().length();

        assertThat(admin(REWRAP_AUDIT, auditMasterKey(NEW_AUDIT_MASTER_KEY))).isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getOut().substring(printed).strip()).isEqualTo("{\"master_key_id\":\""
                + TenantKeyProbe.masterKeyId(NEW_AUDIT_MASTER_KEY) + "\",\"previous_master_key_id\":null,\"rewrapped\":0,\"left\":2,\"broken\":0}");
        assertThat(output.getErr()).contains("Admin failed: audit keys are still wrapped by a master key this run was not given: 2 by "
                + TenantKeyProbe.masterKeyId(TestApi.AUDIT_MASTER_KEY) + ". Give that master key as ENGINE_AUDIT_PREVIOUS_MASTER_KEY, "
                + "to the api as well, and run rewrap-audit-keys again.");
        assertThat(rows(WRAPPED)).isEqualTo(before);
    }

    /**
     * Keys that do not open fail the run, each by its ID, and stay as they were. They keep no other tenant's from being wrapped
     * again, and the line of JSON tells whether they alone are left, as then the previous master key has nothing more to open.
     */
    @Test
    void rewrapAuditKeysGoesOnPastKeysThatDoNotOpen(CapturedOutput output) throws Exception {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.trust_tenant_keys");
        List<String> broken = List.of(tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY), tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY));
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.trust_tenant_keys SET wrapped = overlay(wrapped PLACING CASE WHEN"
                + " substr(wrapped, 30, 1) = 'A' THEN 'B' ELSE 'A' END FROM 30 FOR 1)");
        String ofTheBroken = "SELECT concat_ws(' ', k.*) FROM engine.trust_tenant_keys k WHERE tenant_id IN ('" + String.join("', '", broken)
                + "') ORDER BY key_id";
        List<String> before = rows(ofTheBroken);
        String unknown = tenantWithAnAuditKey(TestApi.sessionKey(45));
        String other = tenantWithAnAuditKey(TestApi.AUDIT_MASTER_KEY);
        int printed = output.getOut().length();

        assertThat(admin(REWRAP_AUDIT, auditMasterKey(NEW_AUDIT_MASTER_KEY), previousAuditMasterKey(TestApi.AUDIT_MASTER_KEY)))
                .isEqualTo(EngineApplication.EXIT_FAILED);

        assertThat(output.getOut().substring(printed).strip()).endsWith("\"rewrapped\":1,\"left\":1,\"broken\":2}");
        for (String tenant : broken) {
            assertThat(output.getErr()).contains("Admin failed: The audit key " + rows("SELECT key_id FROM engine.trust_tenant_keys WHERE"
                    + " tenant_id = '" + tenant + "'").getFirst() + " of tenant " + tenant + " does not open with the master key");
        }
        assertThat(output.getErr()).contains("not given: 1 by " + TenantKeyProbe.masterKeyId(TestApi.sessionKey(45)));
        assertThat(rows(ofTheBroken)).isEqualTo(before);
        assertThat(TenantKeyProbe.key(DATABASE, other, NEW_AUDIT_MASTER_KEY)).hasSize(32);

        TestDatabase.asAdmin(DATABASE, "DELETE FROM engine.trust_tenant_keys WHERE tenant_id = '" + unknown + "'");
        assertThat(admin(REWRAP_AUDIT, auditMasterKey(NEW_AUDIT_MASTER_KEY), previousAuditMasterKey(TestApi.AUDIT_MASTER_KEY)))
                .as("with the broken ones alone left").isEqualTo(EngineApplication.EXIT_FAILED);
        assertThat(output.getOut().strip()).endsWith("\"rewrapped\":0,\"left\":0,\"broken\":2}");
    }

    /** The audit's master keys are refused as the api refuses them, by their variables, before the database, and never shown. */
    @Test
    void rewrapAuditKeysRefusesItsMasterKeysBeforeTheDatabase(CapturedOutput output) {
        String shortKey = base64(TestApi.sessionKey(44, 16));
        String longKey = base64(TestApi.sessionKey(44, 33));

        for (List<String> keys : List.of(List.<String>of(), List.of("--engine.audit.master.key=" + shortKey),
                List.of(auditMasterKey(NEW_AUDIT_MASTER_KEY), "--engine.audit.previous.master.key=not*base64*previous"),
                List.of(auditMasterKey(NEW_AUDIT_MASTER_KEY), "--engine.audit.previous.master.key=" + longKey),
                List.of(auditMasterKey(NEW_AUDIT_MASTER_KEY), previousAuditMasterKey(NEW_AUDIT_MASTER_KEY)))) {
            List<String> args = new ArrayList<>(List.of(REWRAP_AUDIT, "--engine.app.password=wrong-secret-value"));
            args.addAll(keys);
            assertThat(admin(args.toArray(String[]::new))).as(keys.toString()).isEqualTo(EngineApplication.EXIT_FAILED);
        }

        assertThat(output.getErr()).contains(
                "Admin failed: ENGINE_AUDIT_MASTER_KEY is required. Make one with: openssl rand -base64 32",
                "Admin failed: ENGINE_AUDIT_MASTER_KEY must hold 32 bytes, and this one holds 16.",
                "Admin failed: ENGINE_AUDIT_PREVIOUS_MASTER_KEY is not base64",
                "Admin failed: ENGINE_AUDIT_PREVIOUS_MASTER_KEY must hold 32 bytes, and this one holds 33.",
                "Admin failed: ENGINE_AUDIT_PREVIOUS_MASTER_KEY is the same as ENGINE_AUDIT_MASTER_KEY. It holds the master key before "
                        + "that one, and only while admin rewrap-audit-keys wraps the keys it wrapped again.")
                .doesNotContain("password authentication failed");
        assertThat(output.toString()).doesNotContain("not*base64*previous", shortKey, longKey, base64(NEW_AUDIT_MASTER_KEY));
    }

    @Test
    void rewrapAuditKeysTakesNoOption(CapturedOutput output) {
        assertThat(admin(REWRAP_AUDIT, "--tenant=ten_x", auditMasterKey(NEW_AUDIT_MASTER_KEY))).isEqualTo(EngineApplication.EXIT_USAGE);

        assertThat(output.getErr()).contains("rewrap-audit-keys does not take --tenant.", "  rewrap-audit-keys");
    }
}
