-- Which fields of an environment's stores hold personal data. A runner suggests them; a person decides. Names only:
-- the values the suggestion was made from never leave the runner.
CREATE TABLE data_map (
    environment_id uuid NOT NULL,
    workspace_id   uuid NOT NULL,
    store          text NOT NULL,
    type           text NOT NULL,   -- the table, collection, index or topic
    field          text NOT NULL,
    category       text NOT NULL,   -- empty when only the model picked the field
    source         text NOT NULL CHECK (source IN ('rules', 'model')),
    score          real NOT NULL,
    status         text NOT NULL DEFAULT 'suggested' CHECK (status IN ('suggested', 'confirmed', 'rejected')),
    decided_by     uuid REFERENCES account (id),
    decided_at     timestamptz,
    PRIMARY KEY (environment_id, store, type, field),
    FOREIGN KEY (environment_id, workspace_id) REFERENCES environment (id, workspace_id) ON DELETE CASCADE
);

ALTER TABLE data_map ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant ON data_map USING (workspace_id = current_workspace());
GRANT SELECT, INSERT, UPDATE, DELETE ON data_map TO pod_server_app;
