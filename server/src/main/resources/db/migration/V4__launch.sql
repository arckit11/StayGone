-- Run numbers, nightly schedules, a choice of alerts and what the screens need to know about watching.

-- A number per workspace, so that people can say "run 14".
ALTER TABLE workspace ADD COLUMN last_run_number int NOT NULL DEFAULT 0;
ALTER TABLE run ADD COLUMN number int;
UPDATE run SET number = n.number
  FROM (SELECT id, row_number() OVER (PARTITION BY workspace_id ORDER BY created_at, id) AS number FROM run) n
 WHERE run.id = n.id;
UPDATE workspace w SET last_run_number = coalesce((SELECT max(number) FROM run r WHERE r.workspace_id = w.id), 0);
ALTER TABLE run ALTER COLUMN number SET NOT NULL;

ALTER TABLE workspace ADD COLUMN alert_events text NOT NULL DEFAULT 'user-returned,run-broken';
ALTER TABLE runner ADD COLUMN offline_alerted boolean NOT NULL DEFAULT false;
ALTER TABLE environment ADD COLUMN watch_every int;    -- seconds between looks, as the runner says
ALTER TABLE environment ADD COLUMN watch_keep text;    -- how long a user stays on the runner's list
ALTER TABLE watch_result ADD COLUMN added_at timestamptz;

CREATE TABLE schedule (
    environment_id uuid PRIMARY KEY,
    workspace_id   uuid NOT NULL,
    created_by     uuid NOT NULL REFERENCES account (id),
    scenarios      text NOT NULL,
    mode           text NOT NULL,
    users          int  NOT NULL,
    deletes        int  NOT NULL,
    next_at        timestamptz NOT NULL,
    FOREIGN KEY (environment_id, workspace_id) REFERENCES environment (id, workspace_id) ON DELETE CASCADE
);
ALTER TABLE schedule ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant ON schedule USING (workspace_id = current_workspace());
GRANT SELECT, INSERT, UPDATE, DELETE ON schedule TO pod_server_app;

-- The scheduled jobs look across workspaces, and get only enough to open the right one.
CREATE FUNCTION pod_due_schedules()
    RETURNS TABLE (environment_id uuid, workspace_id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT s.environment_id, s.workspace_id FROM schedule s WHERE s.next_at <= now() ORDER BY s.next_at LIMIT 20 $$;

CREATE FUNCTION pod_offline_runners()
    RETURNS TABLE (runner_id uuid, workspace_id uuid)
    LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT r.id, r.workspace_id FROM runner r
    WHERE NOT r.offline_alerted AND r.last_seen < now() - interval '10 minutes' LIMIT 50 $$;

REVOKE ALL ON FUNCTION pod_due_schedules(), pod_offline_runners() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION pod_due_schedules(), pod_offline_runners() TO pod_server_app;
