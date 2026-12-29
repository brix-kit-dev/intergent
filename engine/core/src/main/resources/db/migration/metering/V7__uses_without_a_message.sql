-- Point 148: a call that makes vectors, as when a document is taken in, writes no message. The engine only writes this
-- column, and reads it nowhere.
-- squawk-ignore ban-drop-not-null
ALTER TABLE metering_usage ALTER COLUMN message_id DROP NOT NULL;
-- squawk-ignore ban-drop-not-null
ALTER TABLE metering_open_calls ALTER COLUMN message_id DROP NOT NULL;
