-- Reads the rows that were there before V10, without holding up those who write meanwhile.
ALTER TABLE conversation_events VALIDATE CONSTRAINT conversation_events_type_check;
ALTER TABLE conversation_events VALIDATE CONSTRAINT conversation_events_citation;
ALTER TABLE conversation_messages VALIDATE CONSTRAINT conversation_messages_citations;
