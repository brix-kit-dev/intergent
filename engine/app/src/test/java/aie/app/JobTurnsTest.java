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
import java.util.concurrent.atomic.AtomicInteger;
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
    /** How many jobs a worker has at once here, its recurring task among them. */
    private static final int THREADS = 3;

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
                List.of(new Recurring("tidy", Duration.ofHours(1), () -> runs.add("tidy"))), THREADS, 1, runner);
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

    /** The line for files has its own thread, so what fills one of the two is nothing to the other. */
    @Test
    void theJobsOfOneLineDoNotWaitForThoseOfTheOther() {
        for (JobPort.Line full : JobPort.Line.values()) {
            runs.clear();
            CountDownLatch go = new CountDownLatch(1);
            List<String> held = new ArrayList<>();
            for (int i = 0; i < THREADS + 1; i++) {
                held.add(jobs.start(BUSY, "test", full));
            }
            try (PgScheduler worker = worker((tenantId, jobId) -> {
                Optional<Duration> done = run(tenantId, jobId);
                if (held.contains(jobId)) {
                    try {
                        assertThat(go.await(60, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return done;
            })) {
                int underWay = full == JobPort.Line.FILES ? 1 : THREADS;
                await().atMost(Duration.ofSeconds(30)).until(() -> runs.stream().filter(run -> run.startsWith("ten_a")).count() == underWay);
                jobs.start(OTHER, "test", full == JobPort.Line.FILES ? JobPort.Line.ORDINARY : JobPort.Line.FILES);
                await().atMost(Duration.ofSeconds(30)).until(() -> place("ten_b") >= 0);
                assertThat(runs.stream().filter(run -> run.startsWith("ten_a"))).as("of the line that is full").hasSize(underWay);
                go.countDown();
                await().atMost(Duration.ofSeconds(30)).until(() -> runs.stream().filter(run -> run.startsWith("ten_a")).count() == held.size());
            }
        }
    }

    /** The scheduler of a line meets the other's jobs in the table as it starts, and may keep none of them from it. */
    @Test
    void aWorkerThatStartsOnFullLinesDoesTheJobsOfBothAtOnce() {
        for (int i = 0; i < 20; i++) {
            jobs.start(BUSY, "test", i % 2 == 0 ? JobPort.Line.FILES : JobPort.Line.ORDINARY);
        }
        try (PgScheduler one = worker(this::run); PgScheduler two = worker(this::run)) {
            await().atMost(Duration.ofSeconds(40)).until(() -> runs.size() >= 21);
        }

        assertThat(runs).as("each once, and the worker's own task").hasSize(21).doesNotHaveDuplicates();
    }

    /** Among those of the line for files too, each tenant's come in turn. */
    @Test
    void anotherTenantsFileDoesNotWaitBehindThem() {
        for (int i = 0; i < 20; i++) {
            jobs.start(BUSY, "test", JobPort.Line.FILES);
        }
        jobs.start(OTHER, "test", JobPort.Line.FILES);
        try (PgScheduler worker = worker(this::run)) {
            awaitRuns(22);
        }

        assertThat(place("ten_b")).as("after the worker's own task and the first of the other tenant").isBetween(0, 3);
    }

    /** Each part of a long one counts like one more of its tenant's, so a scan of 1,000 pages keeps nobody's files waiting (point 173). */
    @Test
    void aJobOfManyPartsLetsTheOthersGoFirst() {
        String scan = jobs.start(BUSY, "test", JobPort.Line.FILES);
        for (int i = 0; i < 3; i++) {
            jobs.start(OTHER, "test", JobPort.Line.FILES);
        }
        AtomicInteger parts = new AtomicInteger(12);
        try (PgScheduler worker = worker((tenantId, jobId) -> {
            run(tenantId, jobId);
            return jobId.equals(scan) && parts.decrementAndGet() > 0 ? Optional.of(Duration.ZERO) : Optional.empty();
        })) {
            awaitRuns(1 + 12 + 3);
        }

        assertThat(runs.stream().map(run -> run.split("/")[0]).toList().lastIndexOf("ten_b"))
                .as("after the worker's own task, the other tenant's three, and three or four parts").isLessThanOrEqualTo(8);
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
        Jobs unheard = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> {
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
