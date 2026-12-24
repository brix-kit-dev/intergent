package aie.adapters.storepg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.ports.DatabaseBusyException;
import aie.ports.DatabaseException;
import aie.ports.DatabasePort;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Point 82: nothing waits for the database for long. A pool with no connection to give, or a lock that another
 * transaction keeps, fails as busy after 2 seconds, and work under way tries again; the database ends a transaction whose
 * engine says nothing more, so that its locks are free again; and a connection that went silent is given up and replaced.
 * Where the runtime's own times would make a test wait, it takes shorter ones.
 */
@Testcontainers
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BusyDatabaseTest {

    /** The runtime's times, but a stuck transaction ends after a second, and a silent connection after two. */
    private static final PgTimes QUICK = new PgTimes(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(2));
    private static final String TAKE = "UPDATE busy_probe SET taken = taken + 1 WHERE id = 1";
    private static final Duration JUST_UNDER_TWO_SECONDS = Duration.ofMillis(1900);

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    @BeforeAll
    static void createRoles() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
    }

    @BeforeEach
    void aRowToHold() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "CREATE TABLE engine.busy_probe (id integer PRIMARY KEY, taken integer NOT NULL);"
                + " INSERT INTO engine.busy_probe VALUES (1, 0); GRANT SELECT, UPDATE ON engine.busy_probe TO engine_app");
    }

    @AfterEach
    void dropIt() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "DROP TABLE engine.busy_probe");
    }

    private static PgPool pool(int size, PgTimes times) {
        return PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, size, times);
    }

    /** Holds the row, as a transaction does that is stuck. It lets go when it is closed. */
    private static Connection holdTheRow() throws SQLException {
        Connection stuck = TestDatabase.admin(DATABASE);
        stuck.setAutoCommit(false);
        try (Statement lock = stuck.createStatement()) {
            lock.executeQuery("SELECT 1 FROM engine.busy_probe WHERE id = 1 FOR UPDATE").next();
        }
        return stuck;
    }

    private static int taken() throws SQLException {
        return Integer.parseInt(TestDatabase.firstColumn(DATABASE, "SELECT taken FROM engine.busy_probe").getFirst());
    }

    /** Adds one to the row in a transaction of the tenant's, trying as long as this. */
    private static int take(PgPool pool, Duration trying) {
        return pool.inTenantTx("ten_a", trying, tx -> tx.update(TAKE));
    }

    private static int take(PgPool pool) {
        return pool.inTenantTx("ten_a", tx -> tx.update(TAKE));
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }

    /**
     * A busy database is told within 2 s, a stuck transaction ends after 10, and a silence after 15: with some seconds more
     * for a new connection, before the work under way gives up, and before the leases of the answers run out (point 82).
     */
    @Test
    void theRuntimesTimes() {
        assertThat(PgTimes.RUNTIME).isEqualTo(new PgTimes(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(10),
                Duration.ofSeconds(15)));
        assertThat(PgTimes.RUNTIME.silence().plusSeconds(5)).isLessThan(DatabasePort.UNDER_WAY);
        try (PgPool pool = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 1)) {
            List<String> settings = pool.inSystemTx(tx -> tx.query("SELECT current_setting('lock_timeout') || ' '"
                    + " || current_setting('statement_timeout') || ' ' || current_setting('idle_in_transaction_session_timeout')"
                    + " AS settings", row -> row.string("settings")));

            assertThat(settings).containsExactly("2s 10s 10s");
        }
        assertThatThrownBy(() -> new PgTimes(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(30),
                Duration.ofSeconds(30))).isInstanceOf(IllegalArgumentException.class);
    }

    /** With every connection in use, a transaction waits 2 seconds for one, then fails as busy, having done nothing. */
    @Test
    void aTransactionWaitsTwoSecondsForAConnectionAtMost() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        try (PgPool pool = pool(1, PgTimes.RUNTIME)) {
            CompletableFuture<Void> other = CompletableFuture.runAsync(() -> pool.inSystemTx(tx -> {
                holding.countDown();
                try {
                    return done.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();

            long asked = System.nanoTime();
            assertThatThrownBy(() -> pool.inSystemTx(tx -> tx.update(TAKE))).isInstanceOf(DatabaseBusyException.class);
            assertThat(since(asked)).isBetween(JUST_UNDER_TWO_SECONDS, Duration.ofSeconds(4));

            done.countDown();
            other.get(10, TimeUnit.SECONDS);
            assertThat(taken()).isZero();
        }
    }

    /** What another transaction holds is waited for 2 seconds; then the transaction fails as busy and is rolled back. */
    @Test
    void aTransactionWaitsTwoSecondsForALockAtMost() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            long asked = System.nanoTime();
            assertThatThrownBy(() -> take(pool)).isInstanceOf(DatabaseBusyException.class);
            assertThat(since(asked)).isBetween(JUST_UNDER_TWO_SECONDS, Duration.ofSeconds(4));

            stuck.rollback();
            assertThat(take(pool)).as("the connection still serves").isEqualTo(1);
        }
        assertThat(taken()).isEqualTo(1);
    }

    /** Work under way tries a busy database again until it gets through, and is done once. */
    @Test
    void workUnderWayGoesOnTryingUntilItGetsThrough() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            CompletableFuture<Integer> work = CompletableFuture.supplyAsync(
                    () -> take(pool, Duration.ofSeconds(20)));
            Thread.sleep(3_000);
            assertThat(work).as("one try is over by now, and the work goes on").isNotDone();

            stuck.rollback();
            assertThat(work.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThat(taken()).isEqualTo(1);
    }

    /** Work under way gives up in the end too, and a failure that is not the database's being busy ends it at once. */
    @Test
    void workUnderWayTriesNoLongerThanItMay() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            long asked = System.nanoTime();
            assertThatThrownBy(() -> take(pool, Duration.ofSeconds(3)))
                    .isInstanceOf(DatabaseBusyException.class);
            assertThat(since(asked)).isBetween(Duration.ofSeconds(3), Duration.ofSeconds(8));
            stuck.rollback();

            long wrong = System.nanoTime();
            assertThatThrownBy(() -> pool.inTenantTx("ten_a", Duration.ofSeconds(20), tx -> tx.update("UPDATE no_such_table SET a = 1")))
                    .isInstanceOf(DatabaseException.class).isNotInstanceOf(DatabaseBusyException.class);
            assertThat(since(wrong)).isLessThan(Duration.ofSeconds(2));
        }
    }

    /**
     * Point 106: once the instance stops, work under way tries no more. It ends after the try at hand, which waits 2 s at
     * most for the lock, so that an answer's model is stopped and what it used is metered before the instance goes. Work
     * that comes after still runs, once.
     */
    @Test
    void workUnderWayTriesNoMoreOnceTheInstanceStops() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            CompletableFuture<Integer> work = CompletableFuture.supplyAsync(() -> take(pool, Duration.ofSeconds(20)));
            Thread.sleep(3_000);
            assertThat(work).as("one try is over by now, and the work goes on").isNotDone();

            long told = System.nanoTime();
            pool.stopWaiting();
            assertThatThrownBy(() -> work.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(DatabaseBusyException.class);
            assertThat(since(told)).isLessThan(Duration.ofSeconds(3));

            stuck.rollback();
            assertThat(take(pool, Duration.ofSeconds(20))).isEqualTo(1);
        }
        assertThat(taken()).isEqualTo(1);
    }

    /**
     * Point 106: once the instance stops, every transaction waits a moment at most for a lock, a request as work under way,
     * so that answers whose writes hang on a locked table each take a connection only a moment, however many.
     */
    @Test
    void onceTheInstanceStopsALockIsWaitedForAMomentOnly() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            pool.stopWaiting();

            long asked = System.nanoTime();
            assertThatThrownBy(() -> take(pool)).isInstanceOf(DatabaseBusyException.class);
            assertThat(since(asked)).isLessThan(Duration.ofSeconds(1));
            long underWay = System.nanoTime();
            assertThatThrownBy(() -> take(pool, Duration.ofSeconds(20))).isInstanceOf(DatabaseBusyException.class);
            assertThat(since(underWay)).isLessThan(Duration.ofSeconds(1));
            long system = System.nanoTime();
            assertThatThrownBy(() -> pool.inSystemTx(tx -> tx.update(TAKE))).isInstanceOf(DatabaseBusyException.class);
            assertThat(since(system)).isLessThan(Duration.ofSeconds(1));

            stuck.rollback();
            assertThat(take(pool)).isEqualTo(1);
        }
        assertThat(taken()).isEqualTo(1);
    }

    /**
     * Point 106: what keeps a result its model gave, such as the ending of a completed answer, goes on trying after the
     * stop, so that a completed answer is not stored as interrupted because its row was locked for a moment then.
     */
    @Test
    void whatKeepsAModelsResultGoesOnTryingAfterTheStop() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            CompletableFuture<Integer> ending = CompletableFuture.supplyAsync(
                    () -> pool.inTenantTxEvenWhenStopped("ten_a", Duration.ofSeconds(20), tx -> tx.update(TAKE)));
            Thread.sleep(500);
            pool.stopWaiting();
            Thread.sleep(3_000);
            assertThat(ending).as("its first try is over by now, and it goes on").isNotDone();

            stuck.rollback();
            assertThat(ending.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        }
        assertThat(taken()).isEqualTo(1);
    }

    /**
     * Point 106: once the instance stops, it waits a moment only for each lock, as every other transaction does, and goes
     * on trying: so it holds a connection a moment at a time and takes turns with the stopped answers' metering, however
     * many wait so, and none of them for seconds.
     */
    @Test
    void whatKeepsAResultWaitsAMomentForEachLockOnceTheInstanceStops() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            pool.stopWaiting();

            long trying = System.nanoTime();
            assertThatThrownBy(() -> pool.inTenantTxEvenWhenStopped("ten_a", Duration.ofMillis(600), tx -> tx.update(TAKE)))
                    .isInstanceOf(DatabaseBusyException.class);
            assertThat(since(trying)).as("tries of a moment each, for as long as it may try")
                    .isBetween(Duration.ofMillis(600), Duration.ofMillis(1_500));

            stuck.rollback();
        }
        assertThat(taken()).isZero();
    }

    /**
     * Work under way keeps its place in the queue for a connection for as long as it may wait, though requests that came
     * after it give up: it is not sent to the end of the queue every 2 seconds. Here 40 transactions of 0.2 s each come first.
     */
    @Test
    void workUnderWayKeepsItsPlaceInTheQueue() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        List<CompletableFuture<?>> all = new ArrayList<>();
        try (PgPool pool = pool(1, PgTimes.RUNTIME)) {
            for (int first = 0; first < 20; first++) {
                all.add(CompletableFuture.runAsync(() -> slow(pool, order, "before"), Thread::startVirtualThread));
            }
            Thread.sleep(200);
            all.add(CompletableFuture.runAsync(() -> slow(pool, order, "under way"), Thread::startVirtualThread));
            Thread.sleep(200);
            for (int later = 0; later < 20; later++) {
                all.add(CompletableFuture.runAsync(() -> slow(pool, order, "after"), Thread::startVirtualThread));
            }
            CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(40, TimeUnit.SECONDS);
        }

        assertThat(order).as("each of them waits as work under way does").hasSize(41);
        assertThat(order.subList(0, 20)).containsOnly("before");
        assertThat(order.get(20)).isEqualTo("under way");
    }

    private static void slow(PgPool pool, List<String> order, String who) {
        pool.inTenantTx("ten_a", Duration.ofSeconds(20), tx -> {
            order.add(who);
            return tx.query("SELECT 1 AS one FROM pg_sleep(0.2)", row -> row.number("one"));
        });
    }

    /**
     * A connection that broke off before the commit was sent, as each one just in use does when the database restarts, did
     * nothing, so the work under way is done again on another, and a request is told that the database is busy, not that
     * the engine failed.
     */
    @Test
    void whatBrokeOffBeforeTheCommitIsDoneAgain() throws Exception {
        try (PgPool pool = pool(2, PgTimes.RUNTIME)) {
            assertThat(take(pool)).isEqualTo(1);
            endTheEnginesSessions();

            assertThat(take(pool, Duration.ofSeconds(10))).as("the connection just used is given out as it is").isEqualTo(1);

            AtomicInteger runs = new AtomicInteger();
            assertThatThrownBy(() -> pool.inTenantTx("ten_a", tx -> {
                runs.incrementAndGet();
                tx.update(TAKE);
                endTheEnginesSessions();
                return tx.update(TAKE);
            })).isInstanceOf(DatabaseBusyException.class).hasMessageContaining("57P01");
            assertThat(runs).as("a request is not tried again here").hasValue(1);
        }
        assertThat(taken()).isEqualTo(2);
    }

    /** Ends every session of engine_app at the database, as a restart does. */
    private static void endTheEnginesSessions() {
        try {
            TestDatabase.firstColumn(DATABASE, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'engine_app'");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A commit that was sent and never answered may have gone through, so the work is not done again, and nobody is told
     * that nothing was done. Here it did go through, and only the database's word on it was lost.
     */
    @Test
    void aCommitWithoutAnAnswerIsNotDoneAgain() throws Exception {
        try (Relay relay = new Relay(DATABASE.getHost(), DATABASE.getMappedPort(5432));
                PgPool pool = PgRuntime.pool("jdbc:postgresql://127.0.0.1:" + relay.port() + "/engine", TestDatabase.APP_PASSWORD, 1,
                        QUICK)) {
            AtomicInteger runs = new AtomicInteger();

            assertThatThrownBy(() -> pool.inTenantTx("ten_a", Duration.ofSeconds(10), tx -> {
                runs.incrementAndGet();
                int updated = tx.update(TAKE);
                relay.swallowAnswers();
                return updated;
            })).isInstanceOf(DatabaseException.class).isNotInstanceOf(DatabaseBusyException.class);

            assertThat(runs).hasValue(1);
        }
        assertThat(taken()).as("the commit went through").isEqualTo(1);
    }

    /** A statement that the database ended for running too long did nothing: work under way is done again, a request turned away. */
    @Test
    void whatRanTooLongDidNothing() {
        try (PgPool pool = pool(1, QUICK)) {
            AtomicInteger runs = new AtomicInteger();
            List<Long> slept = pool.inTenantTx("ten_a", Duration.ofSeconds(10), tx -> tx.query(
                    "SELECT 1 AS one FROM pg_sleep(?::float8)", row -> row.number("one"), runs.incrementAndGet() == 1 ? "5" : "0"));
            assertThat(slept).containsExactly(1L);
            assertThat(runs).hasValue(2);

            assertThatThrownBy(() -> pool.inTenantTx("ten_a", tx -> tx.query("SELECT 1 AS one FROM pg_sleep(5)", row -> row.number("one"))))
                    .isInstanceOf(DatabaseBusyException.class)
                    .hasMessage("A statement ran too long (57014), so nothing of the transaction was done");
        }
    }

    /** Whoever reads the log of a request turned away learns why: a full pool, a lock, or a database out of reach. */
    @Test
    void aBusyFailureSaysWhy() throws Exception {
        try (PgPool pool = pool(1, PgTimes.RUNTIME); Connection stuck = holdTheRow()) {
            assertThatThrownBy(() -> take(pool)).hasMessage("A statement did not get its lock in time (55P03), so nothing of the"
                    + " transaction was done");
            stuck.rollback();
            CompletableFuture<Void> using = CompletableFuture.runAsync(() -> pool.inSystemTx(tx -> tx.query(
                    "SELECT 1 AS one FROM pg_sleep(4)", row -> row.number("one"))));
            Thread.sleep(300);
            assertThatThrownBy(() -> take(pool)).isInstanceOf(DatabaseBusyException.class)
                    .hasMessage("No connection came free in time: 1 in use, 0 more waiting. Nothing of the transaction was done");
            using.get(10, TimeUnit.SECONDS);

            TestDatabase.asAdmin(DATABASE, "ALTER ROLE engine_app NOLOGIN");
            try {
                endTheEnginesSessions();
                Thread.sleep(600);
                assertThatThrownBy(() -> take(pool)).isInstanceOf(DatabaseBusyException.class)
                        .hasMessage("The database gave no connection (28000), so nothing of the transaction was done");
            } finally {
                TestDatabase.asAdmin(DATABASE, "ALTER ROLE engine_app LOGIN");
            }
        }
    }

    /**
     * A transaction whose engine says nothing more, as when its machine stopped or its thread hangs, is ended by the
     * database, so another gets what it held. The one that hung fails once it goes on.
     */
    @Test
    void theDatabaseEndsATransactionThatSaysNothingMore() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        try (PgPool pool = pool(2, QUICK)) {
            CompletableFuture<Integer> hung = CompletableFuture.supplyAsync(() -> pool.inTenantTx("ten_a", tx -> {
                tx.update(TAKE);
                holding.countDown();
                try {
                    done.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return tx.update(TAKE);
            }));
            assertThat(holding.await(10, TimeUnit.SECONDS)).isTrue();

            long asked = System.nanoTime();
            assertThat(take(pool, Duration.ofSeconds(10))).isEqualTo(1);
            assertThat(since(asked)).as("the time until the lock was free").isLessThan(Duration.ofSeconds(5));

            done.countDown();
            assertThatThrownBy(() -> hung.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(DatabaseBusyException.class);
            assertThat(take(pool)).as("the pool has a sound connection again").isEqualTo(1);
        }
        assertThat(taken()).as("what the hung transaction did is undone").isEqualTo(2);
    }

    /**
     * A network that swallows everything and says nothing, as when a firewall forgets a connection: a statement that waits
     * for its answer fails once the silence is too long, and one that comes to a connection gone silent while idle gets
     * another. Both within seconds, and with no word from the database.
     */
    @Test
    void aConnectionThatWentSilentIsGivenUpAndReplaced() throws Exception {
        try (Relay relay = new Relay(DATABASE.getHost(), DATABASE.getMappedPort(5432));
                PgPool pool = PgRuntime.pool("jdbc:postgresql://127.0.0.1:" + relay.port() + "/engine", TestDatabase.APP_PASSWORD, 1,
                        QUICK)) {
            assertThat(take(pool)).isEqualTo(1);

            CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> pool.inSystemTx(tx -> tx.query(
                    "SELECT 1 AS one FROM pg_sleep(0.8)", row -> row.number("one"))));
            Thread.sleep(300);
            long silent = System.nanoTime();
            relay.swallowAll();
            assertThatThrownBy(() -> waiting.get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(DatabaseException.class);
            assertThat(since(silent)).as("the time until the statement is given up").isLessThan(Duration.ofSeconds(6));
            assertThat(take(pool, Duration.ofSeconds(5))).isEqualTo(1);

            relay.swallowAll();
            Thread.sleep(600);
            long asked = System.nanoTime();
            assertThat(take(pool, Duration.ofSeconds(5))).isEqualTo(1);
            assertThat(since(asked)).as("the time to find an idle connection dead and open another").isLessThan(Duration.ofSeconds(4));
        }
    }

    /** Passes bytes on between a client and the database, until it is told to swallow those of the connections it has. */
    private static final class Relay implements AutoCloseable {

        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final List<Pair> pairs = new CopyOnWriteArrayList<>();

        /** One connection, both ways. */
        private static final class Pair {

            private final Socket client;
            private final Socket database;
            private volatile boolean swallowing;
            private volatile boolean swallowingAnswers;

            Pair(Socket client, Socket database) {
                this.client = client;
                this.database = database;
                pass(client, database, () -> swallowing);
                pass(database, client, () -> swallowing || swallowingAnswers);
            }

            private static void pass(Socket from, Socket to, BooleanSupplier swallows) {
                Thread.ofVirtual().start(() -> {
                    byte[] bytes = new byte[8192];
                    try {
                        InputStream in = from.getInputStream();
                        OutputStream out = to.getOutputStream();
                        for (int read = in.read(bytes); read >= 0; read = in.read(bytes)) {
                            if (!swallows.getAsBoolean()) {
                                out.write(bytes, 0, read);
                                out.flush();
                            }
                        }
                        if (!swallows.getAsBoolean()) {
                            to.close();
                        }
                    } catch (IOException over) {
                        // One end is gone. A swallowing relay tells the other end nothing.
                    }
                });
            }
        }

        Relay(String host, int port) throws IOException {
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        pairs.add(new Pair(server.accept(), new Socket(host, port)));
                    }
                } catch (IOException closed) {
                    // The test is over.
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        /** From now on the connections there are pass nothing on and stay open. New ones work. */
        void swallowAll() {
            pairs.forEach(pair -> pair.swallowing = true);
        }

        /** The same for what the database says alone: what the client says still reaches it. */
        void swallowAnswers() {
            pairs.forEach(pair -> pair.swallowingAnswers = true);
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Pair pair : pairs) {
                pair.client.close();
                pair.database.close();
            }
        }
    }
}
