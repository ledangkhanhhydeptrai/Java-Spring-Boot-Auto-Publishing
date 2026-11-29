-- Opt-in control for an existing explicitly configured Fanpage pilot. No jobs are created.
CREATE TABLE public.fanpage_pilot_control (
    run_id UUID PRIMARY KEY REFERENCES public.facebook_bulk_runs(id) ON DELETE CASCADE,
    connection_id UUID NOT NULL,
    workspace_id UUID NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    FOREIGN KEY(connection_id,workspace_id) REFERENCES public.google_sheet_connections(id,workspace_id) ON DELETE CASCADE
);
