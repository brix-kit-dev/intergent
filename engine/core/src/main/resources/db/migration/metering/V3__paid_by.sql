-- Point 53-5-3-1 (ADR-0002 decision 7): a model call goes with the platform's own key, which the platform pays for, or
-- with the key an application placed for the model's provider, which the tenant pays for under its own contract with the
-- provider. Each use keeps which, so that budgets and usage can count the two apart (point 53-6). Every use from before
-- this script went with the platform's key, as no call went with a tenant's yet. From now on a use says who pays itself:
-- the column has no default, so a use that leaves it out is refused.

ALTER TABLE metering_usage ADD COLUMN paid_by text NOT NULL DEFAULT 'platform' CHECK (paid_by IN ('platform', 'tenant'));
ALTER TABLE metering_usage ALTER COLUMN paid_by DROP DEFAULT;
