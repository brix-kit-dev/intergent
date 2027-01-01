-- Point 27: the worker finds a tenant's oldest anonymous end users by this index, without reading those whom the host knows.
CREATE INDEX CONCURRENTLY tenancy_end_users_anonymous_by_age ON tenancy_end_users (tenant_id, created_at)
    WHERE external_id IS NULL AND unverified_external_id IS NULL;
