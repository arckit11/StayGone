CREATE EXTENSION IF NOT EXISTS vector;

-- Written by the indexer. No foreign key: the indexer writes on its own time, as a vector table often is written.
CREATE TABLE ticket_embedding (
    point_id  uuid PRIMARY KEY,
    user_id   uuid NOT NULL,
    content   text NOT NULL,
    embedding vector(384) NOT NULL
);
CREATE INDEX ticket_embedding_user ON ticket_embedding (user_id);

-- Events the indexer gave up on, to be tried again later.
CREATE TABLE dead_letter (
    id          bigserial PRIMARY KEY,
    user_id     uuid NOT NULL,
    payload     text NOT NULL,
    error       text,
    failed_at   timestamptz NOT NULL,
    retry_after timestamptz NOT NULL
);
CREATE INDEX dead_letter_user ON dead_letter (user_id);
