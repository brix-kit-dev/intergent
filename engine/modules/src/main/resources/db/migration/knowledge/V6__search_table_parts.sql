-- Point 158-1: the 32 parts of each of the two tables of V5. Another number would mean to write all the rows again.
-- Nobody is granted anything on a part, so it is reached through its table alone, and has the tenant policy all the same
-- (blueprint 7.2). All of a row stays together in it, and as it is, for the reason that V4 gives.
DO $$
DECLARE
    split text;
BEGIN
    FOREACH split IN ARRAY ARRAY['knowledge_search_terms', 'knowledge_vectors'] LOOP
        FOR part IN 0 .. 31 LOOP
            EXECUTE format('CREATE TABLE %1$s_%2$s PARTITION OF %1$s FOR VALUES WITH (MODULUS 32, REMAINDER %2$s)
                WITH (toast_tuple_target = 8160)', split, part);
            EXECUTE format('ALTER TABLE %s_%s ENABLE ROW LEVEL SECURITY, FORCE ROW LEVEL SECURITY', split, part);
            EXECUTE format($policy$CREATE POLICY tenant_isolation ON %s_%s
                USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
                WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))$policy$, split, part);
        END LOOP;
    END LOOP;
END
$$;
