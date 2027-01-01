-- Point 158-1, docs/verification/V-8.md: the tables of words and of vectors are made anew, each in 32 parts by application.
-- A search reads the part that has its application, and nothing of the others', however much these have. IDs are compared
-- by their bytes, which is faster than by a language's order and stays as it is when the system's own order changes. V6 makes
-- the parts, V7 moves the rows, and V8 ends what was before. No engine is deployed yet: these scripts need not leave one of the
-- version before working beside them, and the tables they lock hold what a developer pushed, at the most.

-- Lifted for V7, as row-level security holds back the owner too while it is forced. V8 forces it again.
ALTER TABLE knowledge_documents NO FORCE ROW LEVEL SECURITY;

-- A version names its application, by which what goes with it is looked for in one part of 32.
ALTER TABLE knowledge_document_versions NO FORCE ROW LEVEL SECURITY, ADD COLUMN application_id text COLLATE "C";
-- squawk-ignore disallowed-unique-constraint
ALTER TABLE knowledge_document_versions ADD UNIQUE (tenant_id, application_id, document_id, version);

-- squawk-ignore renaming-table
ALTER TABLE knowledge_search_terms RENAME TO knowledge_search_terms_before;
-- squawk-ignore renaming-object
ALTER TABLE knowledge_search_terms_before RENAME CONSTRAINT knowledge_search_terms_pkey TO knowledge_search_terms_before_pkey;
ALTER TABLE knowledge_search_terms_before NO FORCE ROW LEVEL SECURITY;

-- As V2 has it, but that a piece may be here once for each way of cutting, so that one can be made anew beside the other.
CREATE TABLE knowledge_search_terms (
    tenant_id      text COLLATE "C" NOT NULL,
    application_id text COLLATE "C" NOT NULL,
    document_id    text COLLATE "C" NOT NULL,
    version        integer NOT NULL,
    -- The way the terms were cut. A question cut another way does not find them.
    tokenizer      text COLLATE "C" NOT NULL,
    position       integer NOT NULL CHECK (position >= 1),
    data_class     text NOT NULL CHECK (data_class IN ('public', 'internal', 'personal', 'sensitive')),
    acl            text[] NOT NULL CHECK (cardinality(acl) >= 1),
    terms          tsvector NOT NULL,
    size           integer NOT NULL GENERATED ALWAYS AS (length(terms)) STORED,
    PRIMARY KEY (tenant_id, application_id, document_id, version, tokenizer, position),
    FOREIGN KEY (tenant_id, application_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, application_id, document_id, version) ON DELETE CASCADE
) PARTITION BY HASH (application_id);

ALTER TABLE knowledge_search_terms ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_search_terms
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, DELETE ON knowledge_search_terms TO engine_app;

-- squawk-ignore renaming-table
ALTER TABLE knowledge_vectors RENAME TO knowledge_vectors_before;
-- squawk-ignore renaming-object
ALTER TABLE knowledge_vectors_before RENAME CONSTRAINT knowledge_vectors_pkey TO knowledge_vectors_before_pkey;
ALTER TABLE knowledge_vectors_before NO FORCE ROW LEVEL SECURITY;

-- As V4 has it.
CREATE TABLE knowledge_vectors (
    tenant_id      text COLLATE "C" NOT NULL,
    application_id text COLLATE "C" NOT NULL,
    document_id    text COLLATE "C" NOT NULL,
    version        integer NOT NULL,
    space          text COLLATE "C" NOT NULL,
    position       integer NOT NULL CHECK (position >= 1),
    data_class     text NOT NULL CHECK (data_class IN ('public', 'internal', 'personal', 'sensitive')),
    acl            text[] NOT NULL CHECK (cardinality(acl) >= 1),
    embedding      extensions.halfvec NOT NULL,
    PRIMARY KEY (tenant_id, application_id, document_id, version, space, position),
    FOREIGN KEY (tenant_id, application_id, document_id, version)
        REFERENCES knowledge_document_versions (tenant_id, application_id, document_id, version) ON DELETE CASCADE
) PARTITION BY HASH (application_id);

ALTER TABLE knowledge_vectors ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_vectors
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT ON knowledge_vectors TO engine_app;
