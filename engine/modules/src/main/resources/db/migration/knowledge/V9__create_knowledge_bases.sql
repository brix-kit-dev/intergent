-- Point 158-2, ADR-0007 rule 5: documents are in knowledge bases, which an application names by IDs of its own. Each has one
-- called default from the start; its row comes when it is first needed. As V5 says, no engine is deployed yet: these scripts
-- need not leave one of the version before working beside them, and the tables they lock hold what a developer pushed.
CREATE TABLE knowledge_bases (
    knowledge_base_id text COLLATE "C" PRIMARY KEY,
    tenant_id         text COLLATE "C" NOT NULL,
    application_id    text COLLATE "C" NOT NULL,
    external_id       text COLLATE "C" NOT NULL
        CHECK (external_id ~ '^[A-Za-z0-9._:-]{1,200}$' AND external_id NOT IN ('.', '..')),
    name              text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 100),
    created_at        timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, application_id, external_id),
    -- For the documents to refer to, so that none is in a knowledge base of another application.
    UNIQUE (tenant_id, application_id, knowledge_base_id)
);

ALTER TABLE knowledge_bases ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_bases
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE ON knowledge_bases TO engine_app;

-- Lifted for V10 and V11, as row-level security holds back the owner too while it is forced. V11 forces it, here and above.
ALTER TABLE knowledge_documents NO FORCE ROW LEVEL SECURITY, ADD COLUMN knowledge_base_id text COLLATE "C";
ALTER TABLE knowledge_document_versions NO FORCE ROW LEVEL SECURITY;
