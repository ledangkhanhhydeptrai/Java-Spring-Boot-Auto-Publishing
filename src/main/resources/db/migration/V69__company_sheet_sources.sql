-- Additive registry only. No changes to legacy Sheets, accounts, jobs or workers.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_sources (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES public.workspaces(id) ON DELETE CASCADE,
    brand_name varchar(120) NOT NULL CHECK (length(btrim(brand_name)) > 0),
    spreadsheet_id varchar(200) NOT NULL CHECK (spreadsheet_id ~ '^[A-Za-z0-9_-]{20,200}$'),
    tab_gid integer NOT NULL CHECK (tab_gid >= 0),
    tab_name varchar(80) NOT NULL CHECK (length(btrim(tab_name)) > 0),
    priority integer NOT NULL DEFAULT 100 CHECK (priority >= 0),
    desired_enabled boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_company_sheet_source UNIQUE (workspace_id, spreadsheet_id, tab_gid)
);
CREATE INDEX ix_company_sheet_source_order
    ON public.company_sheet_sources(workspace_id, priority, created_at, id);
