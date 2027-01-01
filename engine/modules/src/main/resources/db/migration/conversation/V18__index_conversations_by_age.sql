-- Point 156: the worker goes through a tenant's conversations from the oldest on, and stops at those too young to go.
CREATE INDEX CONCURRENTLY conversation_conversations_by_age ON conversation_conversations (tenant_id, created_at, conversation_id);
