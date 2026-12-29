-- Point 147: the workers take the highest priority first, and PostgreSQL puts a row without one before all others. An api of
-- the version before adds a job without one, so it gets that of a tenant's first job.
ALTER TABLE jobs_scheduled_tasks ALTER COLUMN priority SET DEFAULT 0;
