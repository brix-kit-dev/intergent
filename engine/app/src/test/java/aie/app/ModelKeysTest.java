package aie.app;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ModelKey;
import aie.core.tenancy.api.ModelKeys;
import aie.core.tenancy.api.ModelKeys.PlacedKey;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.api.Provisioning.IssuedKey;
import aie.core.tenancy.internal.DatabaseModelKeys;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.ports.DatabaseException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The applications' own model keys on the real scripts, as engine_app (point 53-2-1): sealed by their master key, one in
 * use per application and provider, wiped when replaced or removed, and out of reach of every other application and
 * tenant. The keys are made up by {@link FakeModelKeys}; no assertion that passes prints one.
 */
@Testcontainers
class ModelKeysTest {

    private static final String ANTHROPIC = "anthropic";
    private static final String OPENAI = "openai";
    private static final String ATTESTED = "2026-12-08";

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;
    private static ModelKeys keys;
    private static Provisioning provisioning;

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = new PgDatabase(
                new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD), Duration.ofSeconds(30));
        keys = new DatabaseModelKeys(database, TestApi.MODEL_KEYS_MASTER_KEY);
        provisioning = new DatabaseProvisioning(database);
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants CASCADE");
    }

    /** A new application of a new tenant, as its server key calls. */
    private static Owner newApplication() {
        return newApplicationOf(provisioning.createTenant("jp1", null));
    }

    private static Owner newApplicationOf(String tenantId) {
        String applicationId = provisioning.createApplication(tenantId, "test", "internal");
        IssuedKey issued = provisioning.createKey(tenantId, applicationId);
        return new Owner(issued.keyId(), tenantId, applicationId);
    }

    private static ModelKey key(long seed) {
        return ModelKey.of(FakeModelKeys.anthropic(seed));
    }

    /** The key in use, opened, compared here so that no failure prints it. */
    private static boolean opensTo(Owner owner, String provider, ModelKey key) {
        return opened(owner, provider).map(key.reveal()::equals).orElse(false);
    }

    private static Optional<String> opened(Owner owner, String provider) {
        return keys.open(owner.tenantId(), owner.applicationId(), provider).map(ModelKey::reveal);
    }

    /**
     * What each row of an application keeps, as the superuser reads it: the ended rows first, then the ones in use, each
     * by when it was placed. Two IDs made in one millisecond need not sort in the order they were made.
     */
    private static List<String> rows(Owner owner) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', provider, last4, CASE WHEN sealed IS NULL THEN 'wiped' ELSE 'sealed' END,
                    CASE WHEN ended_at IS NULL THEN 'in use' ELSE 'ended' END)
                FROM engine.tenancy_model_keys WHERE application_id = '%s'
                ORDER BY ended_at IS NULL, created_at, provider
                """.formatted(owner.applicationId()));
    }

    private static String masterKeyId(byte[] masterKey) throws GeneralSecurityException {
        return TenantKeyProbe.masterKeyId(masterKey);
    }

    /**
     * Opens a sealed key with the tests' own code, so that the tests hold the format, not the code: AES-256-GCM by the
     * master key, a 12-byte nonce first and the 16-byte tag last, bound to model-key, the tenant, the application, the
     * provider and the row's ID, with a NUL between each.
     */
    private static String opensWithTheFormat(String sealed, Owner owner, String provider, String modelKeyId)
            throws GeneralSecurityException {
        byte[] bytes = Base64.getDecoder().decode(sealed);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(TestApi.MODEL_KEYS_MASTER_KEY, "AES"),
                new GCMParameterSpec(128, bytes, 0, 12));
        cipher.updateAAD(String.join("\0", "model-key", owner.tenantId(), owner.applicationId(), provider, modelKeyId)
                .getBytes(UTF_8));
        return new String(cipher.doFinal(bytes, 12, bytes.length - 12), US_ASCII);
    }

    @Test
    void aPlacedKeyOpensAgainAndShowsOnlyItsLastFour() {
        Owner owner = newApplication();
        ModelKey key = key(1);

        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);

        assertThat(placed.modelKeyId()).matches("mkey_[0-9A-Z]{26}");
        assertThat(placed.provider()).isEqualTo(ANTHROPIC);
        assertThat(placed.last4()).isEqualTo(key.reveal().substring(key.reveal().length() - 4));
        assertThat(placed.createdAt()).isNotNull();
        assertThat(keys.list(owner)).containsExactly(placed);
        assertThat(opensTo(owner, ANTHROPIC, key)).isTrue();
        assertThat(opened(owner, OPENAI)).isEmpty();
    }

    /** The row keeps who placed the key under which attestation, the master key's ID, and the key in that format only. */
    @Test
    void theRowKeepsTheKeySealedInItsFormatAndWhoPlacedIt() throws Exception {
        Owner owner = newApplication();
        ModelKey key = key(2);
        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);

        List<String> row = Arrays.asList(TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', tenant_id, application_id, provider, last4, master_key_id, attested_version, attested_by,
                    sealed)
                FROM engine.tenancy_model_keys WHERE model_key_id = '%s'
                """.formatted(placed.modelKeyId())).getFirst().split(" "));

        assertThat(row.subList(0, 7)).containsExactly(owner.tenantId(), owner.applicationId(), ANTHROPIC, placed.last4(),
                masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY), ATTESTED, owner.keyId());
        assertThat(opensWithTheFormat(row.get(7), owner, ANTHROPIC, placed.modelKeyId()).equals(key.reveal())).isTrue();
    }

    /** Not as it is, nor in base64 or hex: the database holds the key nowhere it could be read without the master key. */
    @Test
    void theDatabaseHoldsTheKeyNowhereInTheClear() throws SQLException {
        Owner owner = newApplication();
        ModelKey key = key(3);
        keys.place(owner, ANTHROPIC, key, ATTESTED);
        byte[] bytes = key.reveal().getBytes(US_ASCII);

        String everything = String.join("\n", TestDatabase.firstColumn(DATABASE, "SELECT r::text FROM engine.tenancy_model_keys r"));

        for (String form : List.of(key.reveal(), Base64.getEncoder().encodeToString(bytes),
                Base64.getUrlEncoder().encodeToString(bytes), HexFormat.of().formatHex(bytes))) {
            assertThat(everything.contains(form)).isFalse();
        }
    }

    @Test
    void placingAnotherKeyWipesTheOneInUse() throws SQLException {
        Owner owner = newApplication();
        ModelKey first = key(4);
        ModelKey second = key(5);
        keys.place(owner, ANTHROPIC, first, ATTESTED);

        PlacedKey placed = keys.place(owner, ANTHROPIC, second, ATTESTED);

        assertThat(keys.list(owner)).containsExactly(placed);
        assertThat(opensTo(owner, ANTHROPIC, second)).isTrue();
        assertThat(rows(owner)).containsExactly(
                ANTHROPIC + " " + first.last4() + " wiped ended",
                ANTHROPIC + " " + second.last4() + " sealed in use");
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.tenancy_model_keys WHERE master_key_id IS NULL"))
                .containsExactly("1");
    }

    @Test
    void removingAKeyWipesItAndLeavesNoneInUse() throws SQLException {
        Owner owner = newApplication();
        ModelKey key = key(6);
        keys.place(owner, ANTHROPIC, key, ATTESTED);

        assertThat(keys.remove(owner, ANTHROPIC)).isTrue();

        assertThat(keys.list(owner)).isEmpty();
        assertThat(opened(owner, ANTHROPIC)).isEmpty();
        assertThat(rows(owner)).containsExactly(ANTHROPIC + " " + key.last4() + " wiped ended");
        assertThat(keys.remove(owner, ANTHROPIC)).isFalse();
    }

    @Test
    void anApplicationKeepsOneKeyPerProvider() {
        Owner owner = newApplication();
        ModelKey openAi = ModelKey.of(FakeModelKeys.openAi("proj", 7));
        PlacedKey openAiPlaced = keys.place(owner, OPENAI, openAi, ATTESTED);
        PlacedKey anthropicPlaced = keys.place(owner, ANTHROPIC, key(8), ATTESTED);

        assertThat(keys.list(owner)).containsExactly(anthropicPlaced, openAiPlaced);
        assertThat(keys.remove(owner, ANTHROPIC)).isTrue();
        assertThat(keys.list(owner)).containsExactly(openAiPlaced);
        assertThat(opensTo(owner, OPENAI, openAi)).isTrue();
    }

    /**
     * Row-level security hides another tenant's keys, and the statements name the caller's application, which hides the
     * tenant's other applications. An application named under the wrong tenant reads as missing.
     */
    @Test
    void noOtherApplicationOrTenantReachesAKey() throws SQLException {
        Owner owner = newApplication();
        Owner sibling = newApplicationOf(owner.tenantId());
        Owner stranger = newApplication();
        Owner strangerNamingIt = new Owner(stranger.keyId(), stranger.tenantId(), owner.applicationId());
        ModelKey key = key(9);
        keys.place(owner, ANTHROPIC, key, ATTESTED);

        for (Owner other : List.of(sibling, stranger, strangerNamingIt)) {
            assertThat(keys.list(other)).isEmpty();
            assertThat(opened(other, ANTHROPIC)).isEmpty();
            assertThat(keys.remove(other, ANTHROPIC)).isFalse();
        }
        assertThatThrownBy(() -> keys.place(strangerNamingIt, ANTHROPIC, key(10), ATTESTED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Application " + owner.applicationId() + " does not exist in tenant " + stranger.tenantId());
        assertThat(opensTo(owner, ANTHROPIC, key)).isTrue();
        assertThat(rows(owner)).containsExactly(ANTHROPIC + " " + key.last4() + " sealed in use");
    }

    /** Bound to its row: a sealed key copied into another application's row, or another provider's, does not open there. */
    @Test
    void aSealedKeyMovedToAnotherRowDoesNotOpen() throws SQLException {
        Owner owner = newApplication();
        Owner sibling = newApplicationOf(owner.tenantId());
        ModelKey key = key(11);
        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);
        PlacedKey siblings = keys.place(sibling, ANTHROPIC, key(12), ATTESTED);
        PlacedKey otherProviders = keys.place(owner, OPENAI, key(13), ATTESTED);

        TestDatabase.asAdmin(DATABASE, """
                UPDATE engine.tenancy_model_keys
                SET sealed = (SELECT sealed FROM engine.tenancy_model_keys WHERE model_key_id = '%1$s')
                WHERE model_key_id <> '%1$s'
                """.formatted(placed.modelKeyId()));

        assertThatThrownBy(() -> opened(sibling, ANTHROPIC))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The model key " + siblings.modelKeyId() + " of application " + sibling.applicationId()
                        + " does not open with the master key");
        assertThatThrownBy(() -> opened(owner, OPENAI))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The model key " + otherProviders.modelKeyId() + " of application " + owner.applicationId()
                        + " does not open with the master key");
        assertThat(opensTo(owner, ANTHROPIC, key)).isTrue();
    }

    @Test
    void anotherMasterKeyOpensNoKey() throws GeneralSecurityException {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(14), ATTESTED);
        byte[] another = TestApi.sessionKey(19);

        assertThatThrownBy(() -> new DatabaseModelKeys(database, another).open(owner.tenantId(), owner.applicationId(), ANTHROPIC))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The model key " + placed.modelKeyId() + " of application " + owner.applicationId()
                        + " was sealed by the master key " + masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY) + ", not by this one, "
                        + masterKeyId(another));
    }

    @Test
    void aMasterKeyHolds32Bytes() {
        for (byte[] wrong : Arrays.asList(null, TestApi.sessionKey(19, 16), TestApi.sessionKey(19, 33))) {
            assertThatThrownBy(() -> new DatabaseModelKeys(database, wrong))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("The model keys' master key holds 32 bytes");
        }
    }

    /** Neither is echoed: a caller may have sent a key in its place. */
    @Test
    void aProviderOrVersionThatIsNotWellFormedIsRefusedWithoutBeingEchoed() {
        Owner owner = newApplication();
        ModelKey key = key(15);
        String misplaced = FakeModelKeys.anthropic(16);

        for (String provider : Arrays.asList(null, "", "Anthropic", "anthropic/claude", "-anthropic", "1anthropic", "a".repeat(33),
                misplaced)) {
            assertThatThrownBy(() -> keys.place(owner, provider, key, ATTESTED))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A provider is named after the adapter of its models, such as anthropic: 1 to 32 lower-case "
                            + "letters, digits and -, starting with a letter");
        }
        for (String version : Arrays.asList(null, "", "20261208", "2026-12-8", "2026-13-01", "2026-02-30", "+2026-12-08",
                misplaced)) {
            assertThatThrownBy(() -> keys.place(owner, ANTHROPIC, key, version))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("An attestation's version is a date such as 2026-12-08");
        }
        assertThat(keys.list(owner)).isEmpty();
        assertThat(keys.place(owner, "a".repeat(32), key, "2028-02-29").provider()).isEqualTo("a".repeat(32));
    }

    /**
     * Point 53-2-2, ADR-0002 decision 2: a key whose shape shows it is not an API key is not placed, whoever asks, and
     * nothing of it is kept. The message names its kind, never the key. The api refuses it before it gets here.
     */
    @Test
    void aKeyThatIsNoApiKeyIsNotPlaced() throws SQLException {
        Owner owner = newApplication();
        keys.place(owner, ANTHROPIC, key(20), ATTESTED);

        assertThatThrownBy(() -> keys.place(owner, ANTHROPIC, ModelKey.of(FakeModelKeys.anthropic("oat01", 21)), ATTESTED))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Only an API key is placed, not an OAuth token");
        assertThatThrownBy(() -> keys.place(owner, ANTHROPIC, ModelKey.of(FakeModelKeys.anthropic("ort01", 22)), ATTESTED))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Only an API key is placed, not an OAuth token");
        assertThatThrownBy(() -> keys.place(owner, ANTHROPIC, ModelKey.of(FakeModelKeys.anthropic("admin01", 23)), ATTESTED))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Only an API key is placed, not an admin key");
        assertThatThrownBy(() -> keys.place(owner, ANTHROPIC, ModelKey.of(FakeModelKeys.jwt(24)), ATTESTED))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Only an API key is placed, not a JWT");
        assertThat(opensTo(owner, ANTHROPIC, key(20))).as("the key in use stays").isTrue();
        assertThat(rows(owner)).containsExactly("anthropic " + key(20).last4() + " sealed in use");
    }

    /** engine_app may wipe a key and end its row, and nothing else: no row moves, loses its record, or goes. */
    @Test
    void engineAppMayOnlyWipeAKey() {
        Owner owner = newApplication();
        keys.place(owner, ANTHROPIC, key(17), ATTESTED);

        for (String change : List.of("UPDATE tenancy_model_keys SET last4 = 'zzzz'",
                "UPDATE tenancy_model_keys SET provider = 'openai'",
                "UPDATE tenancy_model_keys SET attested_version = '2026-01-01'",
                "UPDATE tenancy_model_keys SET attested_by = attested_by",
                "UPDATE tenancy_model_keys SET created_at = now()",
                "UPDATE tenancy_model_keys SET application_id = application_id",
                "UPDATE tenancy_model_keys SET model_key_id = model_key_id",
                "DELETE FROM tenancy_model_keys")) {
            assertThatThrownBy(() -> database.inTenantTx(owner.tenantId(), tx -> tx.update(change)))
                    .as(change)
                    .isInstanceOf(DatabaseException.class)
                    .hasStackTraceContaining("permission denied");
        }
    }

    /** The table keeps a sealed key only in a row in use, and a row in use keeps its sealed key and its master key's ID. */
    @Test
    void theTableKeepsASealedKeyOnlyWhileItIsInUse() {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(18), ATTESTED);

        for (String broken : List.of("UPDATE tenancy_model_keys SET ended_at = now()",
                "UPDATE tenancy_model_keys SET sealed = NULL, master_key_id = NULL",
                "UPDATE tenancy_model_keys SET master_key_id = NULL",
                "UPDATE tenancy_model_keys SET sealed = NULL, ended_at = now()")) {
            assertThatThrownBy(() -> database.inTenantTx(owner.tenantId(),
                    tx -> tx.update(broken + " WHERE model_key_id = ?", placed.modelKeyId())))
                    .as(broken)
                    .isInstanceOf(DatabaseException.class)
                    .hasStackTraceContaining("tenancy_model_keys_sealed_while_in_use");
        }
    }

    @Test
    void anApplicationCannotKeepTwoKeysInUseForOneProvider() {
        Owner owner = newApplication();
        keys.place(owner, ANTHROPIC, key(20), ATTESTED);

        assertThatThrownBy(() -> database.inTenantTx(owner.tenantId(), tx -> tx.update("""
                INSERT INTO tenancy_model_keys (model_key_id, tenant_id, application_id, provider, last4, master_key_id, sealed,
                    attested_version, attested_by)
                SELECT 'mkey_second', tenant_id, application_id, provider, last4, master_key_id, sealed, attested_version,
                    attested_by
                FROM tenancy_model_keys
                """)))
                .isInstanceOf(DatabaseException.class)
                .hasStackTraceContaining("tenancy_model_keys_in_use_idx");
    }

    /**
     * Two placements at once for one application and provider both succeed, one after the other, and leave one key in
     * use. The test holds the key in use until both have started; were the application's row not held, both would end
     * that key, and the second to add its own would fail on the index of keys in use.
     */
    @Test
    void twoPlacementsAtOnceLeaveOneKeyInUse() throws Exception {
        Owner owner = newApplication();
        keys.place(owner, ANTHROPIC, key(21), ATTESTED);
        ModelKey first = key(22);
        ModelKey second = key(23);
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement();
                ExecutorService threads = Executors.newFixedThreadPool(2)) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM engine.tenancy_model_keys WHERE ended_at IS NULL FOR UPDATE");
            Future<PlacedKey> one = threads.submit(() -> keys.place(owner, ANTHROPIC, first, ATTESTED));
            Future<PlacedKey> two = threads.submit(() -> keys.place(owner, ANTHROPIC, second, ATTESTED));
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("2")));
            other.commit();

            List<PlacedKey> placed = List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
            assertThat(keys.list(owner)).hasSize(1).first().isIn(placed);
            assertThat(opensTo(owner, ANTHROPIC, first) || opensTo(owner, ANTHROPIC, second)).isTrue();
            assertThat(rows(owner)).hasSize(3).filteredOn(row -> row.endsWith("in use")).hasSize(1);
        }
    }
}
