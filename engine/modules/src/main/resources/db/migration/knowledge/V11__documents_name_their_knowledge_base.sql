-- Point 158-2: every document is in a knowledge base of its application, and its ID is of that one alone.
-- squawk-ignore adding-not-nullable-field
ALTER TABLE knowledge_documents ALTER COLUMN knowledge_base_id SET NOT NULL;
ALTER TABLE knowledge_documents DROP CONSTRAINT knowledge_documents_tenant_id_application_id_external_id_key;
-- squawk-ignore disallowed-unique-constraint
ALTER TABLE knowledge_documents ADD CONSTRAINT knowledge_documents_external_id_key
    UNIQUE (tenant_id, application_id, knowledge_base_id, external_id);
-- squawk-ignore adding-foreign-key-constraint, constraint-missing-not-valid
ALTER TABLE knowledge_documents ADD CONSTRAINT knowledge_documents_knowledge_base_fkey
    FOREIGN KEY (tenant_id, application_id, knowledge_base_id)
    REFERENCES knowledge_bases (tenant_id, application_id, knowledge_base_id);

-- A version has named its application since V5, and it is the document's.
ALTER TABLE knowledge_document_versions DROP CONSTRAINT knowledge_document_versions_tenant_id_document_id_fkey;
ALTER TABLE knowledge_documents DROP CONSTRAINT knowledge_documents_tenant_id_document_id_key;
-- squawk-ignore disallowed-unique-constraint
ALTER TABLE knowledge_documents ADD CONSTRAINT knowledge_documents_application_key UNIQUE (tenant_id, application_id, document_id);
-- squawk-ignore adding-foreign-key-constraint, constraint-missing-not-valid
ALTER TABLE knowledge_document_versions ADD CONSTRAINT knowledge_document_versions_document_fkey
    FOREIGN KEY (tenant_id, application_id, document_id)
    REFERENCES knowledge_documents (tenant_id, application_id, document_id) ON DELETE CASCADE;

ALTER TABLE knowledge_bases FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_documents FORCE ROW LEVEL SECURITY;
ALTER TABLE knowledge_document_versions FORCE ROW LEVEL SECURITY;
