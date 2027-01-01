-- Point 158-3: a knowledge base that is removed is marked, and its row stays until the worker has deleted its documents. Its ID
-- can name a new one at once. An application has 100 in use at most, so the tables are short.
ALTER TABLE knowledge_bases ADD COLUMN removed_at timestamptz;
ALTER TABLE knowledge_bases DROP CONSTRAINT knowledge_bases_tenant_id_application_id_external_id_key;
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX knowledge_bases_external_id_key ON knowledge_bases (tenant_id, application_id, external_id)
    WHERE removed_at IS NULL;

GRANT DELETE ON knowledge_bases TO engine_app;
