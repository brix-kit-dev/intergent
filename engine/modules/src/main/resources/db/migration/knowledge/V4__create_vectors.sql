-- Point 148, blueprint 8.8 and 11.2: the vectors of each piece, with the space they are in, which is the model that made
-- them and their length. PgVectors alone uses them. They are of the version and not of its pieces, and go with it. With each
-- is what a search is narrowed by. The administrator has added pgvector in the schema extensions (create-roles.sql).
CREATE TABLE knowledge_vectors (
    tenant_id      text NOT NULL,
    document_id    text NOT NULL,
    version        integer NOT NULL,
    space          text NOT NULL,
    position       integer NOT NULL CHECK (position >= 1),
    application_id text NOT NULL,
    data_class     text NOT NULL CHECK (data_class IN ('public', 'internal', 'personal', 'sensitive')),
    acl            text[] NOT NULL CHECK (cardinality(acl) >= 1),
    embedding      extensions.halfvec NOT NULL,
    PRIMARY KEY (tenant_id, document_id, version, space, position),
    FOREIGN KEY (tenant_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, document_id, version) ON DELETE CASCADE
)
-- A search reads every row of the application, so all of a row stays together, though a vector alone takes 2 KB. By default
-- PostgreSQL moves whole columns of such a row elsewhere, and a search takes ten times as long (docs/verification/V-5.md).
WITH (toast_tuple_target = 8160);

CREATE INDEX knowledge_vectors_by_application ON knowledge_vectors (tenant_id, application_id, space);

ALTER TABLE knowledge_vectors ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_vectors FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_vectors
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT ON knowledge_vectors TO engine_app;

-- The job that makes the vectors of a version, once searches find it by its words. The job belongs to another module, so it
-- has no foreign key.
CREATE TABLE knowledge_vector_jobs (
    tenant_id   text NOT NULL,
    document_id text NOT NULL,
    version     integer NOT NULL,
    job_id      text NOT NULL,
    PRIMARY KEY (tenant_id, document_id, version),
    UNIQUE (tenant_id, job_id),
    FOREIGN KEY (tenant_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, document_id, version) ON DELETE CASCADE
);

ALTER TABLE knowledge_vector_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_vector_jobs FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_vector_jobs
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT ON knowledge_vector_jobs TO engine_app;
