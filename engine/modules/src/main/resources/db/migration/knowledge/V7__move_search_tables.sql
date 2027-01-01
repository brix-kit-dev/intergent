-- Point 158-1: what the two tables had moves into their parts. The versions come first, as the parts refer to them.
UPDATE knowledge_document_versions v SET application_id = d.application_id
FROM knowledge_documents d WHERE d.tenant_id = v.tenant_id AND d.document_id = v.document_id;

INSERT INTO knowledge_search_terms
    (tenant_id, application_id, document_id, version, tokenizer, position, data_class, acl, terms)
SELECT tenant_id, application_id, document_id, version, tokenizer, position, data_class, acl, terms
FROM knowledge_search_terms_before;

INSERT INTO knowledge_vectors
    (tenant_id, application_id, document_id, version, space, position, data_class, acl, embedding)
SELECT tenant_id, application_id, document_id, version, space, position, data_class, acl, embedding
FROM knowledge_vectors_before;
