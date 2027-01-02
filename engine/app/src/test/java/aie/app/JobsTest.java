package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.TestDatabase;
import aie.core.LogContext;
import aie.core.jobs.api.JobHandler;
import aie.core.jobs.api.Jobs;
import aie.core.jobs.api.Jobs.Status;
import aie.core.jobs.internal.DatabaseJobs;
import aie.core.jobs.internal.JobRunner;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The jobs on the real scripts (point 144): how each stands, whatever its runs come to. A test runs them itself, one run at a time. */
@Testcontainers
class JobsTest {

    private static final Owner CALLER = new Owner("key_a", "ten_a", "app_a");
    private static final Owner SAME_TENANT = new Owner("key_a2", "ten_a", "app_a2");
    private static final Owner OTHER_TENANT = new Owner("key_b", "ten_b", "app_b");

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    private static PgDatabase database;

    private final List<String> scheduled = new ArrayList<>();
    private final List<Integer> aheads = new ArrayList<>();
    private final Jobs jobs = new DatabaseJobs(database, (tenantId, jobId, ahead, line) -> {
        scheduled.add(tenantId + "/" + jobId);
        aheads.add(ahead);
    });
    private Supplier<JobHandler.Outcome> work = () -> JobHandler.Outcome.DONE;
    private int runs;
    private final JobRunner runner = new JobRunner(database, List.of(new JobHandler() {
        @Override
        public String type() {
            return "test";
        }

        @Override
        public Outcome run(String tenantId, String jobId) {
            runs++;
            return work.get();
        }
    }));

