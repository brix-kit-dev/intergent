-- Alone in its script, so that it runs without a transaction.
CREATE INDEX CONCURRENTLY alpha_items_kind_idx ON alpha_items (kind);
