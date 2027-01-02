-- Whether a version waits for its vectors because its tenant's documents have spent their part of the month's budget, or the
-- whole of it is spent, which the host sees of its document (ADR-0007).
ALTER TABLE knowledge_vector_jobs ADD COLUMN waits_for_budget boolean NOT NULL DEFAULT false;

GRANT UPDATE (waits_for_budget) ON knowledge_vector_jobs TO engine_app;
