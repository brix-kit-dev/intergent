-- Point 156, ADR-0006: how many days without a new message a tenant's conversations are kept, when that is fewer than the 365 of
-- everyone else. The admin role sets it. Fewer than 7 are not to be had: an answer keeps its events for 3 days and an
-- idempotency key its answer for one.

CREATE TABLE conversation_retention (
    tenant_id  text PRIMARY KEY,
    days       integer NOT NULL CHECK (days BETWEEN 7 AND 365),
    updated_at timestamptz NOT NULL DEFAULT now()
);

ALTER TABLE conversation_retention ENABLE ROW LEVEL SECURITY;
ALTER TABLE conversation_retention FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON conversation_retention
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE ON conversation_retention TO engine_app;
