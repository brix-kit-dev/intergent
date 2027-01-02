-- Point 170, ADR-0007 rule 8: files that hosts upload, and then push as documents. The bytes are in the storage of files, under
-- the tenant's ID and the file's, and a row is there before them and after them, so that none is left that nothing knows of.
CREATE TABLE knowledge_files (
    file_id        text COLLATE "C" PRIMARY KEY,
    tenant_id      text NOT NULL,
    application_id text NOT NULL,
    name           text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 255),
    format         text NOT NULL CHECK (format IN ('text', 'html')),
    size           bigint NOT NULL CHECK (size BETWEEN 1 AND 52428800),
    content_hash   text NOT NULL CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    created_at     timestamptz NOT NULL DEFAULT now(),
    -- When the storage had it whole. Until then it is nobody's to use.
    stored_at      timestamptz,
    -- When it goes, unless a document has taken it by then.
    expires_at     timestamptz NOT NULL,
    -- When a document took it, whose versions name it. Once none does any more, it is of no use: nothing can take it again.
    taken_at       timestamptz,
    CHECK (taken_at IS NULL OR stored_at IS NOT NULL),
    UNIQUE (tenant_id, file_id)
);

-- For how much room an application's files take, and for the worker, which looks for those that are of no more use.
CREATE INDEX knowledge_files_application_idx ON knowledge_files (tenant_id, application_id) INCLUDE (size);

ALTER TABLE knowledge_files ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_files FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_files
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON knowledge_files TO engine_app;

-- A version has its text, or the file that holds it, which stays for as long as a version names it.
-- Only the engine reads it. A worker from before this fails on a file's job, and the job runs again a few times, for some 20
-- minutes. So the workers are upgraded first, as the README says: no host can send a file before the api is.
-- squawk-ignore ban-drop-not-null
ALTER TABLE knowledge_document_versions ALTER COLUMN content DROP NOT NULL, ADD COLUMN file_id text COLLATE "C";
ALTER TABLE knowledge_document_versions ADD CONSTRAINT knowledge_document_versions_text_or_file
    CHECK ((content IS NULL) <> (file_id IS NULL)) NOT VALID;
ALTER TABLE knowledge_document_versions ADD CONSTRAINT knowledge_document_versions_file_fkey
    FOREIGN KEY (tenant_id, file_id) REFERENCES knowledge_files (tenant_id, file_id) NOT VALID;
