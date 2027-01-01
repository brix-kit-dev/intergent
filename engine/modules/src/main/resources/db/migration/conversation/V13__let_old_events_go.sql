-- Point 155: the events of an answer are kept for three days after it has ended (ADR-0006), and then the worker removes them,
-- all of an answer's at once. The message keeps the whole result. So engine_app may delete them, and only then: as in V9, this
-- trigger refuses every other delete it asks for, but for the deltas that message.blocked voids. The three days stand in
-- DatabaseMessages too. They are written in hours, as a day is an hour longer where the clocks change.
CREATE OR REPLACE FUNCTION conversation_refuse_event_delete() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = engine, pg_temp
AS $$
BEGIN
    IF current_user = 'engine_app' AND NOT EXISTS (
            SELECT FROM conversation_messages
            WHERE tenant_id = OLD.tenant_id AND message_id = OLD.message_id AND completed_at <= now() - interval '72 hours')
        AND (OLD.type <> 'message.delta' OR NOT EXISTS (
            SELECT FROM conversation_events
            WHERE tenant_id = OLD.tenant_id AND message_id = OLD.message_id AND type = 'message.blocked')) THEN
        RAISE EXCEPTION 'Events are only added, so event % of message % cannot be deleted yet; only message.blocked voids deltas',
            OLD.seq, OLD.message_id;
    END IF;
    RETURN OLD;
END
$$;
