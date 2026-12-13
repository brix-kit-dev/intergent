-- Point 53-5-3-1 (ADR-0002 decision 7, blueprint 9.4): the entries of a call that goes with the key an application
-- placed for the model's provider name that key by its ID, never the key itself, so the audit shows who paid: the tenant
-- when an entry names a key, the platform when it names none. A blocked input called no model, so it names no key.
-- Every entry from before this script was of the platform's key, so it names none. The key's row is tenancy's, so no
-- foreign key reaches it across modules (A-4), and an entry stays as it was when its key is replaced or removed.

ALTER TABLE trust_audit_records ADD COLUMN model_key_id text CHECK (model_key_id ~ '^mkey_[0-9A-Z]{26}$');

ALTER TABLE trust_audit_records ADD CONSTRAINT trust_audit_records_model_key_only_on_a_call CHECK (
    model_key_id IS NULL OR event <> 'input_blocked');
