-- Point 173, ADR-0007 rule 8: the pages of a PDF that are pictures, as a scanner makes them, and what they say. Each takes seconds
-- to read, so they are read some at a time. They stay for as long as the file, which is read again for each new title.
CREATE TABLE knowledge_file_pages (
    tenant_id text NOT NULL,
    file_id   text COLLATE "C" NOT NULL,
    page      integer NOT NULL CHECK (page BETWEEN 1 AND 1000),
    -- Null until it has been read, and empty when it says nothing.
    content   text CHECK (char_length(content) <= 20000),
    PRIMARY KEY (tenant_id, file_id, page),
    FOREIGN KEY (tenant_id, file_id) REFERENCES knowledge_files (tenant_id, file_id) ON DELETE CASCADE
);

ALTER TABLE knowledge_file_pages ENABLE ROW LEVEL SECURITY;
ALTER TABLE knowledge_file_pages FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON knowledge_file_pages
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE ON knowledge_file_pages TO engine_app;
