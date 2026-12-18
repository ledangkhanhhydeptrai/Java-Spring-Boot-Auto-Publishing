-- Optional workspace/Brand-level Threads pacing override. Existing V84 goals remain unchanged.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_brand_intervals (
    workspace_id uuid NOT NULL REFERENCES public.workspaces(id) ON DELETE CASCADE,
    brand_name varchar(120) NOT NULL CHECK (length(btrim(brand_name)) BETWEEN 1 AND 120),
    gap_minutes integer NOT NULL CHECK (gap_minutes BETWEEN 1 AND 1440),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, brand_name)
);
