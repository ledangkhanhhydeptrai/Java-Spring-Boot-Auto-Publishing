-- Optional exclusive account assignments for Company Sheet Threads.
-- An empty table leaves the approved workspace-pool behavior unchanged.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_brand_accounts (
    workspace_id uuid NOT NULL REFERENCES public.workspaces(id) ON DELETE CASCADE,
    brand_name varchar(120) NOT NULL CHECK (length(btrim(brand_name)) BETWEEN 1 AND 120),
    external_account_id varchar(255) NOT NULL CHECK (external_account_id ~ '^[0-9]+$'),
    assigned_by uuid NOT NULL REFERENCES public.users(id),
    assigned_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, external_account_id)
);
CREATE INDEX company_sheet_brand_accounts_brand_idx
    ON public.company_sheet_brand_accounts (workspace_id, brand_name);
