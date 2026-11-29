-- Durable opt-in Fanpage orchestration. Does not create or publish jobs by itself.
CREATE TABLE fanpage_auto_start (
    workspace_id UUID NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    sheet_url TEXT NOT NULL,
    actor_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    state VARCHAR(24) NOT NULL CHECK (state IN ('QUEUED','PREPARING','RUNNING','PAUSED','COMPLETED','FAILED')),
    connection_id UUID REFERENCES google_sheet_connections(id) ON DELETE SET NULL,
    run_id UUID REFERENCES facebook_bulk_runs(id) ON DELETE SET NULL,
    message TEXT NOT NULL DEFAULT '',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (workspace_id, sheet_url)
);
CREATE INDEX idx_fanpage_auto_start_state ON fanpage_auto_start(state,updated_at);
