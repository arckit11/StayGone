-- A runner says which scenarios it can run: the ten of the sample app, or those of an app connected to it.
ALTER TABLE runner ADD scenarios text NOT NULL DEFAULT '1,2,3,4,5,6,7,8,9,10';

-- What watch mode last found for each erased user in each store. The subject is a hash keyed on the runner.
CREATE TABLE watch_result (
    environment_id uuid NOT NULL,
    workspace_id   uuid NOT NULL,
    subject_hash   text NOT NULL,
    store          text NOT NULL,
    state          text NOT NULL CHECK (state IN ('GONE', 'RETURNED', 'UNKNOWN')),
    checked_at     timestamptz NOT NULL,
    returned_at    timestamptz,        -- the first time it was found again; kept after it is removed once more
    PRIMARY KEY (environment_id, subject_hash, store),
    FOREIGN KEY (environment_id, workspace_id) REFERENCES environment (id, workspace_id) ON DELETE CASCADE
);

CREATE TABLE alert_channel (
    id           uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    url          text NOT NULL,        -- a webhook
    created_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, workspace_id)
);

-- Alerts are written in the same transaction as what caused them, and sent afterwards until one gets through.
CREATE TABLE alert (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id    uuid NOT NULL,
    channel_id      uuid NOT NULL,
    body            jsonb NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    delivered_at    timestamptz,
    last_error      text,
    FOREIGN KEY (channel_id, workspace_id) REFERENCES alert_channel (id, workspace_id) ON DELETE CASCADE
);
CREATE INDEX alert_due ON alert (next_attempt_at) WHERE delivered_at IS NULL;

-- A token lets a CI job queue runs in one test environment and read their results, and nothing else.
CREATE TABLE ci_token (
    id             uuid PRIMARY KEY,
    workspace_id   uuid NOT NULL,
    environment_id uuid NOT NULL,
    name           text NOT NULL,
    token_hash     text NOT NULL UNIQUE,
    created_by     uuid NOT NULL REFERENCES account (id),
    created_at     timestamptz NOT NULL DEFAULT now(),
    last_used      timestamptz,
    FOREIGN KEY (environment_id, workspace_id) REFERENCES environment (id, workspace_id) ON DELETE CASCADE
);

-- A signed report. The text is kept exactly as signed; changing a character of it breaks the signature.
CREATE TABLE report (
    id           uuid PRIMARY KEY,
    workspace_id uuid NOT NULL,
    run_id       uuid NOT NULL,
    body         text NOT NULL,
    signature    text NOT NULL,
    created_by   uuid NOT NULL REFERENCES account (id),
    created_at   timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (run_id, workspace_id) REFERENCES run (id, workspace_id) ON DELETE CASCADE
);

ALTER TABLE watch_result  ENABLE ROW LEVEL SECURITY;
ALTER TABLE alert_channel ENABLE ROW LEVEL SECURITY;
ALTER TABLE alert         ENABLE ROW LEVEL SECURITY;
ALTER TABLE ci_token      ENABLE ROW LEVEL SECURITY;
ALTER TABLE report        ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant ON watch_result  USING (workspace_id = current_workspace());
CREATE POLICY tenant ON alert_channel USING (workspace_id = current_workspace());
CREATE POLICY tenant ON alert         USING (workspace_id = current_workspace());
CREATE POLICY tenant ON ci_token      USING (workspace_id = current_workspace());
CREATE POLICY tenant ON report        USING (workspace_id = current_workspace());

-- A request with a CI token names no workspace, and the sender of alerts serves all of them.
CREATE FUNCTION pod_ci_token(hash text)
    RETURNS TABLE (token_id uuid, workspace_id uuid, environment_id uuid, created_by uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT t.id, t.workspace_id, t.environment_id, t.created_by FROM ci_token t
     JOIN member m ON m.workspace_id = t.workspace_id AND m.account_id = t.created_by
    WHERE t.token_hash = hash AND m.role IN ('OWNER', 'ENGINEER') $$;   -- a token is no stronger than its maker

CREATE FUNCTION pod_due_alerts()
    RETURNS TABLE (alert_id bigint, workspace_id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT a.id, a.workspace_id FROM alert a
    WHERE a.delivered_at IS NULL AND a.attempts < 8 AND a.next_attempt_at <= now()
    ORDER BY a.next_attempt_at LIMIT 20 $$;

REVOKE ALL ON FUNCTION pod_ci_token(text), pod_due_alerts() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION pod_ci_token(text), pod_due_alerts() TO pod_server_app;

GRANT SELECT, INSERT, UPDATE, DELETE ON watch_result, alert_channel, alert, ci_token TO pod_server_app;
GRANT SELECT, INSERT ON report TO pod_server_app;   -- a report is never changed
