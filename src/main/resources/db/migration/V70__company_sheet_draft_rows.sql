-- Durable provenance for company Sheet drafts only; no legacy writeback/job integration.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_draft_rows (
    source_id uuid NOT NULL REFERENCES public.company_sheet_sources(id) ON DELETE CASCADE,
    source_row_number integer NOT NULL CHECK (source_row_number BETWEEN 2 AND 10001),
    fingerprint varchar(64) NOT NULL CHECK (fingerprint ~ '^[a-f0-9]{64}$'),
    post_id uuid UNIQUE REFERENCES public.posts(id) ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(source_id, source_row_number),
    UNIQUE(source_id, fingerprint)
);
-- A deleted post leaves a tombstone; do not automatically repost its original source row.
