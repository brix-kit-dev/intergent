-- Point 53-5-4-2 (ADR-0002, point 53-5 decision 1): a key that its provider refused when a model was called with it is
-- used no more until its application places a key again, which the provider is asked about first (point 53-4). Its row
-- keeps when the provider first refused it, and the status the provider answered with then: never what the provider
-- said, which may quote the key. A key placed again has a row of its own, which no refusal marks.
-- A refused key stays in use, and so sealed, until its application replaces or removes it: the gateway then still knows
-- that the application pays for its calls, and ends its answers rather than move them to the platform's key (point
-- 53-5-4-3).
ALTER TABLE tenancy_model_keys
    ADD COLUMN refused_at timestamptz,
    -- A 4xx, as a provider refuses a key: 401, 402 or 403, or a 429 that says the money behind the key has run out.
    ADD COLUMN refused_status integer CHECK (refused_status BETWEEN 400 AND 499),
    ADD CONSTRAINT tenancy_model_keys_refused_with_its_status CHECK ((refused_at IS NULL) = (refused_status IS NULL));

-- engine_app may note a key's refusal too, and still nothing else but wipe a key and end its row.
GRANT UPDATE (refused_at, refused_status) ON tenancy_model_keys TO engine_app;
