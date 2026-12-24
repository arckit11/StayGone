CREATE TABLE users (
    id         uuid PRIMARY KEY,   -- random, never reused: someone who signs up again gets a new one
    name       text NOT NULL,
    email      text NOT NULL,
    phone      text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE tickets (
    id         uuid PRIMARY KEY,
    user_id    uuid NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    subject    text NOT NULL,
    body       text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX tickets_user ON tickets (user_id);

-- A row is removed once Kafka has acknowledged it, so published events leave no copy here.
CREATE TABLE outbox_events (
    id          bigserial PRIMARY KEY,
    user_id     uuid NOT NULL,
    payload     text NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX outbox_user ON outbox_events (user_id);
