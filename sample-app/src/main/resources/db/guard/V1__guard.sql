CREATE TABLE deletion_request (
    id              uuid PRIMARY KEY,
    subject_id      uuid NOT NULL UNIQUE,
    state           text NOT NULL,
    version         int  NOT NULL DEFAULT 0,   -- stops two workers advancing one request at once
    deadline        timestamptz NOT NULL,
    next_attempt_at timestamptz NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    completed_at    timestamptz
);
CREATE INDEX deletion_request_due ON deletion_request (next_attempt_at) WHERE state IN ('PENDING', 'IN_PROGRESS');

CREATE TABLE deletion_step (
    request_id uuid NOT NULL REFERENCES deletion_request (id) ON DELETE CASCADE,
    store      text NOT NULL,
    state      text NOT NULL,
    attempts   int  NOT NULL DEFAULT 0,
    last_error text,
    PRIMARY KEY (request_id, store)
);

-- Holds no name, email or phone.
CREATE TABLE deletion_ledger (
    subject_id      uuid PRIMARY KEY,
    erased_at       timestamptz NOT NULL DEFAULT now(),
    topic_positions jsonb NOT NULL
);
CREATE INDEX deletion_ledger_erased ON deletion_ledger (erased_at);

CREATE TABLE subject_key (
    subject_id   uuid PRIMARY KEY,
    wrapped_key  bytea,
    destroyed_at timestamptz
);

CREATE TABLE legal_hold (
    id         bigserial PRIMARY KEY,
    subject_id uuid NOT NULL,
    scope      text NOT NULL,
    reason     text NOT NULL,
    expires_at timestamptz
);
CREATE INDEX legal_hold_subject ON legal_hold (subject_id);
