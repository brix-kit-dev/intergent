-- In a script of its own, so that reading the table does not hold the lock of the one before.
ALTER TABLE alpha_items VALIDATE CONSTRAINT alpha_items_kind_check;
