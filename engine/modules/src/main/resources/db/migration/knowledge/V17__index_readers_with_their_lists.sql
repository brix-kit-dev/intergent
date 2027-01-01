-- For a search, which reads what one reader may see in one knowledge base from here alone. It takes the place of V13's.
CREATE INDEX CONCURRENTLY knowledge_readers_by_reader_and_lists ON knowledge_readers
    (knowledge_base_id, reader) INCLUDE (tenant_id, application_id, document_id, version, data_class, lists, all_lists);
