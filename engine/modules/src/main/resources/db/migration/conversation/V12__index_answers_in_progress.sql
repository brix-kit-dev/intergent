-- Point 154: the worker looks every minute for answers that nobody writes any more. Few answers are in progress at a time,
-- and this index holds no others, however many messages there are.
CREATE INDEX CONCURRENTLY conversation_messages_in_progress ON conversation_messages (tenant_id) WHERE status = 'in_progress';
