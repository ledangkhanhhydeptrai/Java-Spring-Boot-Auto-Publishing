-- Separate scoped dispatcher; no changes to the legacy scheduling tables.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_dispatch_jobs (
    job_id uuid PRIMARY KEY REFERENCES public.publishing_jobs(id) ON DELETE CASCADE,
    source_id uuid NOT NULL,
    source_row_number integer NOT NULL,
    media_snapshot text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_id, source_row_number),
    FOREIGN KEY(source_id,source_row_number) REFERENCES public.company_sheet_draft_rows(source_id,source_row_number) ON DELETE CASCADE
);
CREATE TABLE public.company_sheet_dispatch_status (
    source_id uuid PRIMARY KEY REFERENCES public.company_sheet_sources(id) ON DELETE CASCADE,
    live_enabled boolean NOT NULL DEFAULT false,
    actor_user_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    state varchar(50) NOT NULL,
    next_check_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
