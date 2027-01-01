package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.IdempotencyKeys;
import aie.core.tenancy.api.IdempotencyKeys.Claim;
import aie.core.tenancy.api.IdempotencyKeys.Key;
import aie.core.tenancy.internal.DatabaseEveryTenant;
import aie.core.tenancy.internal.DatabaseIdempotencyKeys;
import aie.ports.DatabaseBusyException;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The real scripts as engine_app, with a new connection per transaction, so requests at the same moment really race. */
@Testcontainers
class IdempotencyKeysTest {

    private static final String TENANT_A = "ten_a";
    private static final String TENANT_B = "ten_b";
    private static final Key KEY = new Key(TENANT_A, "app_a", "key_1");
    private static final String REQUEST = "POST /v1/sessions hash-1";
    private static final String OTHER_REQUEST = "POST /v1/sessions hash-2";
    private static final Claim ACQUIRED = new Claim.Acquired();
    private static final Claim IN_USE = new Claim.InUse();
    private static final Claim REUSED = new Claim.Reused();

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;
    private static DatabaseIdempotencyKeys keys;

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
        keys = new DatabaseIdempotencyKeys(database);
    }

    @BeforeEach
    void startWithTwoApplicationsOfOneTenantAndOneOfAnother() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                TRUNCATE engine.tenancy_tenants CASCADE;
                INSERT INTO engine.tenancy_tenants (tenant_id, cell_id) VALUES ('ten_a', 'jp1'), ('ten_b', 'jp1');
                INSERT INTO engine.tenancy_applications (application_id, tenant_id, environment, api_version, default_data_class)
                VALUES ('app_a', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_a2', 'ten_a', 'test', '2026-11-05', 'internal'),
                       ('app_b', 'ten_b', 'test', '2026-11-05', 'internal');
                """);
    }

    /**
     * Point 20: the keys whose day is over go, in every tenant, however many a tenant has, and no other, finished or not.
     */
    @Test
    void expiredKeysAreRemovedInEveryTenant() throws SQLException {
        int many = 1_001; // One more than a transaction removes.
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint, expires_at)
                SELECT 'ten_a', 'app_a', 'old_' || n, 'f', now() - interval '1 second' FROM generate_series(1, %d) n;
                INSERT INTO engine.tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint, response_status,
                    response_body, expires_at)
                VALUES ('ten_a', 'app_a2', 'a_new', 'f', NULL, NULL, now() + interval '1 minute'),
                       ('ten_b', 'app_b', 'b_old', 'f', 201, '{}', now() - interval '1 day'),
                       ('ten_b', 'app_b', 'b_new', 'f', 201, '{}', now() + interval '1 minute');
                """.formatted(many));

        assertThat(keys.removeExpired()).isEqualTo(many + 1);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT idempotency_key FROM engine.tenancy_idempotency_keys ORDER BY 1"))
                .containsExactly("a_new", "b_new");
        assertThat(keys.removeExpired()).isZero();
    }

    /** Point 20: a tenant whose keys cannot be removed keeps no other tenant's, and the run still counts as failed. */
    @Test
    void aTenantWhoseKeysCannotBeRemovedStopsNoOther() throws SQLException {
        TestDatabase.asAdmin(DATABASE, """
                INSERT INTO engine.tenancy_idempotency_keys (tenant_id, application_id, idempotency_key, fingerprint, expires_at)
                VALUES ('ten_a', 'app_a', 'a_old', 'f', now() - interval '1 second'),
                       ('ten_b', 'app_b', 'b_old', 'f', now() - interval '1 second');
                CREATE FUNCTION engine.refuse() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE ''not this one''; END';
                CREATE TRIGGER refuse BEFORE DELETE ON engine.tenancy_idempotency_keys
                    FOR EACH ROW WHEN (OLD.tenant_id = 'ten_a') EXECUTE FUNCTION engine.refuse();
                """);
        try {
            assertThatThrownBy(keys::removeExpired).isInstanceOf(DatabaseException.class)
                    .hasMessageContaining("1 tenant").hasStackTraceContaining("not this one");
        } finally {
            TestDatabase.asAdmin(DATABASE, "DROP FUNCTION engine.refuse CASCADE");
        }

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT idempotency_key FROM engine.tenancy_idempotency_keys"))
                .containsExactly("a_old");
    }

    /**
     * Point 20: a retry that takes an expired key over just as the worker comes keeps it: the worker passes over a key that
     * is locked, without waiting, and finds its day started again the next time.
     */
    @Test
    void anExpiredKeyThatIsTakenOverMeanwhileStays() throws SQLException {
        keys.claim(KEY, REQUEST);
        change("expires_at = now() - interval '1 second'");
        try (Connection retry = TestDatabase.admin(DATABASE)) {
            retry.setAutoCommit(false);
            try (Statement takeOver = retry.createStatement()) {
                takeOver.executeUpdate("UPDATE engine.tenancy_idempotency_keys SET expires_at = now() + interval '24 hours'");
            }

            assertThat(keys.removeExpired()).isZero();

            retry.commit();
        }
        assertThat(keys.removeExpired()).isZero();
        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(IN_USE);
    }

    /** Red line T-5: the system function tells tenants only, and nobody but engine_app may call it. */
    @Test
    void theSearchForExpiredKeysTellsTenantsOnly() throws SQLException {
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT pg_get_function_result(p.oid) || ' ' || (SELECT string_agg(g.grantee::regrole::text, ',' ORDER BY g.grantee::regrole::text)
                    FROM aclexplode(p.proacl) g)
                FROM pg_proc p WHERE p.proname = 'tenancy_find_tenants_with_expired_keys'
                """)).containsExactly("TABLE(tenant_id text) engine_app,engine_system");
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT column_name FROM information_schema.column_privileges
                WHERE table_name = 'tenancy_idempotency_keys' AND grantee = 'engine_system' ORDER BY 1
                """)).containsExactly("expires_at", "tenant_id");
    }

    /** Red line T-5, as for the function above: work that is done tenant by tenant learns their IDs, and nothing else (point 154). */
    @Test
    void theListOfTenantsTellsTheirIdsOnly() throws SQLException {
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT pg_get_function_result(p.oid) || ' ' || (SELECT string_agg(g.grantee::regrole::text, ',' ORDER BY g.grantee::regrole::text)
                    FROM aclexplode(p.proacl) g)
                FROM pg_proc p WHERE p.proname = 'tenancy_list_tenants'
                """)).containsExactly("TABLE(tenant_id text) engine_app,engine_system");
        List<String> tenants = new ArrayList<>();
        assertThat(new DatabaseEveryTenant(database).sum("tenants", tenantId -> tenants.add(tenantId) ? 1 : 0)).isEqualTo(2);
        assertThat(tenants).containsExactly("ten_a", "ten_b");
    }

    private static void change(String assignment) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.tenancy_idempotency_keys SET " + assignment);
    }

    private static String column(String name) throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT " + name + " FROM engine.tenancy_idempotency_keys").get(0);
    }

    private static Instant timeIn(String column) throws SQLException {
        return Instant.ofEpochSecond(Long.parseLong(
                TestDatabase.firstColumn(DATABASE, "SELECT extract(epoch FROM " + column + ")::bigint FROM engine.tenancy_idempotency_keys").get(0)));
    }

    /** Code point 29: an HTTP status fits an integer. V3 chose bigint only because Row.number read nothing else then. */
    @Test
    void theStatusIsKeptAsAnInteger() throws SQLException {
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'engine' AND table_name = 'tenancy_idempotency_keys' AND column_name = 'response_status'
                """)).containsExactly("integer");
    }

    @Test
    void theFirstRequestGetsTheKey() {
        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(ACQUIRED);
    }

    @Test
    void aRetryWhileTheFirstRequestRunsIsTurnedAway() {
        keys.claim(KEY, REQUEST);

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(IN_USE);
    }

    /**
     * Point 106: the result a key keeps of a request that has run is written even as the instance stops: it goes on trying
     * while the key is locked; a key left without it would be refused for a while, and the request then run again.
     */
    @Test
    void aResultIsKeptThoughTheInstanceStopsWhileTheKeyIsLocked() throws Exception {
        DatabasePort stopping = PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD);
        IdempotencyKeys ofAStoppingInstance = new DatabaseIdempotencyKeys(stopping);
        keys.claim(KEY, REQUEST);
        stopping.stopWaiting();
        try (Connection holder = TestDatabase.admin(DATABASE)) {
            holder.setAutoCommit(false);
            try (Statement lock = holder.createStatement()) {
                lock.executeQuery("SELECT 1 FROM engine.tenancy_idempotency_keys FOR UPDATE").next();
            }
            ExecutorService finisher = Executors.newSingleThreadExecutor();
            Future<?> finishing = finisher.submit(() -> ofAStoppingInstance.finish(KEY, 201, "{\"id\":\"conv_1\"}"));
            Thread.sleep(1_000);
            holder.rollback();
            finishing.get(10, TimeUnit.SECONDS);
            finisher.shutdown();
        }

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{\"id\":\"conv_1\"}"));
    }

    /**
     * Point 106: so is the refusal of a request that named its answer, as when its input was blocked: a retry gets that
     * refusal, and asks no model.
     */
    @Test
    void aRefusalIsKeptThoughTheInstanceStopsWhileTheKeyIsLocked() throws Exception {
        DatabasePort stopping = PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD);
        IdempotencyKeys ofAStoppingInstance = new DatabaseIdempotencyKeys(stopping);
        keys.claim(KEY, REQUEST, "msg_1");
        stopping.stopWaiting();
        try (Connection holder = TestDatabase.admin(DATABASE)) {
            holder.setAutoCommit(false);
            try (Statement lock = holder.createStatement()) {
                lock.executeQuery("SELECT 1 FROM engine.tenancy_idempotency_keys FOR UPDATE").next();
            }
            ExecutorService refuser = Executors.newSingleThreadExecutor();
            Future<?> refusing = refuser.submit(() -> ofAStoppingInstance.refuse(KEY, "msg_1", 422, "{\"code\":\"input_blocked\"}"));
            Thread.sleep(1_000);
            holder.rollback();
            refusing.get(10, TimeUnit.SECONDS);
            refuser.shutdown();
        }

        assertThat(keys.claim(KEY, REQUEST, "msg_3")).isEqualTo(new Claim.Finished(422, "{\"code\":\"input_blocked\"}"));
    }

    /**
     * Point 106: releasing a key keeps no result, so once the instance stops it is tried once only, as other writes are: a
     * key it could not release stays claimed for its lock's minutes, as when the database stays busy.
     */
    @Test
    void aReleaseIsTriedOnceOnlyOnceTheInstanceStops() throws Exception {
        DatabasePort stopping = PgRuntime.connect(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD);
        IdempotencyKeys ofAStoppingInstance = new DatabaseIdempotencyKeys(stopping);
        keys.claim(KEY, REQUEST);
        stopping.stopWaiting();
        try (Connection holder = TestDatabase.admin(DATABASE)) {
            holder.setAutoCommit(false);
            try (Statement lock = holder.createStatement()) {
                lock.executeQuery("SELECT 1 FROM engine.tenancy_idempotency_keys FOR UPDATE").next();
            }
            ExecutorService releaser = Executors.newSingleThreadExecutor();
            Future<?> releasing = releaser.submit(() -> ofAStoppingInstance.release(KEY));
            assertThatThrownBy(() -> releasing.get(1, TimeUnit.SECONDS)).hasCauseInstanceOf(DatabaseBusyException.class);
            holder.rollback();
            releaser.shutdown();
        }
    }

    @Test
    void aRetryAfterTheFirstRequestGetsItsAnswer() {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{\"id\":\"conv_1\"}");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{\"id\":\"conv_1\"}"));
    }

    @Test
    void aFailureIsAnAnswerToo() {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 500, "{\"code\":\"internal_error\"}");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(500, "{\"code\":\"internal_error\"}"));
    }

    @Test
    void anAnswerWithNoBodyReplaysAsOne() {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 204, null);

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(204, null));
    }

    @Test
    void aDifferentRequestWhileTheFirstRunsIsRefused() {
        keys.claim(KEY, REQUEST);

        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(REUSED);
    }

    @Test
    void aDifferentRequestAfterTheFirstIsRefused() {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{}");

        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(REUSED);
    }

    @Test
    void aKeyBelongsToOneApplication() {
        keys.claim(KEY, REQUEST);

        assertThat(keys.claim(new Key(TENANT_A, "app_a2", KEY.value()), OTHER_REQUEST)).isEqualTo(ACQUIRED);
    }

    @Test
    void aKeyBelongsToOneTenant() {
        keys.claim(KEY, REQUEST);

        assertThat(keys.claim(new Key(TENANT_B, "app_b", KEY.value()), OTHER_REQUEST)).isEqualTo(ACQUIRED);
    }

    @Test
    void anAnswerGoesOnlyToItsOwnKey() {
        Key other = new Key(TENANT_A, "app_a2", KEY.value());
        keys.claim(KEY, REQUEST);
        keys.claim(other, REQUEST);

        keys.finish(KEY, 201, "{}");

        assertThat(keys.claim(other, REQUEST)).isEqualTo(IN_USE);
    }

    @Test
    void aKeyLastsADayAndALockFiveMinutes() throws SQLException {
        keys.claim(KEY, REQUEST);

        assertThat(timeIn("expires_at")).isCloseTo(Instant.now().plus(24, ChronoUnit.HOURS), within(1, ChronoUnit.MINUTES));
        assertThat(timeIn("locked_until")).isCloseTo(Instant.now().plus(5, ChronoUnit.MINUTES), within(1, ChronoUnit.MINUTES));
    }

    @Test
    void anExpiredKeyStartsOver() throws SQLException {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{\"id\":\"old\"}");
        change("expires_at = now() - interval '1 second'");

        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(ACQUIRED);

        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(IN_USE);
        assertThat(column("response_status")).isNull();
        assertThat(column("response_body")).isNull();
        assertThat(timeIn("expires_at")).isCloseTo(Instant.now().plus(24, ChronoUnit.HOURS), within(1, ChronoUnit.MINUTES));
    }

    @Test
    void aKeyWhoseRequestDiedCanBeTakenOverOnce() throws SQLException {
        keys.claim(KEY, REQUEST);
        change("locked_until = now() - interval '1 second'");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(ACQUIRED);

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(IN_USE);
        assertThat(timeIn("locked_until")).isCloseTo(Instant.now().plus(5, ChronoUnit.MINUTES), within(1, ChronoUnit.MINUTES));
    }

    @Test
    void aKeyWhoseRequestDiedStillRefusesADifferentRequest() throws SQLException {
        keys.claim(KEY, REQUEST);
        change("locked_until = now() - interval '1 second'");

        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(REUSED);
    }

    @Test
    void aFinishedKeyIsNeverTakenOver() throws SQLException {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{}");
        change("locked_until = now() - interval '1 second'");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{}"));
    }

    /** Let go of, the key is as if it had never been used, so even another request may take it. */
    @Test
    void aKeyLetGoOfCanBeTakenAgain() throws SQLException {
        keys.claim(KEY, REQUEST);

        keys.release(KEY);

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT count(*)::text FROM engine.tenancy_idempotency_keys")).containsExactly("0");
        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(ACQUIRED);
        assertThat(keys.claim(KEY, OTHER_REQUEST)).isEqualTo(IN_USE);
    }

    @Test
    void aStoredAnswerIsNotLetGo() {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{}");

        keys.release(KEY);

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{}"));
    }

    @Test
    void lettingGoReachesOnlyItsOwnKey() {
        Key otherApplication = new Key(TENANT_A, "app_a2", KEY.value());
        Key otherTenant = new Key(TENANT_B, "app_b", KEY.value());
        Key otherValue = new Key(TENANT_A, "app_a", "key_2");
        keys.claim(KEY, REQUEST);
        keys.claim(otherApplication, REQUEST);
        keys.claim(otherTenant, REQUEST);
        keys.claim(otherValue, REQUEST);

        keys.release(KEY);

        assertThat(keys.claim(otherApplication, REQUEST)).isEqualTo(IN_USE);
        assertThat(keys.claim(otherTenant, REQUEST)).isEqualTo(IN_USE);
        assertThat(keys.claim(otherValue, REQUEST)).isEqualTo(IN_USE);
        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(ACQUIRED);
    }

    @Test
    void lettingGoOfAKeyNoOneHoldsDoesNothing() {
        keys.release(KEY);

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(ACQUIRED);
    }

    @Test
    void theFirstAnswerStands() {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{\"id\":\"first\"}");
        keys.finish(KEY, 500, "{\"id\":\"late\"}");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{\"id\":\"first\"}"));
    }

    /**
     * Point 81: the key of a request that asks for an answer names the answer's message from the moment it is taken, before
     * anything is asked. Every retry gets that message, and never an ID of its own.
     */
    @Test
    void aKeyNamesItsAnswerFromTheStart() throws SQLException {
        assertThat(keys.claim(KEY, REQUEST, "msg_1")).isEqualTo(ACQUIRED);

        assertThat(column("streamed_message_id")).isEqualTo("msg_1");
        assertThat(column("response_status")).isEqualTo("200");
        assertThat(column("response_body")).isNull();
        assertThat(keys.claim(KEY, REQUEST, "msg_2")).isEqualTo(new Claim.Answer("msg_1"));
        assertThat(keys.claim(KEY, REQUEST, "msg_3")).isEqualTo(new Claim.Answer("msg_1"));
    }

    /** Such a key is never taken over, though its first request died long ago, and never let go of. */
    @Test
    void aNamedAnswerStaysWithItsKey() throws SQLException {
        keys.claim(KEY, REQUEST, "msg_1");
        change("locked_until = now() - interval '1 second'");

        keys.release(KEY);
        keys.finish(KEY, 500, "{\"id\":\"late\"}");

        assertThat(keys.claim(KEY, REQUEST, "msg_2")).isEqualTo(new Claim.Answer("msg_1"));
    }

    @Test
    void aDifferentRequestIsRefusedByAKeyThatNamesAnAnswer() {
        keys.claim(KEY, REQUEST, "msg_1");

        assertThat(keys.claim(KEY, OTHER_REQUEST, "msg_2")).isEqualTo(REUSED);
    }

    /** A request refused before it asked: retries get the refusal, and no later one takes its place. */
    @Test
    void aRefusalTakesTheAnswersPlace() throws SQLException {
        keys.claim(KEY, REQUEST, "msg_1");

        keys.refuse(KEY, "msg_other", 404, "{\"code\":\"wrong\"}");
        assertThat(column("streamed_message_id")).as("another message's refusal is not this key's").isEqualTo("msg_1");

        keys.refuse(KEY, "msg_1", 422, "{\"code\":\"input_blocked\"}");
        keys.refuse(KEY, "msg_1", 404, "{\"code\":\"late\"}");
        assertThat(keys.claim(KEY, REQUEST, "msg_3")).isEqualTo(new Claim.Finished(422, "{\"code\":\"input_blocked\"}"));
        assertThat(column("streamed_message_id")).isNull();
    }

    /**
     * Once a retry has come, the first request's refusal is stored no more: the retry may be asking for the answer just now,
     * as when two versions of the engine that judge it differently run side by side, and later retries must get that answer
     * and not the refusal. Whether the first request is slow or has been under way for longer than any may, it is the same.
     */
    @Test
    void aRefusalThatComesAfterARetryIsNotStored() throws SQLException {
        keys.claim(KEY, REQUEST, "msg_1");
        assertThat(keys.claim(KEY, REQUEST, "msg_2")).isEqualTo(new Claim.Answer("msg_1"));

        keys.refuse(KEY, "msg_1", 422, "{\"code\":\"input_blocked\"}");

        assertThat(keys.claim(KEY, REQUEST, "msg_3")).isEqualTo(new Claim.Answer("msg_1"));

        change("expires_at = now() - interval '1 second'");
        assertThat(keys.claim(KEY, REQUEST, "msg_4")).isEqualTo(ACQUIRED);
        change("locked_until = now() - interval '1 second'");
        keys.refuse(KEY, "msg_4", 422, "{\"code\":\"input_blocked\"}");
        assertThat(keys.claim(KEY, REQUEST, "msg_5")).isEqualTo(new Claim.Answer("msg_4"));
    }

    /**
     * The same where the two meet: the first request's refusal waits for the key while a retry holds it, and the retry
     * commits first. The refusal then finds the retry's mark, and is not stored.
     */
    @Test
    void aRefusalThatWaitsForARetryIsNotStored() throws Exception {
        keys.claim(KEY, REQUEST, "msg_1");
        try (Connection retry = TestDatabase.admin(DATABASE); Statement statement = retry.createStatement();
                ExecutorService thread = Executors.newSingleThreadExecutor()) {
            retry.setAutoCommit(false);
            statement.execute("SELECT 1 FROM engine.tenancy_idempotency_keys FOR UPDATE");
            Future<?> refusal = thread.submit(() -> keys.refuse(KEY, "msg_1", 422, "{\"code\":\"input_blocked\"}"));
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("1")));
            statement.execute("UPDATE engine.tenancy_idempotency_keys SET locked_until = '-infinity'");
            retry.commit();
            refusal.get(10, TimeUnit.SECONDS);
        }

        assertThat(column("streamed_message_id")).isEqualTo("msg_1");
        assertThat(keys.claim(KEY, REQUEST, "msg_2")).isEqualTo(new Claim.Answer("msg_1"));
    }

    /** An expired key starts over: it names the new request's answer, or nothing when the new request asks for none. */
    @Test
    void anExpiredKeyNamesAnew() throws SQLException {
        keys.claim(KEY, REQUEST, "msg_1");
        change("expires_at = now() - interval '1 second'");

        assertThat(keys.claim(KEY, OTHER_REQUEST, "msg_2")).isEqualTo(ACQUIRED);
        assertThat(keys.claim(KEY, OTHER_REQUEST, "msg_3")).isEqualTo(new Claim.Answer("msg_2"));

        change("expires_at = now() - interval '1 second'");
        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(ACQUIRED);
        assertThat(column("streamed_message_id")).isNull();
        keys.finish(KEY, 201, "{\"id\":\"new\"}");
        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{\"id\":\"new\"}"));
    }

    /**
     * A question turned away at first, as when the budget was spent, may only be asked by a retry hours later. Each retry
     * starts the key's day again, so the next one still gets that answer, rather than a second one that costs as much.
     */
    @Test
    void everyRetryStartsTheDayOfAnAnswersKeyAgain() throws SQLException {
        keys.claim(KEY, REQUEST, "msg_1");

        for (String retry : List.of("msg_2", "msg_3")) {
            change("expires_at = now() + interval '1 hour'");

            assertThat(keys.claim(KEY, REQUEST, retry)).isEqualTo(new Claim.Answer("msg_1"));
            assertThat(timeIn("expires_at")).isCloseTo(Instant.now().plus(24, ChronoUnit.HOURS), within(1, ChronoUnit.MINUTES));
        }
    }

    /** An answer or a refusal that is stored goes after its day, however often it is asked for: what ran did so in the first request. */
    @Test
    void aRetryDoesNotMoveTheExpiryOfWhatIsStored() throws SQLException {
        keys.claim(KEY, REQUEST);
        keys.finish(KEY, 201, "{}");
        change("expires_at = now() + interval '1 hour'");
        Instant before = timeIn("expires_at");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Finished(201, "{}"));

        assertThat(timeIn("expires_at")).isEqualTo(before);
    }

    @Test
    void aNamedAnswerGoesOnlyToItsOwnKey() throws SQLException {
        Key otherApplication = new Key(TENANT_A, "app_a2", KEY.value());
        Key otherTenant = new Key(TENANT_B, "app_b", KEY.value());
        Key otherValue = new Key(TENANT_A, "app_a", "key_2");

        keys.claim(KEY, REQUEST, "msg_1");

        assertThat(keys.claim(otherApplication, REQUEST, "msg_2")).isEqualTo(ACQUIRED);
        assertThat(keys.claim(otherTenant, REQUEST, "msg_3")).isEqualTo(ACQUIRED);
        assertThat(keys.claim(otherValue, REQUEST, "msg_4")).isEqualTo(ACQUIRED);
        assertThat(keys.claim(KEY, REQUEST, "msg_5")).isEqualTo(new Claim.Answer("msg_1"));
        // The retry took its own key from the first request, and none of the others.
        assertThat(TestDatabase.firstColumn(DATABASE,
                "SELECT streamed_message_id FROM engine.tenancy_idempotency_keys WHERE locked_until > now() ORDER BY 1"))
                .containsExactly("msg_2", "msg_3", "msg_4");
    }

    @Test
    void anAnswerNeedsItsMessage() {
        assertThatThrownBy(() -> keys.claim(KEY, REQUEST, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> keys.claim(KEY, REQUEST, "")).isInstanceOf(IllegalArgumentException.class);

        assertThat(keys.claim(KEY, REQUEST)).as("nothing was taken").isEqualTo(ACQUIRED);
    }

    /** Many requests with one key at once: one gets the key, and all the others get the message it named. */
    @Test
    void ofManyRequestsAtOnceAllGetOneAnswer() throws Exception {
        try (ExecutorService requests = Executors.newFixedThreadPool(8)) {
            List<Future<Claim>> claims = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                String message = "msg_" + i;
                claims.add(requests.submit(() -> keys.claim(KEY, REQUEST, message)));
            }
            int acquired = 0;
            Set<Claim> answers = new HashSet<>();
            for (Future<Claim> claim : claims) {
                if (claim.get(30, TimeUnit.SECONDS) instanceof Claim.Answer answer) {
                    answers.add(answer);
                } else {
                    assertThat(claim.get()).isEqualTo(ACQUIRED);
                    acquired++;
                }
            }
            assertThat(acquired).isEqualTo(1);
            assertThat(answers).containsExactly(new Claim.Answer(column("streamed_message_id")));
        }
    }

    /** The table holds the rule itself: an answer that is a message has its ID, a 200 and no body. */
    @Test
    void theTableKeepsAnAnswerThatIsAMessageWithoutABody() throws SQLException {
        keys.claim(KEY, REQUEST);

        for (String wrong : List.of(
                "response_status = 201, response_body = NULL, streamed_message_id = 'msg_1'",
                "response_status = 200, response_body = '{}', streamed_message_id = 'msg_1'",
                "response_status = NULL, response_body = NULL, streamed_message_id = 'msg_1'",
                "response_status = 200, response_body = NULL, streamed_message_id = ''")) {
            assertThatThrownBy(() -> change(wrong)).isInstanceOf(SQLException.class)
                    .hasMessageContaining("tenancy_idempotency_keys_streamed");
        }
        change("response_status = 200, response_body = NULL, streamed_message_id = 'msg_1'");

        assertThat(keys.claim(KEY, REQUEST)).isEqualTo(new Claim.Answer("msg_1"));
    }

    @Test
    void anAnswerDoesNotMoveTheExpiry() throws SQLException {
        keys.claim(KEY, REQUEST);
        change("expires_at = now() + interval '1 hour'");
        Instant before = timeIn("expires_at");

        keys.finish(KEY, 201, "{}");

        assertThat(timeIn("expires_at")).isEqualTo(before);
    }

    @Test
    void requestsAtTheSameMomentGetTheKeyOnce() throws Exception {
        int requests = 8;
        CyclicBarrier start = new CyclicBarrier(requests);
        List<Future<Claim>> claims = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                claims.add(threads.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return keys.claim(KEY, REQUEST);
                }));
            }
            List<Claim> results = new ArrayList<>();
            for (Future<Claim> claim : claims) {
                results.add(claim.get());
            }
            assertThat(results).containsOnlyOnce(ACQUIRED).filteredOn(IN_USE::equals).hasSize(requests - 1);
        }
    }

    @Test
    void retriesAtTheSameMomentTakeOverADeadRequestOnce() throws Exception {
        keys.claim(KEY, REQUEST);
        change("locked_until = now() - interval '1 second'");
        int requests = 8;
        CyclicBarrier start = new CyclicBarrier(requests);
        List<Future<Claim>> claims = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                claims.add(threads.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return keys.claim(KEY, REQUEST);
                }));
            }
            List<Claim> results = new ArrayList<>();
            for (Future<Claim> claim : claims) {
                results.add(claim.get());
            }
            assertThat(results).containsOnlyOnce(ACQUIRED);
        }
    }

    /**
     * The race of the test above, made certain: another transaction takes the key over while this claim is deciding.
     * Without the row lock this claim would read the old state and take the key over a second time.
     */
    @Test
    void aClaimDecidesOnlyAfterAnotherTakeOverHasEnded() throws Exception {
        keys.claim(KEY, REQUEST);
        change("locked_until = now() - interval '1 second'");
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement();
                ExecutorService thread = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM engine.tenancy_idempotency_keys FOR UPDATE");
            Future<Claim> claim = thread.submit(() -> keys.claim(KEY, REQUEST));
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("1")));
            statement.execute("UPDATE engine.tenancy_idempotency_keys SET locked_until = now() + interval '5 minutes'");
            other.commit();

            assertThat(claim.get(10, TimeUnit.SECONDS)).isEqualTo(IN_USE);
        }
    }

    /**
     * Point 82: a caller turned away is told before its key is let go, so its retry may come just then: it finds the key
     * taken, waits for the request that lets it go, and then finds no key at all. It takes the key as a first request does.
     */
    @Test
    void aKeyThatIsLetGoAsARetryLooksAtItIsTheRetrys() throws Exception {
        keys.claim(KEY, REQUEST);
        try (Connection other = TestDatabase.admin(DATABASE); Statement statement = other.createStatement();
                ExecutorService thread = Executors.newSingleThreadExecutor()) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM engine.tenancy_idempotency_keys FOR UPDATE");
            Future<Claim> claim = thread.submit(() -> keys.claim(KEY, REQUEST));
            await().atMost(Duration.ofSeconds(10)).until(() -> TestDatabase.firstColumn(DATABASE,
                    "SELECT count(*) FROM pg_stat_activity WHERE usename = 'engine_app' AND wait_event_type = 'Lock'")
                    .equals(List.of("1")));
            statement.execute("DELETE FROM engine.tenancy_idempotency_keys");
            other.commit();

            assertThat(claim.get(10, TimeUnit.SECONDS)).isEqualTo(ACQUIRED);
        }
        assertThat(keys.claim(KEY, REQUEST)).as("the retry holds it now").isEqualTo(IN_USE);
    }

    @Test
    void aKeyNeedsAnExistingApplication() {
        assertThatThrownBy(() -> keys.claim(new Key(TENANT_A, "app_unknown", "key_1"), REQUEST))
                .isInstanceOf(DatabaseException.class)
                .hasStackTraceContaining("foreign key");
    }

    /** Foreign keys ignore row-level security, so this only holds because the tenant is part of the key. */
    @Test
    void aKeyCannotPointAtAnotherTenantsApplication() {
        assertThatThrownBy(() -> keys.claim(new Key(TENANT_A, "app_b", "key_1"), REQUEST))
                .isInstanceOf(DatabaseException.class)
                .hasStackTraceContaining("foreign key");
    }
}
