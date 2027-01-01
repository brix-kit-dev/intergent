-- Point 154: what the worker does tenant by tenant, as a cleanup, begins with which tenants there are (blueprint 7.6, a batch
-- tenant by tenant). This system function tells their IDs, and nothing else. It follows the template of V5. The column it
-- reads is open to engine_system since V9.
CREATE FUNCTION tenancy_list_tenants()
    RETURNS TABLE (tenant_id text)
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = engine, pg_temp
    AS $$
BEGIN
    RETURN QUERY SELECT t.tenant_id FROM tenancy_tenants t ORDER BY t.tenant_id;
END
$$;

-- Revoke before the handover. Afterwards engine_owner no longer owns it, and a revoke does nothing without an error.
REVOKE ALL ON FUNCTION tenancy_list_tenants() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenancy_list_tenants() TO engine_app;

-- The new owner needs CREATE on the schema for the handover and at no other time.
GRANT CREATE ON SCHEMA engine TO engine_system;
ALTER FUNCTION tenancy_list_tenants() OWNER TO engine_system;
REVOKE CREATE ON SCHEMA engine FROM engine_system;
