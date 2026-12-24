-- The ledger is now the guard library's: what this app keeps with an entry goes in its details column.
ALTER TABLE deletion_ledger RENAME COLUMN topic_positions TO details;
ALTER TABLE deletion_ledger ALTER COLUMN details DROP NOT NULL;
