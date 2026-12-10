-- Point 53-3: when the model keys' master key changes, admin rewrap-model-keys seals every key in use again with the new
-- one, tenant by tenant, each in the tenant's own transaction (blueprint 7.6, a batch tenant by tenant). This system
-- function finds the tenants that hold a key in use sealed by another master key than the one given, and nothing else:
-- not the applications, the providers, the keys, nor which master key sealed them. A key that was replaced or removed
-- keeps no master key, so it is never found. It follows the template of V5.

-- engine_system reads the two columns the function needs, and nothing else of the table.
CREATE POLICY system_find_tenants_to_rewrap ON tenancy_model_keys FOR SELECT TO engine_system USING (true);
GRANT SELECT (tenant_id, master_key_id) ON tenancy_model_keys TO engine_system;

CREATE FUNCTION tenancy_find_tenants_to_rewrap(current_master_key_id text)
    RETURNS TABLE (tenant_id text)
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = engine, pg_temp
    AS $$
BEGIN
    RETURN QUERY
        SELECT DISTINCT k.tenant_id
        FROM tenancy_model_keys k
        WHERE k.master_key_id <> current_master_key_id
        ORDER BY k.tenant_id;
END
$$;

-- Revoke before the handover. Afterwards engine_owner no longer owns it, and a revoke does nothing without an error.
REVOKE ALL ON FUNCTION tenancy_find_tenants_to_rewrap(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenancy_find_tenants_to_rewrap(text) TO engine_app;

-- The new owner needs CREATE on the schema for the handover and at no other time.
GRANT CREATE ON SCHEMA engine TO engine_system;
ALTER FUNCTION tenancy_find_tenants_to_rewrap(text) OWNER TO engine_system;
REVOKE CREATE ON SCHEMA engine FROM engine_system;
