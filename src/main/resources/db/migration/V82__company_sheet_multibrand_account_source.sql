-- Preserve all previously approved Sheet-mapping workspaces; shared account pool requires new explicit consent.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_multibrand_modes
    ADD COLUMN account_source text NOT NULL DEFAULT 'SHEET_MAPPING',
    ADD CONSTRAINT company_sheet_multibrand_account_source_check
        CHECK (account_source IN ('SHEET_MAPPING','WORKSPACE_POOL'));
