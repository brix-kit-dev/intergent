-- Point 158-1: the tables from before V5 go, and row-level security is forced again on those that V7 wrote.
-- squawk-ignore ban-drop-table
DROP TABLE knowledge_search_terms_before, knowledge_vectors_before;

ALTER TABLE knowledge_documents FORCE ROW LEVEL SECURITY;
-- squawk-ignore adding-not-nullable-field
ALTER TABLE knowledge_document_versions ALTER COLUMN application_id SET NOT NULL, FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_search_terms FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_vectors FORCE ROW LEVEL SECURITY;
