-- Point 53-6-1 (ADR-0002 decision 7): what an application's calls with its own keys cost, its provider charges the tenant
-- for, so they count against no budget of the platform's. They have a monthly limit of their own instead, for each
-- application, at the region pack's prices. An application without a row here has the cell's default, as a tenant has
-- without a row of metering_budgets, so none is without a limit (T-4). The admin role sets and changes one.

CREATE TABLE metering_own_key_budgets (
    tenant_id         text NOT NULL,
    application_id    text NOT NULL,
    monthly_limit_usd numeric NOT NULL CHECK (monthly_limit_usd >= 0),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, application_id)
);

ALTER TABLE metering_own_key_budgets ENABLE ROW LEVEL SECURITY;
ALTER TABLE metering_own_key_budgets FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON metering_own_key_budgets
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, UPDATE ON metering_own_key_budgets TO engine_app;
