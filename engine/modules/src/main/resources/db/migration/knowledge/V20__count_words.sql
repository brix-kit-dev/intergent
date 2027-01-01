-- Point 186, docs/verification/V-8.md: in how many pieces of an application each word is, for a search to go more by the rare
-- ones. The worker counts them now and then. They only put in order what a search finds, and say nothing of who may see it.

-- What was counted of an application, and when.
CREATE TABLE knowledge_word_totals (
    tenant_id      text COLLATE "C" NOT NULL,
    application_id text COLLATE "C" NOT NULL,
    -- The way the words were cut, as in knowledge_search_terms.
    tokenizer      text COLLATE "C" NOT NULL,
    pieces         integer NOT NULL CHECK (pieces >= 0),
    -- How many different words a piece has on average.
    size           real NOT NULL CHECK (size >= 0),
    -- Stands for which versions of which documents there were, so that nothing is counted again that did not change.
    contents       bigint NOT NULL,
    counted_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, application_id, tokenizer)
);

ALTER TABLE knowledge_word_totals ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_word_totals FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_word_totals
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE ON knowledge_word_totals TO engine_app;

-- The words that are not rare. One that is not here is in few pieces.
CREATE TABLE knowledge_word_counts (
    tenant_id      text COLLATE "C" NOT NULL,
    application_id text COLLATE "C" NOT NULL,
    tokenizer      text COLLATE "C" NOT NULL,
    term           text COLLATE "C" NOT NULL,
    pieces         integer NOT NULL CHECK (pieces >= 1),
    PRIMARY KEY (tenant_id, application_id, tokenizer, term) INCLUDE (pieces)
);

ALTER TABLE knowledge_word_counts ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_word_counts FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_word_counts
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, DELETE ON knowledge_word_counts TO engine_app;
