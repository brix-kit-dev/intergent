package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.EndUsers;
import aie.core.tenancy.api.Provisioning;
import aie.core.tenancy.api.SessionTokens;
import aie.core.tenancy.internal.DatabaseEndUsers;
import aie.core.tenancy.internal.DatabaseEveryTenant;
import aie.core.tenancy.internal.DatabaseProvisioning;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** End users on the real scripts, as engine_app, with a new connection per transaction so that races are real. */
@Testcontainers
class EndUsersTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;
    private static EndUsers endUsers;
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
        endUsers = new DatabaseEndUsers(database);
        provisioning = new DatabaseProvisioning(database);
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.tenancy_tenants CASCADE");
    }

    /** A caller of a new tenant's application; the key ID plays no part here. */
    private static Owner newApplication() {
        String tenant = provisioning.createTenant("jp1", null);
        return new Owner("key_unused", tenant, provisioning.createApplication(tenant, "test", "internal"));
    }

    private static Owner anotherApplicationOf(Owner caller) {
        return new Owner("key_unused", caller.tenantId(), provisioning.createApplication(caller.tenantId(), "test", "internal"));
    }

    private static List<String> rows() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT end_user_id || ' ' || external_id FROM engine.tenancy_end_users ORDER BY 1");
    }

    @Test
    void theSameExternalIdIsAlwaysTheSameEndUser() throws SQLException {
        Owner caller = newApplication();

        String first = endUsers.resolve(caller, "user-42");
        String again = endUsers.resolve(caller, "user-42");

        assertThat(again).isEqualTo(first);
        assertThat(rows()).containsExactly(first + " user-42");
    }

    @Test
    void differentExternalIdsAreDifferentEndUsers() {
        Owner caller = newApplication();

        assertThat(endUsers.resolve(caller, "user-1")).isNotEqualTo(endUsers.resolve(caller, "user-2"));
    }

    /** Blueprint 7.1: an end user belongs to one application, so the same host ID in another one is someone else. */
    @Test
    void eachApplicationHasItsOwnEndUsers() {
        Owner caller = newApplication();

        assertThat(endUsers.resolve(caller, "user-42")).isNotEqualTo(endUsers.resolve(anotherApplicationOf(caller), "user-42"));
    }

    @Test
    void eachTenantHasItsOwnEndUsers() {
        assertThat(endUsers.resolve(newApplication(), "user-42")).isNotEqualTo(endUsers.resolve(newApplication(), "user-42"));
    }

    /** Random and typed, so it says nothing about the person behind it. */
    @Test
    void anEndUserIdIsRandomAndTyped() {
        String endUser = endUsers.resolve(newApplication(), "+81-90-1234-5678");

        assertThat(endUser).matches("eu_[0-9A-HJKMNP-TV-Z]{26}").doesNotContain("1234");
    }

    /** Eight requests bring a new ID at the same moment; the unique key leaves one end user for all of them. */
    @Test
    void requestsAtTheSameMomentGetOneEndUser() throws Exception {
        Owner caller = newApplication();

        assertThat(new HashSet<>(atOnce(() -> endUsers.resolve(caller, "user-at-once")))).hasSize(1);
        assertThat(rows()).hasSize(1);
    }

    /** What eight requests at the same moment get. */
    private static List<String> atOnce(Callable<String> request) throws Exception {
        CyclicBarrier together = new CyclicBarrier(8);
        List<String> seen = new ArrayList<>();
        try (ExecutorService requests = Executors.newFixedThreadPool(8)) {
            List<Future<String>> running = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                running.add(requests.submit(() -> {
                    together.await();
                    return request.call();
                }));
            }
            for (Future<String> each : running) {
                seen.add(each.get());
            }
        }
        return seen;
    }

    /** The contract allows 1 to 255 characters; the database keeps that limit even if a caller does not. */
    @Test
    void theDatabaseRefusesAnEmptyOrAnOverlongExternalId() {
        Owner caller = newApplication();

        assertThat(endUsers.resolve(caller, "u".repeat(255))).startsWith("eu_");
        assertThatThrownBy(() -> endUsers.resolve(caller, "")).isInstanceOf(DatabaseException.class);
        assertThatThrownBy(() -> endUsers.resolve(caller, "u".repeat(256))).isInstanceOf(DatabaseException.class);
    }

    /** The foreign key carries the tenant, so a caller naming another tenant's application gets nothing there. */
    @Test
    void anApplicationOfAnotherTenantGetsNoEndUser() throws SQLException {
        Owner mine = newApplication();
        Owner theirs = newApplication();

        assertThatThrownBy(() -> endUsers.resolve(new Owner("key_unused", mine.tenantId(), theirs.applicationId()), "user-42"))
                .isInstanceOf(DatabaseException.class);
        assertThat(rows()).isEmpty();
    }
    /** Every end user as its ID, tenant, application and whether it lacks a host ID, oldest first. */
    private static List<String> allRows() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, """
                SELECT end_user_id || ' ' || tenant_id || ' ' || application_id || ' ' || (external_id IS NULL)::text
                FROM engine.tenancy_end_users ORDER BY created_at, end_user_id""");
    }

    /** One visitor's sessions cannot be linked, because each anonymous session is a new end user without a host ID. */
    @Test
    void eachAnonymousSessionIsANewEndUserWithoutAHostId() throws SQLException {
        Owner caller = newApplication();

        String first = endUsers.anonymous(caller);
        String second = endUsers.anonymous(caller);

        assertThat(first).matches("eu_[0-9A-HJKMNP-TV-Z]{26}");
        assertThat(second).isNotEqualTo(first);
        assertThat(allRows()).containsExactlyInAnyOrder(
                first + " " + caller.tenantId() + " " + caller.applicationId() + " true",
                second + " " + caller.tenantId() + " " + caller.applicationId() + " true");
    }

    /** The lookup by the host's ID compares it with the column, so it never lands on an anonymous end user. */
    @Test
    void theHostsIdNeverFindsAnAnonymousEndUser() throws SQLException {
        Owner caller = newApplication();
        String anonymous = endUsers.anonymous(caller);

        String known = endUsers.resolve(caller, "user-42");

        assertThat(known).isNotEqualTo(anonymous);
        assertThat(endUsers.resolve(caller, "user-42")).isEqualTo(known);
        assertThat(allRows()).hasSize(2);
    }

    /** Point 125, ADR-0005: whom the host has not checked is never the checked one of the same ID, whoever comes first. */
    @Test
    void whomTheHostHasNotCheckedIsAnotherEndUser() throws SQLException {
        Owner caller = newApplication();

        String checked = endUsers.resolve(caller, "user-42");
        String claimed = endUsers.resolveUnverified(caller, "user-42");
        String claimedFirst = endUsers.resolveUnverified(caller, "user-43");
        String checkedLater = endUsers.resolve(caller, "user-43");

        assertThat(Set.of(checked, claimed, claimedFirst, checkedLater)).hasSize(4);
        assertThat(endUsers.resolve(caller, "user-42")).isEqualTo(checked);
        assertThat(endUsers.resolveUnverified(caller, "user-42")).isEqualTo(claimed);
        assertThat(endUsers.resolveUnverified(caller, "user-43")).isEqualTo(claimedFirst);
        assertThat(endUsers.resolveUnverified(anotherApplicationOf(caller), "user-42")).isNotEqualTo(claimed);
        assertThat(allRows()).hasSize(5);
    }

    /** The other column has a unique key and limits of its own, so they are tried on it too. */
    @Test
    void anUncheckedUsersIdKeepsTheSameRules() throws Exception {
        Owner caller = newApplication();

        assertThat(new HashSet<>(atOnce(() -> endUsers.resolveUnverified(caller, "user-at-once")))).hasSize(1);
        assertThat(allRows()).hasSize(1);
        assertThat(endUsers.resolveUnverified(caller, "u".repeat(255))).startsWith("eu_");
        assertThatThrownBy(() -> endUsers.resolveUnverified(caller, "")).isInstanceOf(DatabaseException.class);
        assertThatThrownBy(() -> endUsers.resolveUnverified(caller, "u".repeat(256))).isInstanceOf(DatabaseException.class);
        assertThatThrownBy(() -> endUsers.resolveUnverified(caller, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> endUsers.resolveUnverified(caller, "host\0user")).isInstanceOf(IllegalArgumentException.class);
        assertThat(allRows()).hasSize(2);
    }

    /** Point 159, ADR-0007 rule 4: only of one whom the host has checked is it known who they are. */
    @Test
    void theHostsIdIsToldOfWhomItHasChecked() {
        Owner caller = newApplication();
        String checked = endUsers.resolve(caller, "User 42");

        assertThat(endUsers.externalId(caller, checked)).contains("User 42");
        assertThat(endUsers.externalId(caller, endUsers.resolveUnverified(caller, "User 42"))).isEmpty();
        assertThat(endUsers.externalId(caller, endUsers.anonymous(caller))).isEmpty();
        assertThat(endUsers.externalId(caller, "eu_gone")).isEmpty();
        assertThat(endUsers.externalId(anotherApplicationOf(caller), checked)).isEmpty();
        assertThat(endUsers.externalId(newApplication(), checked)).isEmpty();
    }

    /** The database takes no row that is both, so nothing can turn an unchecked user into the checked one. */
    @Test
    void aRowIsNeverBothTheCheckedUserAndTheUncheckedOne() {
        String claimed = endUsers.resolveUnverified(newApplication(), "user-42");

        assertThatThrownBy(() -> TestDatabase.asAdmin(DATABASE,
                "UPDATE engine.tenancy_end_users SET external_id = 'user-42' WHERE end_user_id = '" + claimed + "'"))
                .hasMessageContaining("violates check constraint");
    }

    /** Without an ID, resolve would make an anonymous end user and then fail to find it, so it refuses first. */
    @Test
    void resolvingNeedsTheHostsId() throws SQLException {
        Owner caller = newApplication();

        assertThatThrownBy(() -> endUsers.resolve(caller, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("An end user found by the host's ID needs the ID");
        assertThat(allRows()).isEmpty();
    }

    /** Point 37: the database cannot store a NUL, so resolve refuses an ID with one itself, with the reason. */
    @Test
    void aHostsIdWithANulIsRefusedBeforeTheDatabase() throws SQLException {
        Owner caller = newApplication();

        assertThatThrownBy(() -> endUsers.resolve(caller, "host\0user"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A host's ID cannot hold a NUL character");
        assertThat(allRows()).isEmpty();
    }

    @Test
    void anAnonymousEndUserBelongsToTheCallersTenantOnly() throws SQLException {
        Owner mine = newApplication();
        Owner theirs = newApplication();

        assertThatThrownBy(() -> endUsers.anonymous(new Owner("key_unused", mine.tenantId(), theirs.applicationId())))
                .isInstanceOf(DatabaseException.class);
        assertThat(allRows()).isEmpty();
    }

    private static void madeAgo(String endUserId, String ago) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.tenancy_end_users SET created_at = now() - interval '" + ago
                + "' WHERE end_user_id = '" + endUserId + "'");
    }

    private static int removeAnonymous() {
        return new DatabaseEveryTenant(database).sum("anonymous end users", new DatabaseEndUsers(database)::removeAnonymous);
    }

    /** Point 27: a visitor whom no token can name any more goes, in every tenant. Whoever the host knows stays. */
    @Test
    void visitorsWhoCannotComeBackGo() throws SQLException {
        Owner caller = newApplication();
        String gone = endUsers.anonymous(caller);
        String recent = endUsers.anonymous(caller);
        String known = endUsers.resolve(caller, "user-1");
        String unchecked = endUsers.resolveUnverified(caller, "user-1");
        Owner other = newApplication();
        String othersGone = endUsers.anonymous(other);
        madeAgo(gone, "31 days");
        madeAgo(othersGone, "400 days");
        madeAgo(recent, "30 days 23 hours 59 minutes");
        madeAgo(known, "10 years");
        madeAgo(unchecked, "10 years");

        assertThat(removeAnonymous()).isEqualTo(2);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT end_user_id FROM engine.tenancy_end_users"))
                .containsExactlyInAnyOrder(recent, known, unchecked);
        assertThat(removeAnonymous()).isZero();
    }

    /** Point 27: however many are due, the run goes on until none is left, a thousand at a time. */
    @Test
    void manyVisitorsGoInOneRun() throws SQLException {
        Owner caller = newApplication();
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_end_users (end_user_id, tenant_id, application_id, created_at)
                SELECT 'eu_' || n, '%s', '%s', now() - interval '32 days' FROM generate_series(1, 2001) n
                """.formatted(caller.tenantId(), caller.applicationId()));

        AtomicInteger transactions = new AtomicInteger();
        DatabasePort counting = (DatabasePort) Proxy.newProxyInstance(EndUsersTest.class.getClassLoader(), new Class<?>[] {DatabasePort.class},
                (proxy, method, arguments) -> {
                    transactions.incrementAndGet();
                    return method.invoke(database, arguments);
                });

        assertThat(new DatabaseEndUsers(counting).removeAnonymous(caller.tenantId())).isEqualTo(2001);

        assertThat(transactions).hasValue(3);
    }

    /** Point 27: a visitor's last token is made within 30 days of the first and lives an hour (point 126). */
    @Test
    void aVisitorIsKeptLongerThanAnyTokenNamesThem() {
        assertThat(DatabaseEndUsers.ANONYMOUS_KEPT).isEqualTo(Duration.ofDays(31))
                .isGreaterThan(SessionTokens.RENEWAL_LIMIT.plus(SessionTokens.LIFETIME));
    }

    /** Point 27: the look goes by an index of the anonymous ones, oldest first, and not through all of a tenant's users. */
    @Test
    void theLookForOldVisitorsGoesByTheirAge() throws SQLException {
        Owner caller = newApplication();
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_end_users (end_user_id, tenant_id, application_id, external_id, created_at)
                SELECT 'eu_' || n, '%s', '%s', 'user-' || n, now() - interval '1 year' FROM generate_series(1, 5000) n;
                ANALYZE engine.tenancy_end_users;
                """.formatted(caller.tenantId(), caller.applicationId()));

        RecordingDatabase recording = new RecordingDatabase(database);

        assertThat(new DatabaseEndUsers(recording).removeAnonymous(caller.tenantId())).isZero();

        String plan = recording.plan(caller.tenantId(), "DELETE FROM tenancy_end_users").toString();
        assertThat(plan).contains("tenancy_end_users_anonymous_by_age").doesNotContain("\"Sort\"")
                .containsPattern("\"Index Cond\":\"[^\"]*tenant_id[^\"]*created_at");
    }
}
