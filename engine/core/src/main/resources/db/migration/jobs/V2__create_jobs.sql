-- Point 144, blueprint 11.3: the work that an application started and no request waits for, such as taking in a document.
-- GET /v1/jobs/{job_id} reads it. When a job runs next is not here but in jobs_scheduled_tasks.
CREATE TABLE jobs_jobs (
    job_id         text PRIMARY KEY,
    tenant_id      text NOT NULL,
    application_id text NOT NULL,
    type           text NOT NULL CHECK (type ~ '^[a-z][a-z0-9_]{0,63}$'),
    status         text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'running', 'succeeded', 'failed', 'canceled')),
    -- How often a worker has begun it. It tells its runs apart, as only the latest may say how the job stands.
    attempts       integer NOT NULL DEFAULT 0,
    -- How many of them failed. Each counts as it begins, so that a job that brings its worker down ends too, and is taken
    -- back when nothing was wrong.
    failures       integer NOT NULL DEFAULT 0,
    -- Why it failed, as a code of blueprint 6.10.
    error_code     text CHECK (error_code ~ '^[a-z][a-z0-9_]{0,63}$'),
    created_at     timestamptz NOT NULL DEFAULT now(),
    finished_at    timestamptz,
    CHECK ((status = 'failed') = (error_code IS NOT NULL)),
    CHECK ((status IN ('succeeded', 'failed', 'canceled')) = (finished_at IS NOT NULL))
);

-- A tenant's old jobs go as it starts new ones.
CREATE INDEX jobs_jobs_by_age ON jobs_jobs (tenant_id, created_at);

ALTER TABLE jobs_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE jobs_jobs FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON jobs_jobs
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON jobs_jobs TO engine_app;
