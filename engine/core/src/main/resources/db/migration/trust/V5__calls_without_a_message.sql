-- Point 148: a call that makes vectors, as when a document is taken in, is for no end user and no conversation, writes no
-- message and has no prompt. A job's calls have the job's ID as their request_id. An admin of the version before shows what
-- is missing as null, as it does a blocked input's message.
-- squawk-ignore ban-drop-not-null
ALTER TABLE trust_audit_records ALTER COLUMN end_user_id DROP NOT NULL;
-- squawk-ignore ban-drop-not-null
ALTER TABLE trust_audit_records ALTER COLUMN conv_id DROP NOT NULL;

-- As before, but that a call has a message and a prompt, or neither. What no conversation asked for names its job or its
-- request, so that it is known what it was for. The rows from before hold to both rules, as each has an end user and a
-- conversation.
ALTER TABLE trust_audit_records
    DROP CONSTRAINT trust_audit_records_fit_the_event,
    ADD CONSTRAINT trust_audit_records_fit_the_event CHECK (
        CASE event
            WHEN 'input_blocked' THEN message_id IS NULL AND data_class IS NULL AND model IS NULL AND prompt IS NULL
                AND rule IS NOT NULL
            ELSE data_class IS NOT NULL AND model IS NOT NULL AND (message_id IS NULL) = (prompt IS NULL)
                AND (rule IS NOT NULL) = (event = 'output_blocked')
        END) NOT VALID,
    ADD CONSTRAINT trust_audit_records_name_who_asked CHECK (
        (end_user_id IS NULL) = (conv_id IS NULL)
            AND (conv_id IS NOT NULL OR (message_id IS NULL AND request_id IS NOT NULL))) NOT VALID;
