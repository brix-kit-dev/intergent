-- Point 125, ADR-0005: a host's user whom the host has not checked is another end user than the checked one of the same
-- host ID, so neither reaches the other's conversations. external_id stays the checked one's, as every row so far
-- counts, and unverified_external_id is the other's. A row has one of them, or none when it is an anonymous visitor's.
-- An engine of the version before writes external_id alone, so both versions work on this table side by side. That one
-- still takes an unverified user for the checked one, and so does each token it issued, for the hour that token works.

ALTER TABLE tenancy_end_users
    ADD COLUMN unverified_external_id text CHECK (char_length(unverified_external_id) BETWEEN 1 AND 255),
    ADD CHECK (external_id IS NULL OR unverified_external_id IS NULL);

CREATE UNIQUE INDEX tenancy_end_users_unverified_idx
    ON tenancy_end_users (tenant_id, application_id, unverified_external_id) WHERE unverified_external_id IS NOT NULL;
