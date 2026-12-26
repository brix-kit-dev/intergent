ALTER TABLE alpha_items ADD CONSTRAINT alpha_items_kind_check CHECK (kind IN ('note', 'task')) NOT VALID;
