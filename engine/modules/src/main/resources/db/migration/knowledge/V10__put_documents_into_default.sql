-- Point 158-2: the documents that are here were pushed before there were knowledge bases, so they are in default.
INSERT INTO knowledge_bases (knowledge_base_id, tenant_id, application_id, external_id, name)
SELECT 'kb_' || md5(tenant_id || ' ' || application_id), tenant_id, application_id, 'default', 'default'
FROM (SELECT DISTINCT tenant_id, application_id FROM knowledge_documents) AS having_documents
ON CONFLICT (tenant_id, application_id, external_id) DO NOTHING;

UPDATE knowledge_documents d SET knowledge_base_id = b.knowledge_base_id
FROM knowledge_bases b WHERE b.tenant_id = d.tenant_id AND b.application_id = d.application_id AND b.external_id = 'default'
    AND d.knowledge_base_id IS NULL;
