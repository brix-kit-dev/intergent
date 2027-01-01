-- Point 164, ADR-0007 rule 9: who answers an application's end users, by IDs of the host's own. Each application has one called
-- default from the start: its row comes when the host first reads or sets it, and until then it is as Assistants says.
CREATE TABLE conversation_assistants (
    tenant_id      text COLLATE "C" NOT NULL,
    application_id text COLLATE "C" NOT NULL,
    external_id    text COLLATE "C" NOT NULL
        CHECK (external_id ~ '^[A-Za-z0-9._:-]{1,200}$' AND external_id NOT IN ('.', '..')),
    -- The host's IDs of the knowledge bases that it answers from. They belong to another module, so nothing here refers to them
    -- (A-4), and one that is gone counts as empty.
    bases          text[] NOT NULL CHECK (cardinality(bases) BETWEEN 1 AND 10 AND array_position(bases, NULL) IS NULL),
    -- Which of their documents, by their attributes, as StoredFilter writes it. Empty is all.
    filter         text[] NOT NULL CHECK (array_position(filter, NULL) IS NULL),
    -- Whom it is for: public, user: and the host's ID of a user, or group: and its ID of a group.
    acl            text[] NOT NULL CHECK (cardinality(acl) BETWEEN 1 AND 100 AND array_position(acl, NULL) IS NULL),
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, application_id, external_id)
);

ALTER TABLE conversation_assistants ENABLE ROW LEVEL SECURITY;
ALTER TABLE conversation_assistants FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON conversation_assistants
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON conversation_assistants TO engine_app;

-- Who answers in a conversation, by the host's ID. So one that is removed and made again goes on with its conversations.
ALTER TABLE conversation_conversations ADD COLUMN assistant text COLLATE "C" NOT NULL DEFAULT 'default';
