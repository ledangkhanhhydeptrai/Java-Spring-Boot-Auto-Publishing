-- Explicit opt-in, one run per workspace/tab. No automatic activation by migration.
CREATE TABLE threads_sheet_auto_runs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id UUID NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    connection_id UUID NOT NULL REFERENCES google_sheet_connections(id) ON DELETE CASCADE,
    account_id UUID NOT NULL REFERENCES social_accounts(id) ON DELETE CASCADE,
    actor_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    state VARCHAR(24) NOT NULL CHECK (state IN ('QUEUED','PREPARING','RUNNING','PAUSED','FAILED','COMPLETED')),
    message TEXT NOT NULL DEFAULT '',
    scanned INTEGER NOT NULL DEFAULT 0,
    skipped INTEGER NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(workspace_id,connection_id)
);
CREATE INDEX idx_threads_sheet_auto_state ON threads_sheet_auto_runs(state,updated_at);
CREATE TABLE threads_sheet_auto_jobs (
    job_id UUID PRIMARY KEY REFERENCES publishing_jobs(id) ON DELETE CASCADE,
    run_id UUID NOT NULL REFERENCES threads_sheet_auto_runs(id) DEFERRABLE INITIALLY DEFERRED,
    import_id UUID NOT NULL REFERENCES excel_imports(id) DEFERRABLE INITIALLY DEFERRED,
    source_row INTEGER NOT NULL CHECK(source_row >= 2),
    row_hash TEXT NOT NULL,
    content TEXT NOT NULL,
    media_hash TEXT NOT NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_threads_sheet_auto_jobs_run ON threads_sheet_auto_jobs(run_id);
