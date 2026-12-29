-- Point 20: the worker finds a tenant's expired keys by this index, and which tenants have any, without reading the
-- answers the keys hold.
CREATE INDEX CONCURRENTLY tenancy_idempotency_keys_by_expiry ON tenancy_idempotency_keys (tenant_id, expires_at);
