-- Preserve all existing assignments; allow one identity in multiple brands.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_brand_accounts
    DROP CONSTRAINT company_sheet_brand_accounts_pkey,
    ADD PRIMARY KEY (workspace_id, external_account_id, brand_name);
