-- Point 73: when the audit's master key changes, admin rewrap-audit-keys wraps each tenant's audit key again with the new
-- one, in the tenant's own transaction. So engine_app may change what holds the wrapped key and names its master key, and
-- nothing else of the row: which tenant the key is of, and its ID, stay for good.

GRANT UPDATE (master_key_id, wrapped) ON trust_tenant_keys TO engine_app;
