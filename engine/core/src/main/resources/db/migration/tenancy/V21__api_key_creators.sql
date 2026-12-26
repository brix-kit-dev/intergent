-- Point 89: a key can create others (POST /v1/api-keys), so once one has leaked, the keys made with it must be found.
-- created_by is the ID of the key that created this one: a key of the same application or, with On-Behalf-Of, of the
-- tenant above. It is null for a key from admin, and for one that the version before made. The lookup never reads it, so
-- engine_system gets no grant on it.

ALTER TABLE tenancy_api_keys ADD COLUMN created_by text;

-- Whether a key works, asked by its ID. A request is let in before its body has come, and the key it brings may be revoked
-- meanwhile, so a key that is to create another is looked at once more, in the same transaction. With On-Behalf-Of it is a
-- key of the tenant above, which that transaction does not see. It follows tenancy_find_api_key in V5__find_api_key.sql
-- and reads columns that engine_system may read since then.
CREATE FUNCTION tenancy_api_key_works(wanted_key_id text)
    RETURNS boolean
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = engine, pg_temp
    AS $$
BEGIN
    RETURN EXISTS (
        SELECT FROM tenancy_api_keys k
        WHERE k.key_id = wanted_key_id
            AND k.revoked_at IS NULL
            AND (k.expires_at IS NULL OR k.expires_at > now()));
END
$$;

-- Revoke before the handover. Afterwards engine_owner no longer owns it, and a revoke does nothing without an error.
REVOKE ALL ON FUNCTION tenancy_api_key_works(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenancy_api_key_works(text) TO engine_app;

-- The new owner needs CREATE on the schema for the handover and at no other time.
GRANT CREATE ON SCHEMA engine TO engine_system;
ALTER FUNCTION tenancy_api_key_works(text) OWNER TO engine_system;
REVOKE CREATE ON SCHEMA engine FROM engine_system;
