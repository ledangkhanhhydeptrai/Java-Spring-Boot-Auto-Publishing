-- Nullable distinguishes pre-migration rows from a captured empty B cell.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_draft_rows ADD COLUMN subject text;
