package aie.core.jobs.internal;

import aie.core.LogContext;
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
import org.slf4j.MDC;

/**
 * Runs the jobs handed to a worker, and keeps how each stands. A job that fails is tried again after a longer and longer
 * wait, and at last ends as failed, or at once when it says that it cannot be done. Of two runs at once, after a worker went
 * silent, only the later one says how it ended.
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
    /** A job that can do nothing now runs again after as long as it has been there, within these. */
    private static final Duration LATER_SOONEST = Duration.ofMinutes(1);
    private static final Duration LATER_LATEST = Duration.ofHours(1);
    /** One that waits for its turn does so too, but never long, or its turn would pass while nothing is under way. */
    private static final Duration TURN_SOONEST = Duration.ofSeconds(10);
    private static final Duration TURN_LATEST = Duration.ofMinutes(1);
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
    /** What went wrong before does not count any more, as the job gets on. */
    private static final String PART = """
            UPDATE jobs_jobs SET status = 'queued', failures = 0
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

    /** What the run logs, and what the calls of models it makes leave in the audit and the metering, names the job (point 148). */
    @Override
    public Optional<Duration> run(String tenantId, String jobId) {
        try (MDC.MDCCloseable named = MDC.putCloseable(LogContext.REQUEST_ID, jobId)) {
            return runNamed(tenantId, jobId);
        }
    }

    private Optional<Duration> runNamed(String tenantId, String jobId) {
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
            return end(tenantId, jobId, attempt, Status.FAILED, INTERNAL_ERROR);
        }
        Outcome outcome;
        try {
            JobHandler handler = handlers.get(begun.get().type());
            if (handler == null) {
                // A newer version started it, which runs as well or will again. This one leaves it to that.
                LOG.warn("Job {} of {} waits: nothing here does jobs of the type {}", jobId, tenantId, begun.get().type());
            }
            outcome = handler == null ? Outcome.LATER : handler.run(tenantId, jobId);
        } catch (JobHandler.Failed e) {
            LOG.info("Job {} of {} ends as failed: {}", jobId, tenantId, e.code());
            return end(tenantId, jobId, attempt, Status.FAILED, e.code());
        } catch (RuntimeException e) {
            return failed(tenantId, jobId, attempt, failures, e);
        }
        Duration age = begun.get().age();
        return switch (outcome) {
            case DONE -> end(tenantId, jobId, attempt, Status.SUCCEEDED, null);
            case MORE -> again(PART, tenantId, jobId, attempt, Duration.ZERO);
            case LATER -> again(LOOK, tenantId, jobId, attempt, within(LATER_SOONEST, age, LATER_LATEST));
            case BUSY -> again(LOOK, tenantId, jobId, attempt, within(TURN_SOONEST, age, TURN_LATEST));
            case MISSING -> age.compareTo(MISSING_FOR) >= 0
                    ? end(tenantId, jobId, attempt, Status.CANCELED, null)
                    : again(LOOK, tenantId, jobId, attempt, within(LOOK_SOONEST, age, LOOK_LATEST));
        };
    }

    private static Duration within(Duration least, Duration time, Duration most) {
        return time.compareTo(least) < 0 ? least : time.compareTo(most) > 0 ? most : time;
    }

    private Optional<Duration> failed(String tenantId, String jobId, long attempt, int failures, RuntimeException e) {
        if (failures > WAITS.size()) {
            LOG.error("Job {} of {} ends as failed: {} runs failed", jobId, tenantId, failures, e);
            return end(tenantId, jobId, attempt, Status.FAILED, INTERNAL_ERROR);
        }
        Duration wait = WAITS.get(failures - 1);
        LOG.warn("Job {} of {} failed in run {}, and runs again in {} s", jobId, tenantId, attempt, wait.toSeconds(), e);
        return again(WAIT, tenantId, jobId, attempt, wait);
    }

    private Optional<Duration> again(String how, String tenantId, String jobId, long attempt, Duration wait) {
        database.inTenantTx(tenantId, tx -> tx.update(how, jobId, attempt));
        return Optional.of(wait);
    }

    /**
     * A run that is not the latest leaves the end to that one, and the job stays, in case that one never says.
     *
     * @param errorCode why it failed, or null when it did not
     */
    private Optional<Duration> end(String tenantId, String jobId, long attempt, Status status, String errorCode) {
        boolean ended = database.inTenantTx(tenantId, tx -> tx.update(END, status.name().toLowerCase(Locale.ROOT),
                errorCode, jobId, attempt)) == 1;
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
