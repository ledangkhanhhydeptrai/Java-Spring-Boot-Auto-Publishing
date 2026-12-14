-- Explicit per-workspace opt-in. Existing workspaces keep Standard unless already globally mapped.
-- No UPDATE/DELETE to existing sources, jobs, receipts or accounts.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_multibrand_modes (
    workspace_id uuid PRIMARY KEY REFERENCES public.workspaces(id) ON DELETE CASCADE,
    enabled_by uuid REFERENCES public.users(id) ON DELETE SET NULL,
    enabled_at timestamptz NOT NULL DEFAULT now()
);
