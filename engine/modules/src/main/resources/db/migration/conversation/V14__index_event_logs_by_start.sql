-- Point 155: the worker finds the oldest event logs by their first events, one for each answer that still has its log, and
-- reads none of the others.
CREATE INDEX CONCURRENTLY conversation_events_starts ON conversation_events (tenant_id, created_at) WHERE seq = 1;
