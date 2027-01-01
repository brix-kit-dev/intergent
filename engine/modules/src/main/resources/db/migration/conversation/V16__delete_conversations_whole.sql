-- Point 156: a conversation goes with all that is in it. The database does that by these foreign keys, as the owner of the tables,
-- so engine_app still cannot delete a message, a request to cancel or a lease by itself. The next script checks the old rows.
ALTER TABLE conversation_messages
    DROP CONSTRAINT conversation_messages_tenant_id_conversation_id_fkey,
    ADD CONSTRAINT conversation_messages_tenant_id_conversation_id_fkey FOREIGN KEY (tenant_id, conversation_id)
        REFERENCES conversation_conversations (tenant_id, conversation_id) ON DELETE CASCADE NOT VALID;
ALTER TABLE conversation_events
    DROP CONSTRAINT conversation_events_tenant_id_message_id_fkey,
    ADD CONSTRAINT conversation_events_tenant_id_message_id_fkey FOREIGN KEY (tenant_id, message_id)
        REFERENCES conversation_messages (tenant_id, message_id) ON DELETE CASCADE NOT VALID;
ALTER TABLE conversation_cancel_requests
    DROP CONSTRAINT conversation_cancel_requests_tenant_id_message_id_fkey,
    ADD CONSTRAINT conversation_cancel_requests_tenant_id_message_id_fkey FOREIGN KEY (tenant_id, message_id)
        REFERENCES conversation_messages (tenant_id, message_id) ON DELETE CASCADE NOT VALID;
ALTER TABLE conversation_answer_leases
    DROP CONSTRAINT conversation_answer_leases_tenant_id_message_id_fkey,
    ADD CONSTRAINT conversation_answer_leases_tenant_id_message_id_fkey FOREIGN KEY (tenant_id, message_id)
        REFERENCES conversation_messages (tenant_id, message_id) ON DELETE CASCADE NOT VALID;
