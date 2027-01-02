-- What a tenant's documents cost in a month is summed before each call for them, from this alone.
CREATE INDEX CONCURRENTLY metering_usage_of_ingestion ON metering_usage (tenant_id, created_at) INCLUDE (cost_usd) WHERE ingestion;
