-- Blueprint 7.4, point 55-1: what the uses of each hour add up to. A budget is read before every question, and read every
-- use of its month to do so (M3-6-2 measured 0.32 s for a tenant with a million). Now it reads the sums of the month's
-- hours, so what it costs depends on the hours, the applications and their models, and not on the calls made.
--
-- The uses stay the record of what was used: these rows only add them up, exactly, and can be made again from them. The
-- database adds each use to its hour itself, in the transaction that adds the use, so the two do not differ, whichever
-- version of the engine adds it: while a release rolls out, the version before still runs, and knows nothing of this
-- table (blueprint 5.6). The engine cannot change a use; whoever does it by hand has to make the sums again.
--
-- The hours are UTC's, so they need no time zone, which migrate does not know. Months start on such an hour in most time
-- zones. Where one does not, as with any other window of time, what is left over at its ends, less than an hour at each,
-- is read from the uses.

CREATE TABLE metering_usage_hours (
    tenant_id      text NOT NULL,
    -- When the hour starts.
    hour           timestamptz NOT NULL,
    application_id text NOT NULL,
    paid_by        text NOT NULL,
    model          text NOT NULL,
    -- The uses of an hour with the same application, payer and model are added up in one row, part 0, or in a few when some
    -- were added at the same moment (see the function below). So what they come to is the sum of the parts.
    part           integer NOT NULL,
    input_tokens   bigint NOT NULL CHECK (input_tokens >= 0),
    output_tokens  bigint NOT NULL CHECK (output_tokens >= 0),
    cost_usd       numeric NOT NULL CHECK (cost_usd >= 0)
);

ALTER TABLE metering_usage_hours ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON metering_usage_hours
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

-- The trigger below adds to the sums as engine_app. What engine_app writes here by itself, the last trigger refuses.
GRANT SELECT, INSERT, UPDATE (input_tokens, output_tokens, cost_usd) ON metering_usage_hours TO engine_app;

-- The uses from before this script. The owner is held by FORCE like anyone, and migrate runs with row_security off, so
-- FORCE is lifted for the copy and put back after it. That locks the uses until this script has committed, so none is
-- added between the copy and the trigger, which adds every use from then on: a call that ends meanwhile waits to be
-- metered, and a question to be asked.
ALTER TABLE metering_usage NO FORCE ROW LEVEL SECURITY;

INSERT INTO metering_usage_hours (tenant_id, hour, application_id, paid_by, model, part, input_tokens, output_tokens,
    cost_usd)
SELECT tenant_id, date_trunc('hour', created_at, 'UTC'), application_id, paid_by, model, 0, sum(input_tokens),
    sum(output_tokens), sum(cost_usd)
FROM metering_usage
GROUP BY tenant_id, date_trunc('hour', created_at, 'UTC'), application_id, paid_by, model;

ALTER TABLE metering_usage FORCE ROW LEVEL SECURITY;
ALTER TABLE metering_usage_hours FORCE ROW LEVEL SECURITY;

-- A window of time is read by tenant and hour. The key comes after the copy, as it is made faster for many rows at once
-- than row by row, and the uses are locked meanwhile. No sum is in it, so that adding to one leaves the index alone.
ALTER TABLE metering_usage_hours ADD PRIMARY KEY (tenant_id, hour, application_id, paid_by, model, part);

-- Adds a use to the sum of its hour, and never waits for another use. Waiting would cost uses, since a transaction waits
-- only a moment for a lock once the instance stops, and what then fails is not metered (point 106). So a transaction takes
-- a part of its tenant's sums for itself, until it ends, by an advisory lock that is had at once or not at all, and the
-- next part when another transaction has that one. So an hour has no more parts than there ever were transactions adding
-- uses of its tenant at once. SKIP LOCKED on the rows would not do: it waits after all when another transaction changes a
-- row just changed by a third.
CREATE FUNCTION metering_add_to_hour() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = engine, pg_temp
AS $$
DECLARE
    free_part integer := 0;
BEGIN
    -- Two tenants whose IDs make the same number only have more parts.
    WHILE NOT pg_try_advisory_xact_lock(hashtext(NEW.tenant_id), free_part) LOOP
        free_part := free_part + 1;
    END LOOP;
    INSERT INTO metering_usage_hours AS sums (tenant_id, hour, application_id, paid_by, model, part, input_tokens,
        output_tokens, cost_usd)
    VALUES (NEW.tenant_id, date_trunc('hour', NEW.created_at, 'UTC'), NEW.application_id, NEW.paid_by, NEW.model, free_part,
        NEW.input_tokens, NEW.output_tokens, NEW.cost_usd)
    ON CONFLICT (tenant_id, hour, application_id, paid_by, model, part) DO UPDATE
    SET input_tokens = sums.input_tokens + excluded.input_tokens,
        output_tokens = sums.output_tokens + excluded.output_tokens,
        cost_usd = sums.cost_usd + excluded.cost_usd;
    RETURN NULL;
END
$$;

CREATE TRIGGER add_to_hour AFTER INSERT ON metering_usage
    FOR EACH ROW EXECUTE FUNCTION metering_add_to_hour();

-- The function above writes from inside its own trigger, one level down. What engine_app writes from anywhere else is
-- refused, so that what was used cannot be changed here either. Whoever runs the database may write here, to make the sums
-- again from the uses.
CREATE FUNCTION metering_refuse_other_sums() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'The sums of an hour change only with its uses, so those of tenant % cannot be written', NEW.tenant_id;
END
$$;

CREATE TRIGGER changes_only_with_uses AFTER INSERT OR UPDATE ON metering_usage_hours
    FOR EACH ROW WHEN (pg_trigger_depth() = 0 AND current_user = 'engine_app')
    EXECUTE FUNCTION metering_refuse_other_sums();
