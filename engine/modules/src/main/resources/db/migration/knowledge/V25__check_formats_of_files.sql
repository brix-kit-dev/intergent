-- Point 171: apart from V24, as a look at every row must not hold the table that V24 locks.
ALTER TABLE knowledge_files VALIDATE CONSTRAINT knowledge_files_format_check;
