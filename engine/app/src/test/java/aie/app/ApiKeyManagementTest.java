package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ApiKeyManagement;
import aie.core.tenancy.api.ApiKeyManagement.CreatedKey;
import aie.core.tenancy.api.ApiKeyManagement.KeyStoppedException;
import aie.core.tenancy.api.ApiKeyManagement.WorkingKey;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.api.Provisioning.IssuedKey;
import aie.core.tenancy.internal.DatabaseApiKeyLookup;
import aie.core.tenancy.internal.DatabaseApiKeyManagement;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.ports.DatabaseException;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Creating, listing and revoking keys on the real scripts, as engine_app, the way /v1/api-keys and admin do it. */
@Testcontainers
class ApiKeyManagementTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static ApiKeyLookup lookup;
    private static ApiKeyManagement management;
    private static Provisioning provisioning;

    /** A key as its caller sees it: the key itself and whose it is. */
    private record Held(String key, Owner owner) {
    }

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        PgDatabase database = new PgDatabase(
                new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD), Duration.ofSeconds(30));
        lookup = new DatabaseApiKeyLookup(database);
        management = new DatabaseApiKeyManagement(database);
        provisioning = new DatabaseProvisioning(database);
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants CASCADE");
    }

    private static String newApplication(String tenantId) {
        return provisioning.createApplication(tenantId, "test", "internal");
    }

    private static Held newKey(String tenantId, String applicationId) {
        IssuedKey issued = provisioning.createKey(tenantId, applicationId);
        return new Held(issued.key(), new Owner(issued.keyId(), tenantId, applicationId));
    }

    private static Held newKeyOfANewTenant() {
        String tenantId = provisioning.createTenant("jp1", null);
        return newKey(tenantId, newApplication(tenantId));
    }

    private static List<String> revokeKeys(String tenantId, String applicationId) {
        List<String> revoked = new ArrayList<>();
        provisioning.revokeKeys(tenantId, applicationId, revoked::add);
        return revoked;
    }

    private static boolean works(Held held) {
        return lookup.find(held.key()).isPresent();
    }

    private static String revokedAt(Held held) throws SQLException {
        return TestDatabase.firstColumn(DATABASE,
                "SELECT revoked_at::text FROM engine.tenancy_api_keys WHERE key_id = '" + held.owner().keyId() + "'").get(0);
    }

    private static String keyColumn(String column, String keyId) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT " + column + " FROM engine.tenancy_api_keys WHERE key_id = '" + keyId + "'").get(0);
    }

    /** Old and new keys work side by side, which is how a key is rotated. */
    @Test
    void aCreatedKeyWorksForTheCallersApplicationNextToTheOldOne() {
        Held held = newKeyOfANewTenant();

        CreatedKey created = management.create(held.owner(), "second", null);

        assertThat(lookup.find(created.key()))
                .contains(new Owner(created.keyId(), held.owner().tenantId(), held.owner().applicationId()));
        assertThat(works(held)).isTrue();
    }

    @Test
    void aCreatedKeyTakesTheEnvironmentOfTheApplicationAndTheCellOfTheTenant() {
        String tenant = provisioning.createTenant("jp2", null);
        Held held = newKey(tenant, provisioning.createApplication(tenant, "live", "internal"));

        assertThat(management.create(held.owner(), null, null).key()).startsWith("aie_live_jp2_");
    }

    @Test
    void theNameAndTheTimeOfCreationAreKept() throws SQLException {
        Held held = newKeyOfANewTenant();
        Instant before = Instant.now();

        CreatedKey created = management.create(held.owner(), "ci", null);

        assertThat(created.name()).isEqualTo("ci");
        assertThat(keyColumn("name", created.keyId())).isEqualTo("ci");
        assertThat(created.createdAt()).isBetween(before.minusSeconds(5), Instant.now().plusSeconds(5));
    }

    @Test
    void aKeyWithoutANameHasNone() throws SQLException {
        CreatedKey created = management.create(newKeyOfANewTenant().owner(), null, null);

        assertThat(created.name()).isNull();
        assertThat(keyColumn("name", created.keyId())).isNull();
    }

    /** The API checks the length first; the database keeps the contract's limit even if a caller does not. */
    @Test
    void theDatabaseRefusesANameOverOneHundredCharacters() {
        Owner owner = newKeyOfANewTenant().owner();

        assertThat(management.create(owner, "n".repeat(100), null).name()).hasSize(100);
        assertThatThrownBy(() -> management.create(owner, "n".repeat(101), null)).isInstanceOf(DatabaseException.class);
    }

    /** Point 37: the database cannot store a NUL, so create refuses a name with one itself, with the reason. */
    @Test
    void aNameWithANulIsRefusedBeforeTheDatabase() throws SQLException {
        Owner owner = newKeyOfANewTenant().owner();
        String keys = "SELECT count(*) FROM engine.tenancy_api_keys";
        String before = TestDatabase.firstColumn(DATABASE, keys).get(0);

        assertThatThrownBy(() -> management.create(owner, "ci\0", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A key's name cannot hold a NUL character");
        assertThat(TestDatabase.firstColumn(DATABASE, keys)).containsExactly(before);
    }

    /** Row-level security hides another tenant's application, so a forged caller gets no key there. */
    @Test
    void aCallerNamingAnotherTenantsApplicationGetsNoKey() throws SQLException {
        Held mine = newKeyOfANewTenant();
        Held theirs = newKeyOfANewTenant();
        Owner forged = new Owner(mine.owner().keyId(), mine.owner().tenantId(), theirs.owner().applicationId());

        assertThatThrownBy(() -> management.create(forged, null, null)).isInstanceOf(IllegalStateException.class);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.tenancy_api_keys")).containsExactly("2");
    }

    private static void expire(String keyId) throws SQLException {
        TestDatabase.asAdmin(DATABASE,
                "UPDATE engine.tenancy_api_keys SET expires_at = now() - interval '1 second' WHERE key_id = '" + keyId + "'");
    }

    @Test
    void aKeyKeepsTheExpiryItWasCreatedWith() throws SQLException {
        Instant expiry = Instant.parse("2030-01-01T00:00:00Z");

        CreatedKey created = management.create(newKeyOfANewTenant().owner(), null, expiry);

        assertThat(created.expiresAt()).isEqualTo(expiry);
        assertThat(keyColumn("expires_at = '2030-01-01T00:00:00Z'", created.keyId())).isEqualTo("t");
        assertThat(lookup.find(created.key())).isPresent();
    }

    /** An expired key no longer works, so there is nothing left to revoke: it reads as missing. */
    @Test
    void anExpiredKeyCannotBeRevoked() throws SQLException {
        Held held = newKeyOfANewTenant();
        CreatedKey created = management.create(held.owner(), null, Instant.parse("2030-01-01T00:00:00Z"));
        expire(created.keyId());

        assertThat(management.revoke(held.owner(), created.keyId())).isFalse();
    }

    @Test
    void aRevokedKeyStopsWorkingAtOnce() {
        Held held = newKeyOfANewTenant();
        assertThat(works(held)).isTrue();

        assertThat(management.revoke(held.owner(), held.owner().keyId())).isTrue();

        assertThat(works(held)).isFalse();
    }

    @Test
    void aKeyRevokesAnotherKeyOfItsApplicationAndThatOneAlone() {
        Held first = newKeyOfANewTenant();
        Held second = newKey(first.owner().tenantId(), first.owner().applicationId());

        assertThat(management.revoke(first.owner(), second.owner().keyId())).isTrue();

        assertThat(works(second)).isFalse();
        assertThat(works(first)).isTrue();
    }

    /** Point 89: after a key leaked, this shows the keys made with it, and those made with them. */
    @Test
    void theKeysThatWorkAreListedNewestFirstEachWithTheKeyThatCreatedIt() {
        Held first = newKeyOfANewTenant();
        CreatedKey leaked = management.create(first.owner(), "leaked", null);
        Owner thief = new Owner(leaked.keyId(), first.owner().tenantId(), first.owner().applicationId());
        CreatedKey hidden = management.create(thief, null, Instant.parse("2030-01-01T00:00:00Z"));

        List<WorkingKey> keys = management.list(first.owner(), 10, null);

        assertThat(keys).extracting(WorkingKey::keyId, WorkingKey::name, WorkingKey::createdBy, WorkingKey::expiresAt)
                .containsExactlyInAnyOrder(tuple(first.owner().keyId(), null, null, null),
                        tuple(leaked.keyId(), "leaked", first.owner().keyId(), null),
                        tuple(hidden.keyId(), null, leaked.keyId(), hidden.expiresAt()));
        // A key's ID starts with the time it was made at.
        assertThat(keys).extracting(WorkingKey::keyId).isSortedAccordingTo(Comparator.reverseOrder());
        assertThat(keys).extracting(WorkingKey::createdAt).contains(leaked.createdAt(), hidden.createdAt());
    }

    /**
     * Point 89: a request is let in before its body has come, and the key it brings may be revoked meanwhile, or expire. A key
     * that no longer works creates none, or whoever had a leaked one would keep a way in.
     */
    @Test
    void aKeyThatNoLongerWorksCreatesNone() throws SQLException {
        Held revoked = newKeyOfANewTenant();
        management.revoke(revoked.owner(), revoked.owner().keyId());
        Held expired = newKeyOfANewTenant();
        expire(expired.owner().keyId());
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        Logger log = (Logger) LoggerFactory.getLogger(DatabaseApiKeyManagement.class);
        log.addAppender(lines);
        try {
            for (Owner caller : List.of(revoked.owner(), expired.owner())) {
                assertThatThrownBy(() -> management.create(caller, null, null)).isInstanceOf(KeyStoppedException.class);
            }
        } finally {
            log.detachAppender(lines);
        }

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.tenancy_api_keys")).containsExactly("2");
        assertThat(lines.list).isEmpty();
    }

    /** With On-Behalf-Of the caller's key is of the tenant above, whose rows the lower tenant's transaction does not see. */
    @Test
    void aPlatformsKeyCreatesOneForALowerTenantOnlyWhileItWorks() {
        Held platform = newKeyOfANewTenant();
        String lower = provisioning.createTenant("jp1", platform.owner().tenantId());
        Owner acting = new Owner(platform.owner().keyId(), lower, newApplication(lower));
        CreatedKey created = management.create(acting, null, null);
        management.revoke(platform.owner(), platform.owner().keyId());

        assertThatThrownBy(() -> management.create(acting, null, null)).isInstanceOf(KeyStoppedException.class);

        assertThat(management.list(acting, 10, null)).extracting(WorkingKey::keyId).containsExactly(created.keyId());
    }

    /** Point 89: whoever makes keys faster than they can be revoked is stopped by admin, which revokes them all at once. */
    @Test
    void allKeysOfAnApplicationAreRevokedAtOnce() throws SQLException {
        Held first = newKeyOfANewTenant();
        CreatedKey second = management.create(first.owner(), null, Instant.parse("2030-01-01T00:00:00Z"));
        management.revoke(first.owner(), management.create(first.owner(), "revoked before", null).keyId());
        expire(management.create(first.owner(), "expired", Instant.parse("2030-01-01T00:00:00Z")).keyId());
        Held sibling = newKey(first.owner().tenantId(), newApplication(first.owner().tenantId()));
        Held stranger = newKeyOfANewTenant();

        assertThat(revokeKeys(first.owner().tenantId(), first.owner().applicationId()))
                .containsExactlyInAnyOrder(first.owner().keyId(), second.keyId());

        assertThat(works(first)).isFalse();
        assertThat(lookup.find(second.key())).isEmpty();
        assertThat(works(sibling)).isTrue();
        assertThat(works(stranger)).isTrue();
        assertThat(revokeKeys(first.owner().tenantId(), first.owner().applicationId())).isEmpty();
        assertThat(works(newKey(first.owner().tenantId(), first.owner().applicationId()))).isTrue();
        assertThatThrownBy(() -> revokeKeys(first.owner().tenantId(), stranger.owner().applicationId()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("does not exist in tenant");
        assertThat(works(stranger)).isTrue();
    }

    /** As many keys, made in one go, for an application as whoever has a leaked key makes in a while. */
    private static void makeKeys(Owner owner, int count) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "INSERT INTO engine.tenancy_api_keys (key_id, tenant_id, application_id, key_hash)"
                + " SELECT 'key_' || i, '" + owner.tenantId() + "', '" + owner.applicationId()
                + "', encode(sha256(i::text::bytea), 'hex') FROM generate_series(1, " + count + ") i");
    }

    /**
     * Someone may have made more keys than one transaction has the time for, so they go in steps of ten thousand. A step takes no
     * longer when the database does not know of them yet, and plans for tenants that have a key each.
     */
    @Test
    void manyKeysAreRevokedInSteps() throws SQLException {
        for (int tenant = 0; tenant < 20; tenant++) {
            newKeyOfANewTenant();
        }
        Owner thief = newKeyOfANewTenant().owner();
        TestDatabase.asAdmin(DATABASE, "ANALYZE engine.tenancy_api_keys");
        makeKeys(thief, 20_000);
        expire("key_5");

        List<String> revoked = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> revokeKeys(thief.tenantId(), thief.applicationId()));

        assertThat(revoked).hasSize(20_000).doesNotHaveDuplicates();
        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) || ' ' || (revoked_at IS NULL) FROM engine.tenancy_api_keys"
                + " WHERE application_id = '" + thief.applicationId() + "' GROUP BY revoked_at")).as("two steps, and the expired key")
                .containsExactlyInAnyOrder("10000 false", "10000 false", "1 true");
    }

    /** Whoever runs it knows what it has done when a later step fails, here as it commits, and can run it again. */
    @Test
    void whatIsRevokedIsToldAlthoughALaterStepFails() throws SQLException {
        Owner thief = newKeyOfANewTenant().owner();
        makeKeys(thief, 10_500);
        List<String> told = new ArrayList<>();
        TestDatabase.asAdmin(DATABASE, """
                CREATE FUNCTION engine.fail_late() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'made up'; END $$;
                CREATE CONSTRAINT TRIGGER fail_late AFTER UPDATE ON engine.tenancy_api_keys DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW WHEN (NEW.key_id = 'key_9999') EXECUTE FUNCTION engine.fail_late()
                """);
        try {
            assertThatThrownBy(() -> provisioning.revokeKeys(thief.tenantId(), thief.applicationId(), told::add))
                    .isInstanceOf(DatabaseException.class).hasStackTraceContaining("made up");
        } finally {
            TestDatabase.asAdmin(DATABASE, "DROP FUNCTION engine.fail_late() CASCADE");
        }

        assertThat(told).hasSize(10_000).containsExactlyInAnyOrderElementsOf(TestDatabase.firstColumn(DATABASE,
                "SELECT key_id FROM engine.tenancy_api_keys WHERE revoked_at IS NOT NULL"));
        assertThat(revokeKeys(thief.tenantId(), thief.applicationId())).hasSize(501).doesNotContainAnyElementsOf(told);
    }

    private static <T> T beside(String statement, Callable<T> work) throws Exception {
        return beside(statement, work, () -> { });
    }

    /**
     * Runs the work beside a transaction of the administrator that has run this statement, does something else once the work
     * waits for it, and then lets it commit.
     */
    private static <T> T beside(String statement, Callable<T> work, Runnable meanwhile) throws Exception {
        try (ExecutorService thread = Executors.newSingleThreadExecutor();
                Connection connection = TestDatabase.admin(DATABASE); Statement open = connection.createStatement()) {
            connection.setAutoCommit(false);
            open.execute(statement);
            Future<T> waiting = thread.submit(work);
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("1")));
            meanwhile.run();
            connection.commit();
            return waiting.get(10, TimeUnit.SECONDS);
        }
    }

    /** A key that is just being made when all are revoked is waited for, and revoked with them. */
    @Test
    void aKeyOnItsWayIsRevokedWithTheOthers() throws Exception {
        Owner thief = newKeyOfANewTenant().owner();

        List<String> revoked = beside("INSERT INTO engine.tenancy_api_keys (key_id, tenant_id, application_id, key_hash, created_by)"
                        + " VALUES ('key_onitsway', '" + thief.tenantId() + "', '" + thief.applicationId() + "', '" + "a".repeat(64)
                        + "', '" + thief.keyId() + "')",
                () -> revokeKeys(thief.tenantId(), thief.applicationId()));

        assertThat(revoked).containsExactlyInAnyOrder(thief.keyId(), "key_onitsway");
    }

    /** Requests go on meanwhile: whoever finds a key waits for none of it. */
    @Test
    void keysAreFoundWhileOthersAreRevoked() throws Exception {
        Owner thief = newKeyOfANewTenant().owner();
        Held other = newKeyOfANewTenant();

        assertThat(beside("SELECT FROM engine.tenancy_api_keys WHERE key_id = '" + thief.keyId() + "' FOR UPDATE",
                () -> revokeKeys(thief.tenantId(), thief.applicationId()),
                () -> assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThat(works(other)).isTrue())))
                .containsExactly(thief.keyId());
    }

    /** And one that is asked for just then waits, and is not made, as the key that asks for it works no more. */
    @Test
    void aKeyAskedForWhileAllAreRevokedIsNotMade() throws Exception {
        Owner thief = newKeyOfANewTenant().owner();

        assertThatThrownBy(() -> beside("LOCK TABLE engine.tenancy_api_keys IN SHARE ROW EXCLUSIVE MODE;"
                        + " UPDATE engine.tenancy_api_keys SET revoked_at = now()", () -> management.create(thief, null, null)))
                .hasRootCauseInstanceOf(KeyStoppedException.class);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.tenancy_api_keys")).containsExactly("1");
    }

    /** Point 89: the log says which key made and which revoked a key, by their IDs, and nothing of a key that is not there. */
    @Test
    void theLogSaysWhichKeyMadeAndWhichRevokedAKey() {
        Owner caller = newKeyOfANewTenant().owner();
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        Logger log = (Logger) LoggerFactory.getLogger(DatabaseApiKeyManagement.class);
        log.addAppender(lines);
        CreatedKey created;
        try {
            created = management.create(caller, "a name", null);
            management.revoke(caller, created.keyId());
            management.revoke(caller, created.keyId());
        } finally {
            log.detachAppender(lines);
        }

        String where = " of the application " + caller.applicationId() + " of tenant " + caller.tenantId();
        assertThat(lines.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "The key " + caller.keyId() + " created the key " + created.keyId() + where,
                "The key " + caller.keyId() + " revoked the key " + created.keyId() + where);
    }

    @Test
    void aListHoldsNoKeyThatIsRevokedOrExpiredAndNoneOfAnotherApplication() throws SQLException {
        Held held = newKeyOfANewTenant();
        management.revoke(held.owner(), management.create(held.owner(), "revoked", null).keyId());
        expire(management.create(held.owner(), "expired", Instant.parse("2030-01-01T00:00:00Z")).keyId());
        newKey(held.owner().tenantId(), newApplication(held.owner().tenantId()));
        newKeyOfANewTenant();

        assertThat(management.list(held.owner(), 10, null)).extracting(WorkingKey::keyId).containsExactly(held.owner().keyId());
    }

    /** The cursor is a key ID, so a key revoked between two pages moves no other. */
    @Test
    void aPageGoesOnAfterTheLastKeyOfTheOneBefore() {
        Held held = newKeyOfANewTenant();
        for (int i = 0; i < 4; i++) {
            management.create(held.owner(), null, null);
        }
        List<String> all = management.list(held.owner(), 10, null).stream().map(WorkingKey::keyId).toList();

        List<String> singly = new ArrayList<>();
        while (singly.size() < all.size()) {
            singly.add(management.list(held.owner(), 1, singly.isEmpty() ? null : singly.getLast()).getFirst().keyId());
        }
        assertThat(singly).isEqualTo(all);

        List<String> page = management.list(held.owner(), 2, null).stream().map(WorkingKey::keyId).toList();
        management.revoke(held.owner(), page.getLast());

        assertThat(page).hasSize(2).isEqualTo(all.subList(0, 2));
        assertThat(management.list(held.owner(), 2, page.getLast())).extracting(WorkingKey::keyId).isEqualTo(all.subList(2, 4));
    }

    /** A leaked key must always be stoppable, so the last one goes too, and admin issues the next. */
    @Test
    void theLastKeyOfAnApplicationCanBeRevoked() {
        Held only = newKeyOfANewTenant();

        assertThat(management.revoke(only.owner(), only.owner().keyId())).isTrue();

        assertThat(works(only)).isFalse();
    }

    @Test
    void aKeyIsRevokedOnce() {
        Held held = newKeyOfANewTenant();
        Held other = newKey(held.owner().tenantId(), held.owner().applicationId());
        management.revoke(other.owner(), held.owner().keyId());

        assertThat(management.revoke(other.owner(), held.owner().keyId())).isFalse();
    }

    @Test
    void aKeyOfAnotherApplicationOfTheTenantReadsAsMissing() {
        Held mine = newKeyOfANewTenant();
        Held theirs = newKey(mine.owner().tenantId(), newApplication(mine.owner().tenantId()));

        assertThat(management.revoke(mine.owner(), theirs.owner().keyId())).isFalse();

        assertThat(works(theirs)).isTrue();
    }

    @Test
    void aKeyOfAnotherTenantReadsAsMissing() {
        Held mine = newKeyOfANewTenant();
        Held theirs = newKeyOfANewTenant();

        assertThat(management.revoke(mine.owner(), theirs.owner().keyId())).isFalse();

        assertThat(works(theirs)).isTrue();
    }

    /** The caller names its own tenant and application, so a forged pair cannot reach across tenants either. */
    @Test
    void aCallerNamingAnotherTenantsApplicationReachesNothing() {
        Held mine = newKeyOfANewTenant();
        Held theirs = newKeyOfANewTenant();
        Owner forged = new Owner(mine.owner().keyId(), mine.owner().tenantId(), theirs.owner().applicationId());

        assertThat(management.revoke(forged, theirs.owner().keyId())).isFalse();

        assertThat(works(theirs)).isTrue();
    }

    @Test
    void anUnknownKeyReadsAsMissing() {
        Held mine = newKeyOfANewTenant();

        assertThat(management.revoke(mine.owner(), "key_unknown")).isFalse();
    }

    /** The row stays, so the key can still be traced, with the moment it stopped working. */
    @Test
    void aRevokedKeyKeepsItsRowWithTheTimeOfRevocation() throws SQLException {
        Held held = newKeyOfANewTenant();
        assertThat(revokedAt(held)).isNull();
        Instant before = Instant.now();

        management.revoke(held.owner(), held.owner().keyId());

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*) FROM engine.tenancy_api_keys")).containsExactly("1");
        assertThat(Instant.parse(TestDatabase.firstColumn(DATABASE,
                        "SELECT to_char(revoked_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM engine.tenancy_api_keys")
                .get(0))).isBetween(before.minusSeconds(5), Instant.now().plusSeconds(5));
    }
}
