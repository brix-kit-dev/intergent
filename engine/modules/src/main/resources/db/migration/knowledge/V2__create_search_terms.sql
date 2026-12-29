-- Point 146, blueprint 11.2: the terms of each piece, which the engine has cut, as PostgreSQL cannot cut Japanese and
-- Chinese. PgSearch alone uses them. The terms of a version are here before searches may find it, so they are of the
-- version and not of its pieces, and go with it. With each piece is what a search is narrowed by.
CREATE TABLE knowledge_search_terms (
    tenant_id      text NOT NULL,
    document_id    text NOT NULL,
    version        integer NOT NULL,
    position       integer NOT NULL CHECK (position >= 1),
    application_id text NOT NULL,
    data_class     text NOT NULL CHECK (data_class IN ('public', 'internal', 'personal', 'sensitive')),
    acl            text[] NOT NULL CHECK (cardinality(acl) >= 1),
    -- The way the terms were cut. A question cut another way does not find them.
    tokenizer      text NOT NULL,
    terms          tsvector NOT NULL,
    size           integer NOT NULL GENERATED ALWAYS AS (length(terms)) STORED,
    PRIMARY KEY (tenant_id, document_id, version, position),
    FOREIGN KEY (tenant_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, document_id, version) ON DELETE CASCADE
);

CREATE INDEX knowledge_search_terms_by_application ON knowledge_search_terms (tenant_id, application_id);

ALTER TABLE knowledge_search_terms ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_search_terms FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_search_terms
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, DELETE ON knowledge_search_terms TO engine_app;
