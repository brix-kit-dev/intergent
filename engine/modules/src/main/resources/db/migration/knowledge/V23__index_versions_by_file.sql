-- Point 170: the worker asks of each file whether a version names it still, and so does the database before a file goes.
CREATE INDEX CONCURRENTLY knowledge_document_versions_by_file ON knowledge_document_versions (tenant_id, file_id) WHERE file_id IS NOT NULL;
