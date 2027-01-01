-- Point 162, ADR-0007 rule 6: what a host says of a document in its own terms, by which a search can be narrowed. They are of a
-- version, as those that are pushed with a newer text come with it.
ALTER TABLE knowledge_document_versions ADD COLUMN attributes jsonb NOT NULL DEFAULT '{}';
