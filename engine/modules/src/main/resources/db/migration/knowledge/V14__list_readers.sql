-- Point 159: who may see what was pushed before.
INSERT INTO knowledge_readers (tenant_id, application_id, knowledge_base_id, reader, document_id, version, data_class)
SELECT d.tenant_id, d.application_id, d.knowledge_base_id, a.reader, v.document_id, v.version, v.data_class
FROM knowledge_documents d
JOIN knowledge_document_versions v
    ON v.tenant_id = d.tenant_id AND v.document_id = d.document_id AND v.version = d.searchable_version,
    unnest(v.acl) AS a (reader);
