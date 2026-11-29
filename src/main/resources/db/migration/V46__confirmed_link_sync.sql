-- Explicit per-Sheet opt-in. Existing connections remain paused by default.
CREATE TABLE public.confirmed_link_sync (
    connection_id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    revision BIGINT NOT NULL DEFAULT 0,
    cursor_row INTEGER NOT NULL DEFAULT 1 CHECK (cursor_row BETWEEN 1 AND 10001),
    last_run_at TIMESTAMPTZ,
    last_state VARCHAR(40) NOT NULL DEFAULT 'NOT_RUN',
    last_hi_written INTEGER NOT NULL DEFAULT 0,
    last_l_written INTEGER NOT NULL DEFAULT 0,
    last_conflicts INTEGER NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    FOREIGN KEY (connection_id, workspace_id)
        REFERENCES public.google_sheet_connections(id, workspace_id) ON DELETE CASCADE
);
CREATE INDEX idx_confirmed_link_sync_due ON public.confirmed_link_sync (last_run_at, connection_id) WHERE enabled;
