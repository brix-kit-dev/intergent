-- Point 147, ADR-0006: into how many pieces the version pushed last is cut, for the limit of an application. A push writes
-- an estimate, and the job that cuts it the real number.
ALTER TABLE knowledge_documents ADD COLUMN pieces integer NOT NULL DEFAULT 1;
