package aie.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import aie.adapters.storepg.PgJobs;
import aie.adapters.storepg.PgPool;
import aie.adapters.storepg.PgRuntime;
import aie.adapters.storepg.PgScheduler;
import aie.adapters.storepg.PgScheduler.Recurring;
import aie.adapters.storepg.TestDatabase;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.ports.DatabaseException;
import aie.ports.JobPort;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Whose job is next (point 147), with the real scheduler on the real scripts: however many one tenant has, the others' come first. */
@Testcontainers
class JobTurnsTest {

    private static final Owner BUSY = new Owner("key_a", "ten_a", "app_a");
    private static final Owner OTHER = new Owner("key_b", "ten_b", "app_b");
    /** How many jobs a worker has at once here. */
    private static final int AT_ONCE = 2;
    /** One is for its recurring task, and runs jobs besides. */
    private static final int THREADS = AT_ONCE + 1;

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgPool database;

    private final Jobs jobs = new DatabaseJobs(database, new PgJobs(database));
    /** Each run in its order, by tenant and job. */
    private final List<String> runs = Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = PgRuntime.pool(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD, 4);
    }

    @AfterAll
    static void closeThePool() {
        database.close();
    }

    @BeforeEach
    void startWithoutJobs() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.jobs_jobs, engine.jobs_scheduled_tasks");
    }

    private PgScheduler worker(JobPort.Runner runner) {
        PgScheduler worker = PgScheduler.of(DATABASE.getJdbcUrl(), TestDatabase.APP_PASSWORD,
                List.of(new Recurring("tidy", Duration.ofHours(1), () -> runs.add("tidy"))), AT_ONCE, runner);
        worker.start();
        return worker;
    }

    private Optional<Duration> run(String tenantId, String jobId) {
        runs.add(tenantId + "/" + jobId);
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Optional.empty();
    }

    private void start(Owner caller, int count) {
        for (int i = 0; i < count; i++) {
            jobs.start(caller, "test");
        }
    }

    private int place(String of) {
        return runs.stream().map(run -> run.split("/")[0]).toList().indexOf(of);
    }

    private void awaitRuns(int count) {
        await().atMost(Duration.ofSeconds(90)).until(() -> runs.size() >= count);
    }

    /** One tenant has 200 jobs waiting. Another's, and the workers' own task, come among the first, and each job runs once. */
    @Test
    void anotherTenantsJobDoesNotWaitBehindThem() {
        start(BUSY, 200);
        start(OTHER, 1);
        try (PgScheduler one = worker(this::run); PgScheduler two = worker(this::run)) {
            awaitRuns(202);
        }

        assertThat(place("ten_b")).isBetween(0, 2 * THREADS);
        assertThat(place("tidy")).isBetween(0, 2 * THREADS);
        assertThat(runs).as("each once, by one of the two").hasSize(202).doesNotHaveDuplicates();
    }

    /** One comes while a worker is full of another tenant's. It takes no more than it can run, so the one that comes is next. */
    @Test
    void aJobThatComesLaterDoesNotWaitEither() {
        CountDownLatch full = new CountDownLatch(1);
        start(BUSY, 50);
        try (PgScheduler worker = worker((tenantId, jobId) -> {
            Optional<Duration> done = run(tenantId, jobId);
            try {
                assertThat(full.await(60, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return done;
        })) {
            awaitRuns(1 + THREADS);
            start(OTHER, 1);
            full.countDown();
            awaitRuns(52);
        }

        assertThat(place("ten_b")).as("after its own task, those under way and those that begin with it")
                .isBetween(1 + THREADS, 2 * THREADS);
    }

    /** What a tenant finished no longer counts, so its next is not behind for what it had long ago. */
    @Test
    void onlyJobsUnderWayCount() throws SQLException {
        start(BUSY, 3);
        assertThat(priorities()).containsExactly("0", "-1", "-2");

        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET status = 'succeeded', finished_at = now()");
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.jobs_scheduled_tasks");
        start(BUSY, 1);
        assertThat(priorities()).containsExactly("0");
    }

    /** One that no worker heard of never ends by itself, so it ends at once, or counts for a day when its instance died. */
    @Test
    void jobsNobodyHeardOfDoNotCountForGood() throws SQLException {
        Jobs unheard = new DatabaseJobs(database, (tenantId, jobId, ahead) -> {
            throw new DatabaseException("too busy", null);
        });
        assertThatThrownBy(() -> unheard.start(BUSY, "test")).isInstanceOf(DatabaseException.class);
        start(BUSY, 1);
        assertThat(priorities()).containsExactly("0");

        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET created_at = now() - interval '25 hours'");
        start(BUSY, 2);
        assertThat(priorities()).containsExactly("0", "0", "-1");
    }

    /** An api of the version before adds a job without a priority, which PostgreSQL would put before all others. */
    @Test
    void aJobWithoutAPriorityIsATenantsFirst() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "INSERT INTO engine.jobs_scheduled_tasks (task_name, task_instance, execution_time, picked, version)"
                + " VALUES ('job', 'ten_a/job_old', now(), false, 1)");
        assertThat(priorities()).containsExactly("0");
    }

    private static List<String> priorities() throws SQLException {
        return TestDatabase.firstColumn(DATABASE, "SELECT priority FROM engine.jobs_scheduled_tasks ORDER BY priority DESC");
    }
}
