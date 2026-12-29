-- Point 20: the worker removes the idempotency keys whose day is over, tenant by tenant, each in the tenant's own
-- transaction (blueprint 7.6, a batch tenant by tenant). This system function finds the tenants that have such a key, and
-- nothing else: not the applications, the keys, the requests nor the answers. It follows the template of V5.

-- engine_system reads the two columns the function needs, and nothing else of the table. The tenants' IDs it reads since V9.
CREATE POLICY system_find_expired_keys ON tenancy_idempotency_keys FOR SELECT TO engine_system USING (true);
GRANT SELECT (tenant_id, expires_at) ON tenancy_idempotency_keys TO engine_system;

CREATE FUNCTION tenancy_find_tenants_with_expired_keys()
    RETURNS TABLE (tenant_id text)
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = engine, pg_temp
    AS $$
BEGIN
    -- One look into the index of V23 for each tenant, however many keys there are. Were it to read them all, a worker that
    -- comes back after a long time could take longer than a statement may, and then never remove a key again.
    RETURN QUERY
        SELECT t.tenant_id
        FROM tenancy_tenants t
        CROSS JOIN LATERAL (
            SELECT FROM tenancy_idempotency_keys k WHERE k.tenant_id = t.tenant_id AND k.expires_at <= now() LIMIT 1) expired
        ORDER BY t.tenant_id;
END
$$;

-- Revoke before the handover. Afterwards engine_owner no longer owns it, and a revoke does nothing without an error.
REVOKE ALL ON FUNCTION tenancy_find_tenants_with_expired_keys() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenancy_find_tenants_with_expired_keys() TO engine_app;

-- The new owner needs CREATE on the schema for the handover and at no other time.
GRANT CREATE ON SCHEMA engine TO engine_system;
ALTER FUNCTION tenancy_find_tenants_with_expired_keys() OWNER TO engine_system;
REVOKE CREATE ON SCHEMA engine FROM engine_system;
