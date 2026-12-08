-- Point 53-2-1 (ADR-0002 decision 4): an application may keep its own API key for a model provider, so that the calls
-- it makes there are its own, paid under its own contract with the provider. The key must work as it is, so it cannot be
-- kept as a hash: it is kept encrypted with AES-256-GCM by a master key that the engine is given from outside and that
-- no backup holds, so the database alone opens no key. Each sealed key is bound to its tenant, application, provider
-- and row, so a sealed key moved to another row does not open.
--
-- An application keeps at most one key in use per provider. Replacing or removing it ends its row: the sealed key is
-- wiped there and then, and the row keeps only its ID, provider, last four characters, who placed it under which
-- attestation, and when it began and ended. An UPDATE leaves the old row version on disk until VACUUM, sealed; it opens
-- only with the master key, which is why the master key never goes into a backup.

CREATE TABLE tenancy_model_keys (
    model_key_id     text PRIMARY KEY,
    tenant_id        text NOT NULL,
    application_id   text NOT NULL,
    -- The adapter of the provider's models in the region pack, such as anthropic.
    provider         text NOT NULL CHECK (provider ~ '^[a-z][a-z0-9-]{0,31}$'),
    -- The key's last four characters, shown so a tenant can tell its keys apart. Printable ASCII, without spaces.
    last4            text NOT NULL CHECK (last4 ~ '^[!-~]{4}$'),
    -- The master key that sealed it: the first 8 bytes of its SHA-256, in hex. Wiped with the sealed key.
    master_key_id    text CHECK (master_key_id ~ '^[0-9a-f]{16}$'),
    -- A 12-byte nonce, the key of 20 to 512 characters encrypted and the 16-byte tag, in base64: 64 to 720 characters.
    sealed           text CHECK (sealed ~ '^[A-Za-z0-9+/]+={0,2}$' AND length(sealed) BETWEEN 64 AND 720),
    -- The version of the attestation the tenant gave when it placed the key, a date such as 2026-12-08, and the
    -- application's server key that placed it (S-10).
    attested_version text NOT NULL CHECK (attested_version ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    attested_by      text NOT NULL CHECK (attested_by ~ '^key_[0-9A-Z]{26}$'),
    created_at       timestamptz NOT NULL DEFAULT now(),
    -- When the key was replaced or removed. A key in use has a sealed key and its master key, and an ended one neither.
    ended_at         timestamptz,
    CONSTRAINT tenancy_model_keys_sealed_while_in_use CHECK (
        (ended_at IS NULL) = (sealed IS NOT NULL) AND (sealed IS NULL) = (master_key_id IS NULL)),
    -- Foreign keys ignore row-level security, so the tenant is part of this one.
    FOREIGN KEY (tenant_id, application_id) REFERENCES tenancy_applications (tenant_id, application_id)
);

-- At most one key in use per application and provider.
CREATE UNIQUE INDEX tenancy_model_keys_in_use_idx ON tenancy_model_keys (tenant_id, application_id, provider)
    WHERE ended_at IS NULL;

ALTER TABLE tenancy_model_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenancy_model_keys FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON tenancy_model_keys
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

-- engine_app may wipe a key and end its row, and nothing else: it may not move a row, rewrite who placed a key, or
-- delete a row, so the record of every key placed stays.
GRANT SELECT, INSERT ON tenancy_model_keys TO engine_app;
GRANT UPDATE (master_key_id, sealed, ended_at) ON tenancy_model_keys TO engine_app;