    @BeforeAll
    static void createRolesAndMigrate() throws IOException, InterruptedException {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();
        database = new PgDatabase(new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD),
                Duration.ofSeconds(30));
    }

    @BeforeEach
    void startWithoutJobs() throws SQLException {
        TestDatabase.asAdmin(DATABASE, "TRUNCATE engine.jobs_jobs");
    }

    private Jobs.Job job(String jobId) {
        return jobs.find(CALLER, jobId).orElseThrow();
    }

    private static void change(String assignment) throws SQLException {
        TestDatabase.asAdmin(DATABASE, "UPDATE engine.jobs_jobs SET " + assignment);
    }

    @Test
    void aJobIsHandedOverAndSucceeds() {
        String jobId = jobs.start(CALLER, "test");

        assertThat(jobId).startsWith("job_");
        assertThat(scheduled).containsExactly("ten_a/" + jobId);
        assertThat(job(jobId)).returns("test", Jobs.Job::type).returns(Status.QUEUED, Jobs.Job::status).returns(null, Jobs.Job::finishedAt);

        work = () -> {
            assertThat(job(jobId).status()).isEqualTo(Status.RUNNING);
            return JobHandler.Outcome.DONE;
        };
        assertThat(runner.run("ten_a", jobId)).isEmpty();

        assertThat(job(jobId)).returns(Status.SUCCEEDED, Jobs.Job::status).returns(null, Jobs.Job::errorCode);
        assertThat(job(jobId).finishedAt()).isNotNull();
        assertThat(runner.run("ten_a", jobId)).as("one that has ended runs no more").isEmpty();
        assertThat(runs).isEqualTo(1);
    }

    @Test
    void aJobIsForItsApplicationAlone() {
        String jobId = jobs.start(CALLER, "test");

        assertThat(jobs.find(SAME_TENANT, jobId)).isEmpty();
        assertThat(jobs.find(OTHER_TENANT, jobId)).isEmpty();
        assertThat(runner.run("ten_b", jobId)).as("nor does it run for another tenant").isEmpty();
        assertThat(runs).isZero();
    }

    /** A job that throws waits longer and longer, stands as queued meanwhile, and at last ends as failed. */
    @Test
    void aJobThatFailsIsTriedAFewTimes() {
        String jobId = jobs.start(CALLER, "test");
        work = () -> {
            throw new IllegalStateException("not today");
        };

        List<Duration> waits = new ArrayList<>();
        for (int run = 1; run <= 4; run++) {
            waits.add(runner.run("ten_a", jobId).orElseThrow());
            assertThat(job(jobId).status()).isEqualTo(Status.QUEUED);
        }

        assertThat(waits).containsExactly(Duration.ofSeconds(10), Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15));
        assertThat(runner.run("ten_a", jobId)).isEmpty();
        assertThat(job(jobId)).returns(Status.FAILED, Jobs.Job::status).returns("internal_error", Jobs.Job::errorCode);
        assertThat(job(jobId).finishedAt()).isNotNull();
    }

    /** A job that brings its worker down each time never says how a run ended, and is not run for ever either. */
    @Test
    void aJobWhoseRunsNeverEndFails() throws SQLException {
        String jobId = jobs.start(CALLER, "test");
        change("status = 'running', attempts = 5, failures = 5");

        assertThat(runner.run("ten_a", jobId)).isEmpty();

        assertThat(runs).isZero();
        assertThat(job(jobId).status()).isEqualTo(Status.FAILED);
    }

    /**
     * What a job is about is written just after the job started, so a job that is early looks again at once, and then less
     * and less often. After ten minutes it is canceled.
     */
    @Test
    void aJobAboutNothingIsCanceledInTheEnd() throws SQLException {
        String jobId = jobs.start(CALLER, "test");
        work = () -> JobHandler.Outcome.MISSING;

        assertThat(runner.run("ten_a", jobId)).hasValueSatisfying(wait -> assertThat(wait).isBetween(Duration.ofSeconds(1), Duration.ofSeconds(5)));
        assertThat(job(jobId).status()).isEqualTo(Status.QUEUED);
        change("created_at = now() - interval '30 seconds'");
        assertThat(runner.run("ten_a", jobId)).hasValueSatisfying(wait -> assertThat(wait).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(35)));
        change("created_at = now() - interval '9 minutes'");
        assertThat(runner.run("ten_a", jobId)).contains(Duration.ofMinutes(1));

        change("created_at = now() - interval '10 minutes'");
        assertThat(runner.run("ten_a", jobId)).isEmpty();
        assertThat(job(jobId)).returns(Status.CANCELED, Jobs.Job::status).returns(null, Jobs.Job::errorCode);
    }

    /** Looking for what is not there yet is no failure: however often a job did, it has all its tries afterwards. */
    @Test
    void aLookIsNoFailure() {
        String jobId = jobs.start(CALLER, "test");
        work = () -> JobHandler.Outcome.MISSING;
        for (int look = 0; look < 8; look++) {
            assertThat(runner.run("ten_a", jobId)).isPresent();
        }
        work = () -> {
            throw new IllegalStateException("not today");
        };

        assertThat(runner.run("ten_a", jobId)).contains(Duration.ofSeconds(10));
        assertThat(runner.run("ten_a", jobId)).contains(Duration.ofMinutes(1));
    }

    /** Point 148: a job with more to do runs again at once, and is neither done nor failed until then. */
    @Test
    void aJobWithMoreToDoRunsAgainAtOnce() {
        String jobId = jobs.start(CALLER, "test");
        work = () -> JobHandler.Outcome.MORE;
        for (int part = 0; part < 20; part++) {
            assertThat(runner.run("ten_a", jobId)).contains(Duration.ZERO);
        }
        assertThat(job(jobId).status()).isEqualTo(Status.QUEUED);
        work = () -> JobHandler.Outcome.DONE;

        assertThat(runner.run("ten_a", jobId)).isEmpty();
        assertThat(job(jobId).status()).isEqualTo(Status.SUCCEEDED);
    }

    /** A long job meets many a restart of its worker. What went wrong before a part was done is no reason to give it up (point 173). */
    @Test
    void whatWentWrongBeforeAPartWasDoneNoLongerCounts() {
        String jobId = jobs.start(CALLER, "test");
        for (int part = 0; part < 3; part++) {
            work = () -> {
                throw new IllegalStateException("not today");
            };
            for (Duration wait : List.of(Duration.ofSeconds(10), Duration.ofMinutes(1), Duration.ofMinutes(5))) {
                assertThat(runner.run("ten_a", jobId)).contains(wait);
            }
            work = () -> JobHandler.Outcome.MORE;
            assertThat(runner.run("ten_a", jobId)).contains(Duration.ZERO);
        }
    }

    /** One that has to wait for what is not its own fault looks less and less often, and never fails for it. */
    @Test
    void aJobThatCanDoNothingNowWaits() throws SQLException {
        String jobId = jobs.start(CALLER, "test");
        work = () -> JobHandler.Outcome.LATER;
        for (int look = 0; look < 8; look++) {
            assertThat(runner.run("ten_a", jobId)).contains(Duration.ofMinutes(1));
        }
        change("created_at = now() - interval '10 minutes'");
        assertThat(runner.run("ten_a", jobId)).hasValueSatisfying(wait -> assertThat(wait).isBetween(Duration.ofMinutes(10), Duration.ofMinutes(11)));
        change("created_at = now() - interval '20 days'");
        assertThat(runner.run("ten_a", jobId)).contains(Duration.ofHours(1));

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT status || ' ' || failures FROM engine.jobs_jobs")).containsExactly("queued 0");
    }

    /** One that waits for its turn looks soon, however old it is, as a turn is short. */
    @Test
    void aJobThatWaitsForItsTurnLooksSoon() throws SQLException {
        String jobId = jobs.start(CALLER, "test");
        work = () -> JobHandler.Outcome.BUSY;
        for (int look = 0; look < 8; look++) {
            assertThat(runner.run("ten_a", jobId)).contains(Duration.ofSeconds(10));
        }
        change("created_at = now() - interval '20 days'");
        assertThat(runner.run("ten_a", jobId)).contains(Duration.ofMinutes(1));

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT status || ' ' || failures FROM engine.jobs_jobs")).containsExactly("queued 0");
    }

    /**
     * A worker of the version before does not know a new type, while both run or once the new one was taken back. The job
     * waits for one that does, however often this one looks.
     */
    @Test
    void aJobThatThisVersionDoesNotKnowWaits() throws SQLException {
        String jobId = jobs.start(CALLER, "new");
        for (int look = 0; look < 8; look++) {
            assertThat(runner.run("ten_a", jobId)).contains(Duration.ofMinutes(1));
        }
        assertThat(runs).isZero();
        change("type = 'test'");

        assertThat(runner.run("ten_a", jobId)).isEmpty();
        assertThat(job(jobId).status()).isEqualTo(Status.SUCCEEDED);
    }

    /** Jobs that wait for a model do not put the tenant's new documents behind those of all others. */
    @Test
    void onlyJobsOfItsOwnTypeComeBeforeAJob() {
        for (int i = 0; i < 3; i++) {
            jobs.start(CALLER, "waiting");
        }
        jobs.start(CALLER, "test");
        jobs.start(CALLER, "test");

        assertThat(aheads).containsExactly(0, 1, 2, 0, 1);
    }

    /** What a run logs, and the calls of models it makes, name the job where a request's name the request. */
    @Test
    void aRunIsNamedInTheLogContext() {
        String jobId = jobs.start(CALLER, "test");
        List<String> names = new ArrayList<>();
        work = () -> {
            names.add(MDC.get(LogContext.REQUEST_ID));
            return JobHandler.Outcome.DONE;
        };

        runner.run("ten_a", jobId);

        assertThat(names).containsExactly(jobId);
        assertThat(MDC.get(LogContext.REQUEST_ID)).isNull();
    }

    /** One that is canceled runs no more, and one that has ended is not canceled, nor is another application's. */
    @Test
    void aJobIsCanceled() {
        String jobId = jobs.start(CALLER, "test");
        jobs.cancel(SAME_TENANT, jobId);
        jobs.cancel(OTHER_TENANT, jobId);
        assertThat(job(jobId).status()).isEqualTo(Status.QUEUED);

        jobs.cancel(CALLER, jobId);
        assertThat(job(jobId)).returns(Status.CANCELED, Jobs.Job::status).returns(null, Jobs.Job::errorCode);
        assertThat(runner.run("ten_a", jobId)).isEmpty();
        assertThat(runs).isZero();

        String done = jobs.start(CALLER, "test");
        runner.run("ten_a", done);
        jobs.cancel(CALLER, done);
        assertThat(job(done).status()).isEqualTo(Status.SUCCEEDED);
    }

    /** A worker that went silent and comes back says nothing about a job that another has begun meanwhile. */
    @Test
    void onlyTheLatestRunEndsAJob() {
        String jobId = jobs.start(CALLER, "test");
        work = () -> {
            work = () -> {
                throw new IllegalStateException("the later run fails");
            };
            runner.run("ten_a", jobId);
            return JobHandler.Outcome.DONE;
        };

        Optional<Duration> early = runner.run("ten_a", jobId);

        assertThat(early).as("the job stays, should the later run never say how it ended").isPresent();
        assertThat(runs).isEqualTo(2);
        assertThat(job(jobId).status()).as("the later run is to be tried again").isEqualTo(Status.QUEUED);
    }

    /** A job can be read for 30 days. New ones take the tenant's old ones away, a few at a time, and nobody else's. */
    @Test
    void oldJobsGo() throws SQLException {
        String old = jobs.start(CALLER, "test");
        String others = jobs.start(OTHER_TENANT, "test");
        change("created_at = now() - interval '31 days', status = 'succeeded', finished_at = now() - interval '31 days'");
        assertThat(jobs.find(CALLER, old)).isEmpty();

        String recent = jobs.start(CALLER, "test");

        assertThat(TestDatabase.firstColumn(DATABASE, "SELECT job_id FROM engine.jobs_jobs")).containsExactlyInAnyOrder(others, recent);
    }

    /** One that still waits, as for a budget that was spent on the first of a month of 31 days, is not forgotten. */
    @Test
    void anOldJobThatHasNotEndedStays() throws SQLException {
        String waiting = jobs.start(CALLER, "test");
        change("created_at = now() - interval '31 days'");

        jobs.start(CALLER, "test");

        assertThat(runner.run("ten_a", waiting)).isEmpty();
        assertThat(runs).isEqualTo(1);
    }
}
