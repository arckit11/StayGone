DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'pod_server_app') THEN
        CREATE ROLE pod_server_app LOGIN PASSWORD '${app_password}' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- Set by the application for one transaction at a time. Unset means NULL, which matches no row.
CREATE FUNCTION current_workspace() RETURNS uuid LANGUAGE sql STABLE
    AS $$ SELECT nullif(current_setting('pod.workspace', true), '')::uuid $$;
CREATE FUNCTION current_account() RETURNS uuid LANGUAGE sql STABLE
    AS $$ SELECT nullif(current_setting('pod.account', true), '')::uuid $$;

CREATE TABLE account (
    id            uuid PRIMARY KEY,
    email         text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE workspace (
    id         uuid PRIMARY KEY,
    name       text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE member (
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    account_id   uuid NOT NULL REFERENCES account (id) ON DELETE CASCADE,
    role         text NOT NULL CHECK (role IN ('OWNER', 'ENGINEER', 'AUDITOR')),
    PRIMARY KEY (workspace_id, account_id)
);

-- Foreign keys carry the workspace along, because PostgreSQL does not apply row-level security to the check of a
-- reference: with plain ids, one workspace could attach its rows to another's.
CREATE TABLE app (
    id           uuid PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    name         text NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, workspace_id),
    UNIQUE (workspace_id, name)
);

CREATE TABLE environment (
    id           uuid PRIMARY KEY,
    workspace_id uuid NOT NULL,
    app_id       uuid NOT NULL,
    name         text NOT NULL,
    kind         text NOT NULL CHECK (kind IN ('test', 'production')),
    UNIQUE (id, workspace_id),
    UNIQUE (app_id, name),
    FOREIGN KEY (app_id, workspace_id) REFERENCES app (id, workspace_id) ON DELETE CASCADE
);

CREATE TABLE runner (
    id                      uuid PRIMARY KEY,
    workspace_id            uuid NOT NULL,
    environment_id          uuid NOT NULL,
    name                    text NOT NULL,
    public_key              text,              -- absent until the runner has registered
    registration_token_hash text UNIQUE,       -- single use
    registration_expires_at timestamptz,
    last_seen               timestamptz,
    stores                  text NOT NULL DEFAULT '',   -- the kinds of store it reaches; never addresses or passwords
    created_at              timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (environment_id, workspace_id) REFERENCES environment (id, workspace_id) ON DELETE CASCADE
);

CREATE TABLE run (
    id              uuid PRIMARY KEY,
    workspace_id    uuid NOT NULL,
    environment_id  uuid NOT NULL,
    created_by      uuid NOT NULL REFERENCES account (id),
    scenario        int  NOT NULL,
    mode            text NOT NULL,
    seed            bigint NOT NULL,
    users           int  NOT NULL,
    deletes         int  NOT NULL,
    disabled_guards text NOT NULL DEFAULT '',
    state           text NOT NULL CHECK (state IN
                        ('QUEUED', 'RUNNING', 'PASSED', 'BROKEN', 'INVALID', 'CANCELLED', 'ABANDONED')),
    attempt         int  NOT NULL DEFAULT 0,
    lease_token     uuid,                      -- rejects a runner whose lease expired
    lease_until     timestamptz,
    runner_id       uuid,
    created_at      timestamptz NOT NULL DEFAULT now(),
    started_at      timestamptz,
    finished_at     timestamptz,
    result          jsonb,
    UNIQUE (id, workspace_id),
    FOREIGN KEY (environment_id, workspace_id) REFERENCES environment (id, workspace_id) ON DELETE CASCADE
);
-- The stores of an environment are shared, so only one run may be breaking them at a time.
CREATE UNIQUE INDEX one_run_per_environment ON run (environment_id) WHERE state = 'RUNNING';
CREATE INDEX run_queue ON run (environment_id, created_at) WHERE state = 'QUEUED';
CREATE INDEX run_lease ON run (lease_until) WHERE state = 'RUNNING';

-- Ordered history, partitioned by the month the run was created in. That keeps (run, attempt, seq) unique, which is
-- what makes a resent event harmless.
CREATE TABLE run_event (
    id             bigint GENERATED ALWAYS AS IDENTITY,
    run_id         uuid NOT NULL,
    attempt        int  NOT NULL,
    seq            int  NOT NULL,
    run_created_at timestamptz NOT NULL,
    workspace_id   uuid NOT NULL,
    type           text NOT NULL,
    store          text,
    message        text NOT NULL,
    data           jsonb,
    at             timestamptz NOT NULL,
    PRIMARY KEY (run_id, attempt, seq, run_created_at),
    FOREIGN KEY (run_id, workspace_id) REFERENCES run (id, workspace_id) ON DELETE CASCADE
) PARTITION BY RANGE (run_created_at);
CREATE INDEX run_event_tail ON run_event (run_id, id);

CREATE TABLE finding (
    run_id         uuid NOT NULL,
    workspace_id   uuid NOT NULL,
    rule           int  NOT NULL,
    title          text NOT NULL,
    store          text NOT NULL,
    users_affected int  NOT NULL,
    cause          text NOT NULL,
    fix            text NOT NULL,
    examples       jsonb NOT NULL,
    PRIMARY KEY (run_id, rule, store),
    FOREIGN KEY (run_id, workspace_id) REFERENCES run (id, workspace_id) ON DELETE CASCADE
);

CREATE TABLE audit_log (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    account_id   uuid,
    action       text NOT NULL,
    detail       text NOT NULL,
    at           timestamptz NOT NULL DEFAULT now()
);

-- One row: the key that signs jobs.
CREATE TABLE server_key (
    only_one    boolean PRIMARY KEY DEFAULT true CHECK (only_one),
    private_key text NOT NULL,
    public_key  text NOT NULL
);

---- Row-level security on every workspace table --------------------------------------------------------------

ALTER TABLE workspace   ENABLE ROW LEVEL SECURITY;
ALTER TABLE member      ENABLE ROW LEVEL SECURITY;
ALTER TABLE app         ENABLE ROW LEVEL SECURITY;
ALTER TABLE environment ENABLE ROW LEVEL SECURITY;
ALTER TABLE runner      ENABLE ROW LEVEL SECURITY;
ALTER TABLE run         ENABLE ROW LEVEL SECURITY;
ALTER TABLE run_event   ENABLE ROW LEVEL SECURITY;
ALTER TABLE finding     ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_log   ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant ON member      USING (workspace_id = current_workspace());
CREATE POLICY own    ON member      FOR SELECT USING (account_id = current_account());
CREATE POLICY tenant ON workspace   USING (id = current_workspace());
CREATE POLICY own    ON workspace   FOR SELECT USING (EXISTS (SELECT 1 FROM member m
                                        WHERE m.workspace_id = workspace.id AND m.account_id = current_account()));
CREATE POLICY tenant ON app         USING (workspace_id = current_workspace());
CREATE POLICY tenant ON environment USING (workspace_id = current_workspace());
CREATE POLICY tenant ON runner      USING (workspace_id = current_workspace());
CREATE POLICY tenant ON run         USING (workspace_id = current_workspace());
CREATE POLICY tenant ON run_event   USING (workspace_id = current_workspace());
CREATE POLICY tenant ON finding     USING (workspace_id = current_workspace());
CREATE POLICY tenant ON audit_log   USING (workspace_id = current_workspace());

---- The few things that must look across workspaces, each as narrow as it can be -----------------------------

-- A runner's request names only the runner; its workspace has to be found before it can be set.
CREATE FUNCTION pod_runner_identity(runner_id uuid)
    RETURNS TABLE (workspace_id uuid, environment_id uuid, public_key text)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT r.workspace_id, r.environment_id, r.public_key FROM runner r
    WHERE r.id = runner_id AND r.public_key IS NOT NULL $$;

CREATE FUNCTION pod_runner_by_registration(token_hash text)
    RETURNS TABLE (runner_id uuid, workspace_id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT r.id, r.workspace_id FROM runner r
    WHERE r.registration_token_hash = token_hash AND r.registration_expires_at > now() $$;

CREATE FUNCTION pod_expired_leases()
    RETURNS TABLE (run_id uuid, workspace_id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT r.id, r.workspace_id FROM run r WHERE r.state = 'RUNNING' AND r.lease_until < now() $$;

-- Partitions are reached only through run_event: nothing is granted on them, so they cannot be read around the
-- policy.
CREATE FUNCTION pod_ensure_event_partition(of_time timestamptz) RETURNS void
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS
$$
DECLARE
    first timestamp := date_trunc('month', of_time AT TIME ZONE 'UTC');
    name  text := 'run_event_' || to_char(first, 'YYYY_MM');
BEGIN
    IF to_regclass(name) IS NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(name));
        EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF run_event FOR VALUES FROM (%L) TO (%L)',
                       name, first AT TIME ZONE 'UTC', (first + interval '1 month') AT TIME ZONE 'UTC');
    END IF;
END
$$;

REVOKE ALL ON FUNCTION pod_runner_identity(uuid), pod_runner_by_registration(text), pod_expired_leases(),
    pod_ensure_event_partition(timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION pod_runner_identity(uuid), pod_runner_by_registration(text), pod_expired_leases(),
    pod_ensure_event_partition(timestamptz) TO pod_server_app;

GRANT USAGE ON SCHEMA public TO pod_server_app;
GRANT SELECT, INSERT, UPDATE ON account TO pod_server_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON workspace, member, app, environment, runner, run, finding TO pod_server_app;
GRANT SELECT, INSERT ON run_event, audit_log, server_key TO pod_server_app;   -- history is only added to
