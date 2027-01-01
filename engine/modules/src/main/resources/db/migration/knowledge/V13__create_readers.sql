-- Point 159, ADR-0007 rules 1 and 2, docs/verification/V-8.md: who may see a document, a row for each entry of its acl, by
-- which searches narrow what they go through. There are rows of the version that searches find, and of no other. So who may
-- see a document is in one place, and is not said again with each of its pieces. As V5 says, no engine is deployed yet.
CREATE TABLE knowledge_readers (
    tenant_id         text COLLATE "C" NOT NULL,
    application_id    text COLLATE "C" NOT NULL,
    knowledge_base_id text COLLATE "C" NOT NULL,
    -- public, user: and the host's ID of a user, or group: and its ID of a group.
    reader            text COLLATE "C" NOT NULL CHECK (reader <> ''),
    document_id       text COLLATE "C" NOT NULL,
    version           integer NOT NULL,
    data_class        text NOT NULL CHECK (data_class IN ('public', 'internal', 'personal', 'sensitive')),
    PRIMARY KEY (document_id, version, reader),
    FOREIGN KEY (tenant_id, application_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, application_id, document_id, version) ON DELETE CASCADE
);

-- For a search, which reads what one reader may see in one knowledge base from here alone. It does not start with the tenant,
-- or PostgreSQL would go through all rows of an application here to find those of one version, when it has counted nothing.
CREATE INDEX knowledge_readers_by_reader ON knowledge_readers (knowledge_base_id, reader)
    INCLUDE (tenant_id, application_id, document_id, version, data_class);

ALTER TABLE knowledge_readers ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_readers
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT ON knowledge_readers TO engine_app;

-- Lifted for V14, as row-level security holds back the owner too while it is forced. V15 forces it, here and above.
ALTER TABLE knowledge_documents NO FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_document_versions NO FORCE ROW LEVEL SECURITY;
