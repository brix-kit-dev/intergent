package aie.core.jobs.internal;

import aie.core.jobs.api.JobHandler;
import aie.core.jobs.api.JobHandler.Outcome;
import aie.core.jobs.api.Jobs.Status;
import aie.ports.DatabasePort;
import aie.ports.JobPort;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the jobs handed to a worker, and keeps how each stands. A job that fails is tried again after a longer and longer
 * wait, and at last ends as failed. Of two runs at once, after a worker went silent, only the later one says how it ended.
 */
public final class JobRunner implements JobPort.Runner {

    /** The waits after the first failure, the second, and so on. The one after the last ends the job. */
    private static final List<Duration> WAITS =
            List.of(Duration.ofSeconds(10), Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15));
    /**
     * How long a job waits for what it is about, which is written moments after the job started. It is long, as whoever
     * writes it may stand still in between, and a job that ends too soon leaves something behind that nobody does.
     */
    private static final Duration MISSING_FOR = Duration.ofMinutes(10);
    /** A job looks for it again after as long as it has been there, so soon at first, within these. */
    private static final Duration LOOK_SOONEST = Duration.ofSeconds(1);
    private static final Duration LOOK_LATEST = Duration.ofMinutes(1);
    /** When to look at a job again that this run may not end, as another run has begun it or has ended it. */
    private static final Duration AFTER_ANOTHER = Duration.ofMinutes(1);
    private static final String INTERNAL_ERROR = "internal_error";

    private static final Logger LOG = LoggerFactory.getLogger(JobRunner.class);

    private static final String BEGIN = """
            UPDATE jobs_jobs SET status = 'running', attempts = attempts + 1, failures = failures + 1
            WHERE job_id = ? AND finished_at IS NULL
            RETURNING type, attempts, failures, floor(extract(epoch FROM now() - created_at))::bigint AS age
            """;
    private static final String WAIT = """
            UPDATE jobs_jobs SET status = 'queued' WHERE job_id = ? AND attempts = ? AND finished_at IS NULL
            """;
    /** Nothing was wrong with this run. */
    private static final String LOOK = """
            UPDATE jobs_jobs SET status = 'queued', failures = failures - 1
            WHERE job_id = ? AND attempts = ? AND finished_at IS NULL
            """;
    private static final String END = """
            UPDATE jobs_jobs SET status = ?, error_code = ?, finished_at = now()
            WHERE job_id = ? AND attempts = ? AND finished_at IS NULL
            """;

    private final DatabasePort database;
    private final Map<String, JobHandler> handlers;

    public JobRunner(DatabasePort database, List<JobHandler> handlers) {
        this.database = database;
        this.handlers = handlers.stream().collect(Collectors.toUnmodifiableMap(JobHandler::type, Function.identity()));
    }

    @Override
    public Optional<Duration> run(String tenantId, String jobId) {
        Optional<Begun> begun = database.inTenantTx(tenantId, tx -> tx.query(BEGIN, row -> new Begun(row.string("type"),
                row.number("attempts"), Math.toIntExact(row.number("failures")), Duration.ofSeconds(row.number("age"))), jobId))
                .stream().findFirst();
        if (begun.isEmpty()) {
            return Optional.empty();
        }
        long attempt = begun.get().attempt();
        int failures = begun.get().failures();
        if (failures > WAITS.size() + 1) {
            // Its last run never came to an end, as when it brought its worker down.
            LOG.error("Job {} of {} ends as failed: its run {} never ended", jobId, tenantId, attempt - 1);
            return end(tenantId, jobId, attempt, Status.FAILED);
        }
        Outcome outcome;
        try {
            outcome = handler(begun.get().type()).run(tenantId, jobId);
        } catch (RuntimeException e) {
            return failed(tenantId, jobId, attempt, failures, e);
        }
        if (outcome == Outcome.DONE) {
            return end(tenantId, jobId, attempt, Status.SUCCEEDED);
        }
        Duration age = begun.get().age();
        if (age.compareTo(MISSING_FOR) >= 0) {
            return end(tenantId, jobId, attempt, Status.CANCELED);
        }
        Duration wait = age.compareTo(LOOK_SOONEST) < 0 ? LOOK_SOONEST : age.compareTo(LOOK_LATEST) > 0 ? LOOK_LATEST : age;
        return again(LOOK, tenantId, jobId, attempt, wait);
    }

    private Optional<Duration> failed(String tenantId, String jobId, long attempt, int failures, RuntimeException e) {
        if (failures > WAITS.size()) {
            LOG.error("Job {} of {} ends as failed: {} runs failed", jobId, tenantId, failures, e);
            return end(tenantId, jobId, attempt, Status.FAILED);
        }
        Duration wait = WAITS.get(failures - 1);
        LOG.warn("Job {} of {} failed in run {}, and runs again in {} s", jobId, tenantId, attempt, wait.toSeconds(), e);
        return again(WAIT, tenantId, jobId, attempt, wait);
    }

    private JobHandler handler(String type) {
        JobHandler handler = handlers.get(type);
        if (handler == null) {
            throw new IllegalStateException("Nothing here does jobs of the type " + type);
        }
        return handler;
    }

    private Optional<Duration> again(String how, String tenantId, String jobId, long attempt, Duration wait) {
        database.inTenantTx(tenantId, tx -> tx.update(how, jobId, attempt));
        return Optional.of(wait);
    }

    /** A run that is not the latest leaves the end to that one, and the job stays, in case that one never says. */
    private Optional<Duration> end(String tenantId, String jobId, long attempt, Status status) {
        boolean ended = database.inTenantTx(tenantId, tx -> tx.update(END, status.name().toLowerCase(Locale.ROOT),
                status == Status.FAILED ? INTERNAL_ERROR : null, jobId, attempt)) == 1;
        return ended ? Optional.empty() : Optional.of(AFTER_ANOTHER);
    }

    /**
     * @param attempt which run this is, from 1
     * @param failures how many runs failed, this one counted as if it had
     * @param age how long ago the job started
     */
    private record Begun(String type, long attempt, int failures, Duration age) {
    }
}
