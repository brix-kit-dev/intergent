-- Point 171: files in other formats, such as PDF. The engine alone writes here, and knows which it takes.
-- V25 checks the rows that are there.
ALTER TABLE knowledge_files
    DROP CONSTRAINT knowledge_files_format_check,
    ADD CONSTRAINT knowledge_files_format_check CHECK (format ~ '^[a-z]{2,10}$') NOT VALID;
