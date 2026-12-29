-- Point 147: how many jobs a tenant has under way decides the turn of its next, and is counted each time it starts one.
CREATE INDEX CONCURRENTLY jobs_jobs_under_way ON jobs_jobs (tenant_id) WHERE finished_at IS NULL;
