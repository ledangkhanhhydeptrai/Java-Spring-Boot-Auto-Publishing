-- Preserve every source, draft, job and receipt. Relax only the two row-number checks.
-- Flyway runs this migration transactionally on PostgreSQL.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_draft_rows
    DROP CONSTRAINT company_sheet_draft_rows_source_row_number_check,
    ADD CONSTRAINT company_sheet_draft_rows_source_row_number_check CHECK (source_row_number >= 2);
ALTER TABLE public.company_sheet_discovery
    DROP CONSTRAINT company_sheet_discovery_next_row_check,
    ADD CONSTRAINT company_sheet_discovery_next_row_check CHECK (next_row >= 2);
