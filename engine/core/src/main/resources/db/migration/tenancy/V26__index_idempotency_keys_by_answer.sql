-- Point 156: before a conversation goes, the worker asks whether a key still names an answer in it.
CREATE INDEX CONCURRENTLY tenancy_idempotency_keys_by_answer ON tenancy_idempotency_keys (tenant_id, streamed_message_id)
    WHERE streamed_message_id IS NOT NULL;
