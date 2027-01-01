-- The rows that were there before V16 were all checked by the foreign keys that V16 replaced in the same statement, so this only
-- says so. With row_security off, as migrate has it, the check of a foreign key fails on tables that hold their owner to their
-- policies too. With it on, and no tenant, it finds no row to read, and so holds no one up either.
SET LOCAL row_security = on;
ALTER TABLE conversation_messages VALIDATE CONSTRAINT conversation_messages_tenant_id_conversation_id_fkey;
ALTER TABLE conversation_events VALIDATE CONSTRAINT conversation_events_tenant_id_message_id_fkey;
ALTER TABLE conversation_cancel_requests VALIDATE CONSTRAINT conversation_cancel_requests_tenant_id_message_id_fkey;
ALTER TABLE conversation_answer_leases VALIDATE CONSTRAINT conversation_answer_leases_tenant_id_message_id_fkey;
