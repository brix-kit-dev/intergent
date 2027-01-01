-- Point 159: the index no longer says who may see each piece, and row-level security is forced again on what V14 read.
-- squawk-ignore ban-drop-column
ALTER TABLE knowledge_search_terms DROP COLUMN data_class, DROP COLUMN acl;
-- squawk-ignore ban-drop-column
ALTER TABLE knowledge_vectors DROP COLUMN data_class, DROP COLUMN acl;

ALTER TABLE knowledge_readers FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_documents FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_document_versions FORCE ROW LEVEL SECURITY;
