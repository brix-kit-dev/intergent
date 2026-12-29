package aie.core.jobs.internal;

import aie.core.Ids;
import aie.core.jobs.api.Jobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.ports.DatabasePort;
import aie.ports.JobPort;
import aie.ports.Row;
import java.util.Locale;
import java.util.Optional;

/** {@link Jobs} on the database. A job's row is there before a worker can run it. */
public final class DatabaseJobs implements Jobs {

    private static final String ADD = """
            INSERT INTO jobs_jobs (job_id, tenant_id, application_id, type) VALUES (?, ?, ?, ?)
            """;
    /** Each new job takes a few of the tenant's old ones away, so that they grow no more in number and nothing need look for them. */
    private static final String REMOVE_OLD = """
            DELETE FROM jobs_jobs WHERE job_id IN (
                SELECT job_id FROM jobs_jobs WHERE tenant_id = ? AND created_at < now() - make_interval(days => ?)
                ORDER BY created_at LIMIT 10 FOR UPDATE SKIP LOCKED)
            """;
    private static final String CANCEL = """
            UPDATE jobs_jobs SET status = 'canceled', finished_at = now()
            WHERE application_id = ? AND job_id = ? AND finished_at IS NULL
            """;
    private static final String FIND = """
            SELECT job_id, type, status, created_at, finished_at, error_code FROM jobs_jobs
            WHERE application_id = ? AND job_id = ? AND created_at >= now() - make_interval(days => ?)
            """;

    private final DatabasePort database;
    private final JobPort workers;

    public DatabaseJobs(DatabasePort database, JobPort workers) {
        this.database = database;
        this.workers = workers;
    }

    @Override
    public String start(Owner caller, String type) {
        String jobId = Ids.next("job");
        database.inTenantTx(caller.tenantId(), tx -> {
            tx.update(REMOVE_OLD, caller.tenantId(), KEPT_DAYS);
            return tx.update(ADD, jobId, caller.tenantId(), caller.applicationId(), type);
        });
        workers.schedule(caller.tenantId(), jobId);
        return jobId;
    }

    /** The next time a worker looks at it, it finds the job ended and forgets it. */
    @Override
    public void cancel(Owner caller, String jobId) {
        database.inTenantTx(caller.tenantId(), tx -> tx.update(CANCEL, caller.applicationId(), jobId));
    }

    @Override
    public Optional<Job> find(Owner caller, String jobId) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(FIND, DatabaseJobs::job, caller.applicationId(), jobId, KEPT_DAYS))
                .stream().findFirst();
    }

    private static Job job(Row row) {
        return new Job(row.string("job_id"), row.string("type"), Status.valueOf(row.string("status").toUpperCase(Locale.ROOT)),
                row.time("created_at"), row.time("finished_at"), row.string("error_code"));
    }
}
