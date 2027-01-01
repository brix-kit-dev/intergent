-- Point 161, ADR-0007 rule 7: while a newer text of a document is still to come, whoever may see the one before is in
-- several lists: the acl of when it was pushed, and each that the host has written since. A row says in lists which of them
-- hold its reader, a bit for each, and in all_lists which there are. What is there has one list, its acl.
ALTER TABLE knowledge_readers ADD COLUMN lists integer NOT NULL DEFAULT 1, ADD COLUMN all_lists integer NOT NULL DEFAULT 1;

-- Another acl takes the place of the one before at once. So content_hash in knowledge_document_versions is of the title and the
-- text alone from now on, and a document from before is taken in once more when it is next pushed.
GRANT DELETE ON knowledge_readers TO engine_app;
