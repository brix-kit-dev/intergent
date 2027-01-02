package aie.adapters.storepg;

import aie.ports.DatabasePort;
import aie.ports.JobPort;

/** Hands jobs to the workers through the table that their {@link PgScheduler} looks into. */
public final class PgJobs implements JobPort {

    /** A row as db-scheduler itself adds one. Its workers take the highest priority first. */
    private static final String ADD = """
            INSERT INTO %s (task_name, task_instance, execution_time, picked, version, priority) VALUES (?, ?, now(), false, 1, ?)
            ON CONFLICT (task_name, task_instance) DO NOTHING
            """.formatted(PgScheduler.TABLE);

    private final DatabasePort database;

    public PgJobs(DatabasePort database) {
        this.database = database;
    }

    /** The table belongs to no tenant, and holds no more than the two IDs (blueprint 7.6). The job is still the tenant's to add. */
    @Override
    public void schedule(String tenantId, String jobId, int ahead, Line line) {
        database.inTenantTx(tenantId, tx -> tx.update(ADD, PgScheduler.task(line), tenantId + PgScheduler.AFTER_TENANT + jobId, -ahead));
    }
}
