-- Additive schema only. Does not activate a run, create tasks or change existing data.
CREATE TABLE group_sheet_auto_runs (
    connection_id UUID PRIMARY KEY REFERENCES google_sheet_connections(id) ON DELETE CASCADE,
    workspace_id UUID NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    facebook_group_id UUID NOT NULL UNIQUE REFERENCES facebook_groups(id) ON DELETE CASCADE,
    actor_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    generation UUID NOT NULL,
    sheet_url TEXT NOT NULL,
    account_id VARCHAR(128),
    state VARCHAR(24) NOT NULL CHECK (state IN ('QUEUED','RUNNING','PAUSED','FAILED','COMPLETED')),
    message TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE group_sheet_auto_items (
    task_id UUID PRIMARY KEY REFERENCES group_publishing_tasks(id) ON DELETE CASCADE,
    connection_id UUID NOT NULL REFERENCES group_sheet_auto_runs(connection_id) ON DELETE CASCADE,
    sheet_hash CHAR(64) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX group_sheet_auto_items_connection_idx ON group_sheet_auto_items(connection_id);
