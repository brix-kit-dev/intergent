-- Point 20, blueprint 11.3: what the worker is to run, and when. It is db-scheduler's table, with the columns its
-- documentation gives for PostgreSQL. A system table (blueprint 7.6): the scheduler reads it with no tenant, so it holds
-- the names of tasks and, later, the IDs of a tenant and of a job, and never anything of a tenant's content.
CREATE TABLE jobs_scheduled_tasks (
    task_name            text NOT NULL,
    task_instance        text NOT NULL,
    task_data            bytea,
    execution_time       timestamptz NOT NULL,
    picked               boolean NOT NULL,
    picked_by            text,
    last_success         timestamptz,
    last_failure         timestamptz,
    consecutive_failures integer,
    last_heartbeat       timestamptz,
    version              bigint NOT NULL,
    priority             integer,
    PRIMARY KEY (task_name, task_instance)
);

-- What is due, and which worker went silent.
CREATE INDEX jobs_scheduled_tasks_by_time ON jobs_scheduled_tasks (execution_time);
CREATE INDEX jobs_scheduled_tasks_by_heartbeat ON jobs_scheduled_tasks (last_heartbeat);

GRANT SELECT, INSERT, UPDATE, DELETE ON jobs_scheduled_tasks TO engine_app;
