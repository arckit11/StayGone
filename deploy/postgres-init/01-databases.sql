-- The deletion ledger and user keys live apart from the app's database, outside its backup.
CREATE DATABASE guard;

-- The owner's statement that this is a disposable test environment. The runner refuses to reset data or inject
-- faults anywhere this table is missing. Never create it in production.
CREATE TABLE proof_of_deletion_test_environment (
    placed_by text NOT NULL,
    placed_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO proof_of_deletion_test_environment (placed_by) VALUES ('deploy/postgres-init');
