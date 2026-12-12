-- Separate idempotency marker, not a successful publication receipt.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_failure_writeback (
    source_id uuid NOT NULL,
    source_row_number integer NOT NULL,
    job_id uuid NOT NULL,
    marked_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(source_id,source_row_number,job_id),
    FOREIGN KEY(source_id,source_row_number)
      REFERENCES public.company_sheet_draft_rows(source_id,source_row_number) ON DELETE CASCADE
);
