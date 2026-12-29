-- Point 147: the workers take what is due by its priority, and what has waited longest among equals. Without this index
-- they would sort all that is due each time.
CREATE INDEX CONCURRENTLY jobs_scheduled_tasks_by_priority ON jobs_scheduled_tasks (priority DESC, execution_time);
