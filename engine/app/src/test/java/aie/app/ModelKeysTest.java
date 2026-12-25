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
import aie.core.tenancy.internal.DatabaseModelKeys.Rewrapped;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.ports.DatabaseException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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
 * tenant; when the master key changes, opened by the one before it until they are sealed again (point 53-3); and, once
 * their provider refused them, read as refused without being opened, until their application places a key again (point
 * 53-5-4-2). The keys are made up by {@link FakeModelKeys}; no assertion that passes prints one.
 */
@Testcontainers
class ModelKeysTest {

    private static final String ANTHROPIC = "anthropic";
    private static final String OPENAI = "openai";
    private static final String ATTESTED = "2026-12-08";
    /** The master key that follows the tests' own, and one that neither knows (point 53-3). */
    private static final byte[] NEW_MASTER_KEY = TestApi.sessionKey(41);
    private static final byte[] OTHER_MASTER_KEY = TestApi.sessionKey(43);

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
        return TestApi.opened(keys, owner.tenantId(), owner.applicationId(), provider);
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
        return opensWithTheFormat(TestApi.MODEL_KEYS_MASTER_KEY, sealed, owner, provider, modelKeyId);
    }

    private static String opensWithTheFormat(byte[] masterKey, String sealed, Owner owner, String provider, String modelKeyId)
            throws GeneralSecurityException {
        byte[] bytes = Base64.getDecoder().decode(sealed);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(masterKey, "AES"), new GCMParameterSpec(128, bytes, 0, 12));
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
        assertThat(keys.read(owner.tenantId(), owner.applicationId(), ANTHROPIC)).get()
                .as("opened with its ID, and printed without the key (point 53-5-3-3)")
                .returns(placed.modelKeyId(), ModelKeys.InUse::modelKeyId)
                .hasToString("Opened[modelKeyId=" + placed.modelKeyId() + ", key=<masked>]");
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
        assertThat(keys.read(owner.tenantId(), owner.applicationId(), ANTHROPIC).map(ModelKeys.InUse::modelKeyId))
                .as("the ID of the key in use").contains(placed.modelKeyId());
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
     * Point 53-6-1: the providers an application has a key in use for, which tell the gateway whose limit its calls count
     * against. A key counts, refused or not, until it is removed; another application's or another tenant's never do.
     */
    @Test
    void theProvidersInUseAreThoseWithAKeyNotRemovedRefusedOrNot() {
        Owner owner = newApplication();
        Owner sibling = newApplicationOf(owner.tenantId());
        Owner stranger = newApplication();
        Owner strangerNamingIt = new Owner(stranger.keyId(), stranger.tenantId(), owner.applicationId());
        assertThat(keys.providersInUse(owner.tenantId(), owner.applicationId())).isEmpty();

        PlacedKey placed = keys.place(owner, ANTHROPIC, key(30), ATTESTED);
        keys.place(owner, OPENAI, ModelKey.of(FakeModelKeys.openAi("proj", 31)), ATTESTED);
        assertThat(keys.providersInUse(owner.tenantId(), owner.applicationId())).containsExactlyInAnyOrder(ANTHROPIC, OPENAI);
        assertThat(keys.markRefused(owner.tenantId(), owner.applicationId(), placed.modelKeyId(), 401)).isTrue();
        assertThat(keys.remove(owner, OPENAI)).isTrue();

        assertThat(keys.providersInUse(owner.tenantId(), owner.applicationId())).containsExactly(ANTHROPIC);
        for (Owner other : List.of(sibling, stranger, strangerNamingIt)) {
            assertThat(keys.providersInUse(other.tenantId(), other.applicationId())).isEmpty();
        }
        assertThat(keys.remove(owner, ANTHROPIC)).isTrue();
        assertThat(keys.providersInUse(owner.tenantId(), owner.applicationId())).isEmpty();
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
        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);

        for (Owner other : List.of(sibling, stranger, strangerNamingIt)) {
            assertThat(keys.list(other)).isEmpty();
            assertThat(opened(other, ANTHROPIC)).isEmpty();
            assertThat(keys.read(other.tenantId(), other.applicationId(), ANTHROPIC)).isEmpty();
            assertThat(keys.markRefused(other.tenantId(), other.applicationId(), placed.modelKeyId(), 401)).isFalse();
            assertThat(keys.remove(other, ANTHROPIC)).isFalse();
        }
        assertThat(keys.list(owner)).containsExactly(placed);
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

        assertThatThrownBy(() -> new DatabaseModelKeys(database, another)
                .read(owner.tenantId(), owner.applicationId(), ANTHROPIC))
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

    /**
     * engine_app may wipe a key and end its row, or note its refusal (point 53-5-4-2), and nothing else: no row moves,
     * loses its record, or goes.
     */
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

    /**
     * Each row's refusal, as the superuser reads it: the key's ID, whether it is in use, and the status it was refused
     * with.
     */
    private static List<String> refusals(Owner owner) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', model_key_id, CASE WHEN ended_at IS NULL THEN 'in use' ELSE 'ended' END,
                    coalesce(refused_status::text, 'not refused'))
                FROM engine.tenancy_model_keys WHERE application_id = '%s'
                ORDER BY ended_at IS NULL, created_at, provider
                """.formatted(owner.applicationId()));
    }

    private static Optional<ModelKeys.InUse> read(Owner owner, String provider) {
        return keys.read(owner.tenantId(), owner.applicationId(), provider);
    }

    private static boolean markRefused(Owner owner, PlacedKey placed, int status) {
        return keys.markRefused(owner.tenantId(), owner.applicationId(), placed.modelKeyId(), status);
    }

    /**
     * Point 53-5-4-2: a key its provider refused keeps its first refusal alone, when and with which status. It is then
     * read as refused, with its ID and that refusal, and listed with it. It stays in use, and so sealed, until its
     * application replaces or removes it.
     */
    @Test
    void aKeysFirstRefusalIsNotedAndTheKeyIsThenReadAsRefused() throws SQLException {
        Owner owner = newApplication();
        ModelKey key = key(60);
        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);
        assertThat(read(owner, ANTHROPIC)).get().isInstanceOfSatisfying(ModelKeys.Opened.class, opened -> {
            assertThat(opened.modelKeyId()).isEqualTo(placed.modelKeyId());
            assertThat(opened.key().reveal().equals(key.reveal())).as("it opens to the key placed").isTrue();
        });
        Instant before = Instant.now();

        assertThat(markRefused(owner, placed, 401)).isTrue();
        assertThat(markRefused(owner, placed, 403)).as("a later refusal is not noted").isFalse();

        ModelKeys.Refusal refusal = keys.list(owner).getFirst().refusal();
        assertThat(refusal.status()).isEqualTo(401);
        assertThat(refusal.at()).isBetween(before.minusSeconds(5), Instant.now().plusSeconds(5));
        assertThat(keys.list(owner)).containsExactly(
                new PlacedKey(placed.modelKeyId(), ANTHROPIC, placed.last4(), placed.createdAt(), refusal));
        assertThat(read(owner, ANTHROPIC)).contains(new ModelKeys.Refused(placed.modelKeyId(), refusal));
        assertThat(read(owner, OPENAI)).isEmpty();
        assertThat(rows(owner)).containsExactly(ANTHROPIC + " " + key.last4() + " sealed in use");
        assertThat(refusals(owner)).containsExactly(placed.modelKeyId() + " in use 401");
    }

    /** A refused key is read without being opened: a master key that did not seal it reads it all the same. */
    @Test
    void aRefusedKeyIsReadWithoutBeingOpened() {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(61), ATTESTED);
        DatabaseModelKeys another = new DatabaseModelKeys(database, TestApi.sessionKey(19));
        assertThatThrownBy(() -> another.read(owner.tenantId(), owner.applicationId(), ANTHROPIC))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("The model key " + placed.modelKeyId() + " of application "
                        + owner.applicationId() + " was sealed by the master key ");

        markRefused(owner, placed, 402);

        assertThat(another.read(owner.tenantId(), owner.applicationId(), ANTHROPIC)).get()
                .isInstanceOfSatisfying(ModelKeys.Refused.class, refused -> {
                    assertThat(refused.modelKeyId()).isEqualTo(placed.modelKeyId());
                    assertThat(refused.refusal().status()).isEqualTo(402);
                });
    }

    /**
     * A key placed again, the same key or another, is a key of its own that no refusal marks, so answers may go with it
     * again. The ended row keeps the refusal of the key it held.
     */
    @Test
    void aKeyPlacedAgainIsNotRefused() throws SQLException {
        Owner owner = newApplication();
        ModelKey key = key(62);
        PlacedKey refused = keys.place(owner, ANTHROPIC, key, ATTESTED);
        markRefused(owner, refused, 429);

        PlacedKey again = keys.place(owner, ANTHROPIC, key, ATTESTED);

        assertThat(again.modelKeyId()).isNotEqualTo(refused.modelKeyId());
        assertThat(keys.list(owner)).containsExactly(again);
        assertThat(read(owner, ANTHROPIC)).get().isInstanceOfSatisfying(ModelKeys.Opened.class, opened -> {
            assertThat(opened.modelKeyId()).isEqualTo(again.modelKeyId());
            assertThat(opened.key().reveal().equals(key.reveal())).as("it opens to the key placed again").isTrue();
        });
        assertThat(refusals(owner)).containsExactly(refused.modelKeyId() + " ended 429",
                again.modelKeyId() + " in use not refused");
    }

    /** Noting a refusal, even of every key at once, reaches the tenant's own keys alone, by row-level security. */
    @Test
    void noRefusalReachesAnotherTenantsKey() throws SQLException {
        Owner owner = newApplication();
        Owner stranger = newApplication();
        PlacedKey owners = keys.place(owner, ANTHROPIC, key(70), ATTESTED);
        PlacedKey strangers = keys.place(stranger, ANTHROPIC, key(71), ATTESTED);

        int noted = database.inTenantTx(owner.tenantId(),
                tx -> tx.update("UPDATE tenancy_model_keys SET refused_at = now(), refused_status = 401"));

        assertThat(noted).isEqualTo(1);
        assertThat(refusals(owner)).containsExactly(owners.modelKeyId() + " in use 401");
        assertThat(refusals(stranger)).containsExactly(strangers.modelKeyId() + " in use not refused");
    }

    /** A key replaced or removed since it was read is no longer in use, so its refusal is not noted. */
    @Test
    void theRefusalOfAKeyNoLongerInUseIsNotNoted() throws SQLException {
        Owner owner = newApplication();
        PlacedKey replaced = keys.place(owner, ANTHROPIC, key(63), ATTESTED);
        PlacedKey removed = keys.place(owner, OPENAI, key(64), ATTESTED);
        PlacedKey inUse = keys.place(owner, ANTHROPIC, key(65), ATTESTED);
        keys.remove(owner, OPENAI);

        assertThat(markRefused(owner, replaced, 401)).isFalse();
        assertThat(markRefused(owner, removed, 401)).isFalse();

        assertThat(refusals(owner)).containsExactlyInAnyOrder(replaced.modelKeyId() + " ended not refused",
                removed.modelKeyId() + " ended not refused", inUse.modelKeyId() + " in use not refused");
        assertThat(read(owner, ANTHROPIC)).get().returns(inUse.modelKeyId(), ModelKeys.InUse::modelKeyId)
                .isInstanceOf(ModelKeys.Opened.class);
    }

    /**
     * Two refusals of one key at once note one, the first: the second waits for it, and then finds the key refused. The
     * test holds the key's row until both have started.
     */
    @Test
    void twoRefusalsAtOnceNoteOne() throws Exception {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(66), ATTESTED);
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement();
                ExecutorService threads = Executors.newFixedThreadPool(2)) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM engine.tenancy_model_keys WHERE ended_at IS NULL FOR UPDATE");
            Future<Boolean> one = threads.submit(() -> markRefused(owner, placed, 401));
            Future<Boolean> two = threads.submit(() -> markRefused(owner, placed, 403));
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("2")));
            other.commit();

            boolean first = one.get(10, TimeUnit.SECONDS);
            boolean second = two.get(10, TimeUnit.SECONDS);
            assertThat(first != second).as("one of them noted the refusal, and only one").isTrue();
            assertThat(refusals(owner)).containsExactly(placed.modelKeyId() + " in use " + (first ? 401 : 403));
        }
    }

    /** A provider refuses a key with a 4xx: any other status is a mistake, which notes nothing. */
    @Test
    void aRefusalHasItsTimeAndA4xx() {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(67), ATTESTED);

        for (int status : List.of(0, 200, 399, 500, 529)) {
            assertThatThrownBy(() -> markRefused(owner, placed, status))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A provider refuses a key with a 4xx, not " + status);
        }
        assertThat(keys.list(owner)).containsExactly(placed);
        assertThat(new ModelKeys.Refusal(Instant.EPOCH, 400).status()).isEqualTo(400);
        assertThat(new ModelKeys.Refusal(Instant.EPOCH, 499).status()).isEqualTo(499);
        assertThatThrownBy(() -> new ModelKeys.Refusal(Instant.EPOCH, 500)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A provider refuses a key with a 4xx, not 500");
        assertThatThrownBy(() -> new ModelKeys.Refusal(null, 401)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A refusal has its time");
        for (ModelKeys.Refusal refusal : Arrays.asList(null, new ModelKeys.Refusal(Instant.EPOCH, 401))) {
            assertThatThrownBy(() -> new ModelKeys.Refused(refusal == null ? placed.modelKeyId() : null, refusal))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A refused key has its ID and its refusal");
        }
    }

    /** The table keeps a refusal's time and status together, and the status is a 4xx. */
    @Test
    void theTableKeepsARefusalsTimeAndStatusTogether() {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(68), ATTESTED);

        for (String broken : List.of("UPDATE tenancy_model_keys SET refused_at = now()",
                "UPDATE tenancy_model_keys SET refused_status = 401")) {
            assertThatThrownBy(() -> database.inTenantTx(owner.tenantId(),
                    tx -> tx.update(broken + " WHERE model_key_id = ?", placed.modelKeyId())))
                    .as(broken)
                    .isInstanceOf(DatabaseException.class)
                    .hasStackTraceContaining("tenancy_model_keys_refused_with_its_status");
        }
        for (int status : List.of(399, 500)) {
            assertThatThrownBy(() -> database.inTenantTx(owner.tenantId(), tx -> tx.update(
                    "UPDATE tenancy_model_keys SET refused_at = now(), refused_status = ? WHERE model_key_id = ?",
                    status, placed.modelKeyId())))
                    .as(Integer.toString(status))
                    .isInstanceOf(DatabaseException.class)
                    .hasStackTraceContaining("tenancy_model_keys_refused_status_check");
        }
    }

    /**
     * Point 53-3 with 53-5-4-2: the rewrap seals a refused key again, as any key in use, and leaves it refused. Though
     * no one opens it, it is sealed whole, as the next change of the master key opens each key in use to seal it again.
     */
    @Test
    void theRewrapSealsARefusedKeyAgainAndLeavesItRefused() throws Exception {
        Owner owner = newApplication();
        ModelKey key = key(69);
        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);
        markRefused(owner, placed, 403);
        ModelKeys.Refusal refusal = keys.list(owner).getFirst().refusal();

        Rewrapped rewrapped = new DatabaseModelKeys(database, NEW_MASTER_KEY, TestApi.MODEL_KEYS_MASTER_KEY).rewrap();

        assertThat(rewrapped.keys()).isEqualTo(1);
        assertThat(sealedBy(owner)).containsExactly("anthropic " + masterKeyId(NEW_MASTER_KEY));
        DatabaseModelKeys after = new DatabaseModelKeys(database, NEW_MASTER_KEY);
        assertThat(after.read(owner.tenantId(), owner.applicationId(), ANTHROPIC))
                .contains(new ModelKeys.Refused(placed.modelKeyId(), refusal));
        assertThat(new DatabaseModelKeys(database, OTHER_MASTER_KEY, NEW_MASTER_KEY).rewrap().keys())
                .as("the next change of the master key opens it").isEqualTo(1);
        assertThat(sealedBy(owner)).containsExactly("anthropic " + masterKeyId(OTHER_MASTER_KEY));
    }

    /** The ID of the master key that seals each key in use of the application, by provider, as the superuser reads it. */
    private static List<String> sealedBy(Owner owner) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', provider, master_key_id) FROM engine.tenancy_model_keys
                WHERE application_id = '%s' AND ended_at IS NULL ORDER BY provider
                """.formatted(owner.applicationId()));
    }

    /** A row's sealed key, as the superuser reads it. */
    private static String sealedOf(String modelKeyId) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT sealed FROM engine.tenancy_model_keys WHERE model_key_id = '" + modelKeyId
                + "'").getFirst();
    }

    /** Every row as the superuser reads it, sealed key and all, to show that nothing changed. */
    private static List<String> everyRow() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT concat_ws(' ', t.*) FROM engine.tenancy_model_keys t ORDER BY model_key_id");
    }

    private static boolean opensTo(ModelKeys store, Owner owner, String provider, ModelKey key) {
        return TestApi.opened(store, owner.tenantId(), owner.applicationId(), provider).map(key.reveal()::equals)
                .orElse(false);
    }

    /** Point 53-3: while the master key changes, the one before it opens the keys it sealed, and seals none. */
    @Test
    void thePreviousMasterKeyOpensTheKeysItSealedAndSealsNone() throws Exception {
        Owner owner = newApplication();
        ModelKey before = key(40);
        keys.place(owner, ANTHROPIC, before, ATTESTED);
        DatabaseModelKeys changing = new DatabaseModelKeys(database, NEW_MASTER_KEY, TestApi.MODEL_KEYS_MASTER_KEY);
        ModelKey after = key(41);

        changing.place(owner, OPENAI, after, ATTESTED);

        assertThat(opensTo(changing, owner, ANTHROPIC, before)).isTrue();
        assertThat(opensTo(changing, owner, OPENAI, after)).isTrue();
        assertThat(sealedBy(owner)).containsExactly("anthropic " + masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY),
                "openai " + masterKeyId(NEW_MASTER_KEY));
        assertThatThrownBy(() -> opened(owner, OPENAI))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith(" was sealed by the master key " + masterKeyId(NEW_MASTER_KEY) + ", not by this one, "
                        + masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY));
    }

    /** A key that neither master key sealed is named with both. */
    @Test
    void aKeyOfAThirdMasterKeyDoesNotOpenWhileTheMasterKeyChanges() throws GeneralSecurityException {
        Owner owner = newApplication();
        PlacedKey placed = keys.place(owner, ANTHROPIC, key(42), ATTESTED);

        assertThatThrownBy(() -> new DatabaseModelKeys(database, NEW_MASTER_KEY, OTHER_MASTER_KEY)
                .read(owner.tenantId(), owner.applicationId(), ANTHROPIC))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The model key " + placed.modelKeyId() + " of application " + owner.applicationId()
                        + " was sealed by the master key " + masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY) + ", not by this one, "
                        + masterKeyId(NEW_MASTER_KEY) + ", nor by the previous one, " + masterKeyId(OTHER_MASTER_KEY));
    }

    @Test
    void aPreviousMasterKeyHolds32BytesAndIsNotTheMasterKey() {
        for (byte[] wrong : List.of(TestApi.sessionKey(44, 16), TestApi.sessionKey(44, 33))) {
            assertThatThrownBy(() -> new DatabaseModelKeys(database, NEW_MASTER_KEY, wrong))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("The model keys' previous master key holds 32 bytes");
        }
        assertThatThrownBy(() -> new DatabaseModelKeys(database, NEW_MASTER_KEY, NEW_MASTER_KEY.clone()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The model keys' previous master key is the master key itself");
    }

    /**
     * Point 53-3: the rewrap seals every key in use of the previous master key again with the master key, in every tenant,
     * and leaves the ended rows wiped. A key that the master key sealed already, placed since it came, stays as it is and
     * is not counted. Each key then opens with the new master key alone, in the format. Run again, it finds nothing more
     * to do.
     */
    @Test
    void theRewrapSealsEveryKeyOfThePreviousMasterKeyAgainInEveryTenant() throws Exception {
        Owner first = newApplication();
        Owner second = newApplicationOf(first.tenantId());
        Owner other = newApplication();
        newApplication();
        ModelKey replaced = key(45);
        ModelKey firstsAnthropic = key(46);
        ModelKey firstsOpenai = key(47);
        ModelKey seconds = key(48);
        ModelKey others = key(49);
        keys.place(first, ANTHROPIC, replaced, ATTESTED);
        PlacedKey placed = keys.place(first, ANTHROPIC, firstsAnthropic, ATTESTED);
        keys.place(first, OPENAI, firstsOpenai, ATTESTED);
        keys.place(second, ANTHROPIC, seconds, ATTESTED);
        keys.place(other, ANTHROPIC, others, ATTESTED);
        DatabaseModelKeys changing = new DatabaseModelKeys(database, NEW_MASTER_KEY, TestApi.MODEL_KEYS_MASTER_KEY);
        ModelKey placedSince = key(59);
        PlacedKey since = changing.place(second, OPENAI, placedSince, ATTESTED);
        String sealedSince = sealedOf(since.modelKeyId());
        String newId = masterKeyId(NEW_MASTER_KEY);
        String previousId = masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY);

        Rewrapped rewrapped = changing.rewrap();

        assertThat(rewrapped).isEqualTo(new Rewrapped(newId, previousId, 4, 2, Map.of()));
        assertThat(rewrapped.leftKeys()).isZero();
        DatabaseModelKeys renewed = new DatabaseModelKeys(database, NEW_MASTER_KEY);
        assertThat(opensTo(renewed, first, ANTHROPIC, firstsAnthropic) && opensTo(renewed, first, OPENAI, firstsOpenai)
                && opensTo(renewed, second, ANTHROPIC, seconds) && opensTo(renewed, other, ANTHROPIC, others)
                && opensTo(renewed, second, OPENAI, placedSince)).isTrue();
        assertThat(sealedBy(first)).containsExactly("anthropic " + newId, "openai " + newId);
        assertThat(sealedBy(second)).containsExactly("anthropic " + newId, "openai " + newId);
        assertThat(sealedOf(since.modelKeyId())).isEqualTo(sealedSince);
        assertThat(sealedBy(other)).containsExactly("anthropic " + newId);
        assertThat(rows(first)).containsExactly("anthropic " + replaced.last4() + " wiped ended",
                "anthropic " + firstsAnthropic.last4() + " sealed in use", "openai " + firstsOpenai.last4() + " sealed in use");
        assertThat(opensWithTheFormat(NEW_MASTER_KEY, sealedOf(placed.modelKeyId()), first, ANTHROPIC, placed.modelKeyId())
                .equals(firstsAnthropic.reveal())).isTrue();
        List<String> once = everyRow();

        assertThat(new DatabaseModelKeys(database, NEW_MASTER_KEY, TestApi.MODEL_KEYS_MASTER_KEY).rewrap())
                .isEqualTo(new Rewrapped(newId, previousId, 0, 0, Map.of()));
        assertThat(everyRow()).isEqualTo(once);
    }

    /**
     * Keys sealed by a master key that the rewrap was not given are left as they are, and counted by that key's ID; given
     * the one before, it seals those of that one again and still leaves the others.
     */
    @Test
    void theRewrapLeavesTheKeysOfAMasterKeyItWasNotGiven() throws Exception {
        Owner first = newApplication();
        Owner other = newApplication();
        keys.place(first, ANTHROPIC, key(50), ATTESTED);
        keys.place(other, ANTHROPIC, key(51), ATTESTED);
        ModelKey third = key(52);
        new DatabaseModelKeys(database, OTHER_MASTER_KEY).place(other, OPENAI, third, ATTESTED);
        String newId = masterKeyId(NEW_MASTER_KEY);
        String previousId = masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY);
        String otherId = masterKeyId(OTHER_MASTER_KEY);
        List<String> before = everyRow();

        Rewrapped without = new DatabaseModelKeys(database, NEW_MASTER_KEY).rewrap();

        assertThat(without).isEqualTo(new Rewrapped(newId, null, 0, 0, Map.of(previousId, 2, otherId, 1)));
        assertThat(without.leftKeys()).isEqualTo(3);
        assertThat(everyRow()).isEqualTo(before);

        Rewrapped with = new DatabaseModelKeys(database, NEW_MASTER_KEY, TestApi.MODEL_KEYS_MASTER_KEY).rewrap();

        assertThat(with).isEqualTo(new Rewrapped(newId, previousId, 2, 2, Map.of(otherId, 1)));
        assertThat(sealedBy(other)).containsExactly("anthropic " + newId, "openai " + otherId);
        assertThat(opensTo(new DatabaseModelKeys(database, OTHER_MASTER_KEY), other, OPENAI, third)).isTrue();
    }

    /**
     * A key that its application replaces while the rewrap is under way is not sealed again: the rewrap read it in use,
     * then its UPDATE waits for the placement that holds the row, and finds the row ended. The test holds the row with
     * the change a placement makes to it until the rewrap waits.
     */
    @Test
    void aKeyEndedWhileTheRewrapWaitsStaysWiped() throws Exception {
        Owner owner = newApplication();
        ModelKey key = key(53);
        PlacedKey placed = keys.place(owner, ANTHROPIC, key, ATTESTED);
        DatabaseModelKeys changing = new DatabaseModelKeys(database, NEW_MASTER_KEY, TestApi.MODEL_KEYS_MASTER_KEY);
        Rewrapped rewrapped;
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement();
                ExecutorService thread = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            statement.execute("UPDATE engine.tenancy_model_keys SET master_key_id = NULL, sealed = NULL, ended_at = now()"
                    + " WHERE model_key_id = '" + placed.modelKeyId() + "'");
            Future<Rewrapped> rewrap = thread.submit(changing::rewrap);
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("1")));
            other.commit();
            rewrapped = rewrap.get(10, TimeUnit.SECONDS);
        }

        assertThat(rewrapped).isEqualTo(new Rewrapped(masterKeyId(NEW_MASTER_KEY), masterKeyId(TestApi.MODEL_KEYS_MASTER_KEY), 0,
                0, Map.of()));
        assertThat(rows(owner)).containsExactly("anthropic " + key.last4() + " wiped ended");
    }

    /**
     * The system function of tenancy's V17 finds the tenants that hold a key in use sealed by another master key than the
     * one given, and no other: not one whose keys that master key sealed, nor one whose keys have all ended.
     */
    @Test
    void theSystemFunctionFindsOnlyTheTenantsToRewrap() throws Exception {
        Owner sealedByThePrevious = newApplication();
        keys.place(sealedByThePrevious, ANTHROPIC, key(54), ATTESTED);
        Owner sealedByTheNew = newApplication();
        new DatabaseModelKeys(database, NEW_MASTER_KEY).place(sealedByTheNew, ANTHROPIC, key(55), ATTESTED);
        Owner removed = newApplication();
        keys.place(removed, ANTHROPIC, key(56), ATTESTED);
        keys.remove(removed, ANTHROPIC);
        newApplication();
        String newId = masterKeyId(NEW_MASTER_KEY);

        List<String> found = database.inSystemTx("a test", tx -> tx.query("SELECT tenant_id FROM tenancy_find_tenants_to_rewrap(?)",
                row -> row.string("tenant_id"), newId));

        assertThat(found).containsExactly(sealedByThePrevious.tenantId());
    }

    /** The function's read policy is engine_system's alone: engine_app without a tenant still reads no key. */
    @Test
    void engineAppStillSeesNoModelKeyWithoutATenant() {
        keys.place(newApplication(), ANTHROPIC, key(57), ATTESTED);

        List<String> seen = database.inSystemTx("a test", tx -> tx.query("SELECT model_key_id FROM tenancy_model_keys",
                row -> row.string("model_key_id")));

        assertThat(seen).isEmpty();
    }

    /** engine_system reads the two columns the function needs: never a sealed key, nor whose key it is. */
    @Test
    void engineSystemReadsOnlyTheTenantAndTheMasterKey() throws SQLException {
        keys.place(newApplication(), ANTHROPIC, key(58), ATTESTED);

        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT string_agg(column_name, ' ' ORDER BY column_name) FROM information_schema.column_privileges
                WHERE grantee = 'engine_system' AND table_name = 'tenancy_model_keys' AND privilege_type = 'SELECT'
                """)).containsExactly("master_key_id tenant_id");
        for (String column : List.of("sealed", "application_id", "last4")) {
            assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE,
                    "SET ROLE engine_system; SELECT " + column + " FROM engine.tenancy_model_keys"))
                    .as(column)
                    .hasMessageContaining("permission denied for table tenancy_model_keys");
        }
    }

    /** The connection opens outside the assertion, so a role that cannot log in does not pass for the wrong reason. */
    @Test
    void noOtherRoleMayCallTheRewrapsFunction() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                CREATE ROLE outsider LOGIN PASSWORD 'outsider-password';
                GRANT USAGE ON SCHEMA engine TO outsider;
                DO $$ BEGIN EXECUTE format('GRANT CONNECT ON DATABASE %I TO outsider', current_database()); END $$;
                """);
        try (Connection outsider = TestDatabase.connect(DATABASE, "outsider", "outsider-password");
                Statement statement = outsider.createStatement()) {
            assertThatThrownBy(() -> statement.executeQuery("SELECT * FROM engine.tenancy_find_tenants_to_rewrap('0123456789abcdef')"))
                    .hasMessageContaining("permission denied for function tenancy_find_tenants_to_rewrap");
        }
    }
}
