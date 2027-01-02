-- Whether a call was to take documents in (ADR-0007): what those cost may take up half of a tenant's monthly budget at the
-- most, so that a pile of files leaves the money for answers. Calls from before this count as others.
ALTER TABLE metering_usage ADD COLUMN ingestion boolean NOT NULL DEFAULT false;
ALTER TABLE metering_open_calls ADD COLUMN ingestion boolean NOT NULL DEFAULT false;
