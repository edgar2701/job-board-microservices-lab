-- created_at is stamped when the row is inserted, not when its transaction began: under concurrent
-- writes a transaction that started earlier could otherwise commit a row older than a page already sent.
-- Existing rows keep their values.
ALTER TABLE jobs ALTER COLUMN created_at SET DEFAULT clock_timestamp();
