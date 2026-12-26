-- Point 120: the calls whose end is not recorded yet. A use was recorded only once its call had ended, so one whose process
-- was killed, or whose end could not be written, was in no sum and no list. Now the gateway adds a row here before it asks
-- the model, with an estimate of the call's input, and the call's end takes it away in the statement that records the use,
-- which keeps the moment the call began. Budgets and usage reports add these rows to the uses. What is left here once a call
-- must have ended is a call whose end was never recorded, or that its process never came to make: it goes on counting with
-- its estimate, and a query for the old rows finds it.

CREATE TABLE metering_open_calls (
    tenant_id      text NOT NULL,
    -- The ID the use has in metering_usage once the call has ended.
    use_id         text NOT NULL,
    opened_at      timestamptz NOT NULL DEFAULT now(),
    request_id     text,
    application_id text NOT NULL,
    message_id     text NOT NULL,
    task           text NOT NULL,
    model          text NOT NULL,
    paid_by        text NOT NULL CHECK (paid_by IN ('platform', 'tenant')),
    -- Estimates. Nobody knows yet what the model will write, so the output is 0.
    input_tokens   bigint NOT NULL CHECK (input_tokens >= 0),
    output_tokens  bigint NOT NULL CHECK (output_tokens >= 0),
    cost_usd       numeric NOT NULL CHECK (cost_usd >= 0),
    PRIMARY KEY (tenant_id, use_id)
);

ALTER TABLE metering_open_calls ENABLE ROW LEVEL SECURITY;
ALTER TABLE metering_open_calls FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON metering_open_calls
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

GRANT SELECT, INSERT, DELETE ON metering_open_calls TO engine_app;
