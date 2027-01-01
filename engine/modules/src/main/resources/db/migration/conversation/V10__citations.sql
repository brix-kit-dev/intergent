-- Point 152: the documents that an answer rests on. Each is a message.citation event right before message.completed, written in
-- the same transaction, and the answer keeps them all, as it keeps its text, for when its event log is gone.

ALTER TABLE conversation_events ADD COLUMN citation jsonb;
ALTER TABLE conversation_events
    DROP CONSTRAINT conversation_events_type_check,
    ADD CONSTRAINT conversation_events_type_check CHECK (type IN (
        'message.started', 'message.delta', 'message.citation', 'message.completed', 'message.blocked', 'message.cancelled',
        'error')) NOT VALID;
-- A citation names its document by the host's ID, and the others carry none.
ALTER TABLE conversation_events ADD CONSTRAINT conversation_events_citation CHECK (CASE type
    WHEN 'message.citation' THEN coalesce(citation->>'external_id', '') <> ''
    ELSE citation IS NULL END) NOT VALID;

ALTER TABLE conversation_messages ADD COLUMN citations jsonb;
ALTER TABLE conversation_messages ADD CONSTRAINT conversation_messages_citations CHECK (citations IS NULL
    OR (role = 'assistant' AND status = 'completed' AND jsonb_typeof(citations) = 'array')) NOT VALID;

-- As in V9, and message.completed gives the answer its citations.
CREATE OR REPLACE FUNCTION conversation_end_answer() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = engine, pg_temp
AS $$
BEGIN
    IF NEW.type IN ('message.completed', 'message.cancelled', 'error') THEN
        UPDATE conversation_messages
        SET status = CASE NEW.type
                WHEN 'message.completed' THEN 'completed'
                WHEN 'message.cancelled' THEN 'cancelled'
                ELSE 'failed' END,
            text = coalesce((
                SELECT string_agg(e.text, '' ORDER BY e.seq) FROM conversation_events e
                WHERE e.tenant_id = NEW.tenant_id AND e.message_id = NEW.message_id AND e.type = 'message.delta'), ''),
            input_tokens = NEW.input_tokens,
            output_tokens = NEW.output_tokens,
            code = NEW.code,
            citations = CASE NEW.type WHEN 'message.completed' THEN (
                SELECT jsonb_agg(e.citation ORDER BY e.seq) FROM conversation_events e
                WHERE e.tenant_id = NEW.tenant_id AND e.message_id = NEW.message_id AND e.type = 'message.citation') END,
            completed_at = now()
        WHERE tenant_id = NEW.tenant_id AND message_id = NEW.message_id;
    ELSIF NEW.type = 'message.blocked' THEN
        UPDATE conversation_messages
        SET status = 'blocked',
            text = '',
            input_tokens = NEW.input_tokens,
            output_tokens = NEW.output_tokens,
            code = NEW.code,
            completed_at = now()
        WHERE tenant_id = NEW.tenant_id AND message_id = NEW.message_id;
        DELETE FROM conversation_events
        WHERE tenant_id = NEW.tenant_id AND message_id = NEW.message_id AND type = 'message.delta';
    END IF;
    RETURN NULL;
END
$$;
