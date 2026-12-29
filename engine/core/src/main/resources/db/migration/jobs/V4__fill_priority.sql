-- Point 147: the rows from before V3. The workers' own tasks have 90, as db-scheduler gives them.
UPDATE jobs_scheduled_tasks SET priority = CASE WHEN task_name = 'job' THEN 0 ELSE 90 END WHERE priority IS NULL;
