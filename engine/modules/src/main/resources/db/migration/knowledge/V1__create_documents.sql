-- Point 144, blueprint 11.1: the documents that hosts push, by the host's own ID. A document has the version pushed last,
-- and the version that searches find, which stays the one before until the newer one is taken in.
CREATE TABLE knowledge_documents (
    document_id        text PRIMARY KEY,
    tenant_id          text NOT NULL,
    application_id     text NOT NULL,
    external_id        text NOT NULL CHECK (external_id ~ '^[A-Za-z0-9._:-]{1,200}$' AND external_id NOT IN ('.', '..')),
    version            integer NOT NULL CHECK (version >= 1),
    searchable_version integer CHECK (searchable_version <= version),
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, application_id, external_id),
    UNIQUE (tenant_id, document_id)
);

ALTER TABLE knowledge_documents ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_documents FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_documents
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON knowledge_documents TO engine_app;

-- The original text and what the host said of it. Of each document there are two at most: the one searches find, and the
-- one pushed last. The job belongs to another module, so it has no foreign key.
CREATE TABLE knowledge_document_versions (
    tenant_id    text NOT NULL,
    document_id  text NOT NULL,
    version      integer NOT NULL,
    job_id       text NOT NULL,
    title        text NOT NULL,
    url          text,
    locale       text,
    data_class   text NOT NULL CHECK (data_class IN ('public', 'internal', 'personal', 'sensitive')),
    acl          text[] NOT NULL CHECK (cardinality(acl) >= 1),
    content      text NOT NULL,
    -- Of all that the host pushed, so that the same push again is known without reading the text.
    content_hash text NOT NULL CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, document_id, version),
    UNIQUE (tenant_id, job_id),
    FOREIGN KEY (tenant_id, document_id) REFERENCES knowledge_documents (tenant_id, document_id) ON DELETE CASCADE
);

ALTER TABLE knowledge_document_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_document_versions FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_document_versions
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON knowledge_document_versions TO engine_app;

-- The pieces of the version that searches find, in their order.
CREATE TABLE knowledge_chunks (
    tenant_id   text NOT NULL,
    document_id text NOT NULL,
    version     integer NOT NULL,
    position    integer NOT NULL CHECK (position >= 1),
    content     text NOT NULL,
    PRIMARY KEY (tenant_id, document_id, version, position),
    FOREIGN KEY (tenant_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, document_id, version) ON DELETE CASCADE
);

ALTER TABLE knowledge_chunks ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_chunks FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_chunks
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON knowledge_chunks TO engine_app;
