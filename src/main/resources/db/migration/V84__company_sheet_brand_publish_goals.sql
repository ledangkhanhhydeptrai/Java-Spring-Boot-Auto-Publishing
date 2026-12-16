-- Additive only. Existing sources continue with the 600-second default.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_brand_publish_goals (
    source_id uuid PRIMARY KEY REFERENCES public.company_sheet_sources(id) ON DELETE CASCADE,
    mode varchar(20) NOT NULL CHECK (mode IN ('POSTS_PER_DAY','FINISH_DAYS')),
    target integer NOT NULL CHECK (target BETWEEN 1 AND 1000000),
    remaining_at_scan integer NOT NULL CHECK (remaining_at_scan >= 0),
    gap_seconds integer NOT NULL CHECK (gap_seconds BETWEEN 600 AND 315360000),
    scanned_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
