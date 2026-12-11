-- Additive receipt ledger; no changes to legacy job states or publication tables.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_receipt_writeback (
    source_id uuid NOT NULL,
    source_row_number integer NOT NULL,
    job_id uuid NOT NULL,
    state varchar(20) NOT NULL CHECK (state IN ('WRITTEN','RETRY','REVIEW','AUTH_REQUIRED')),
    attempts integer NOT NULL CHECK (attempts >= 1),
    next_due_at timestamptz NOT NULL,
    written_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(source_id,source_row_number),
    FOREIGN KEY(source_id,source_row_number) REFERENCES public.company_sheet_draft_rows(source_id,source_row_number) ON DELETE CASCADE,
    CHECK ((state='WRITTEN')=(written_at IS NOT NULL))
);
CREATE INDEX ix_company_sheet_receipt_retry
    ON public.company_sheet_receipt_writeback(next_due_at) WHERE state='RETRY';
