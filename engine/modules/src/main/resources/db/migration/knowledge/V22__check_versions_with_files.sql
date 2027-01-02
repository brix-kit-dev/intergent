-- Point 170: a script of its own, as reading all rows while V21 holds its locks would keep every request waiting.
ALTER TABLE knowledge_document_versions VALIDATE CONSTRAINT knowledge_document_versions_text_or_file;
-- No row from before V21 names a file, so this only says that the foreign key holds. With row_security off, as migrate has it, the
-- check of one fails on tables that hold their owner to their policies too (conversation, V17). With it on it finds no row.
SET LOCAL row_security = on;
ALTER TABLE knowledge_document_versions VALIDATE CONSTRAINT knowledge_document_versions_file_fkey;
