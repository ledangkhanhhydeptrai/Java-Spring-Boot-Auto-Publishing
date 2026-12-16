-- Additive: one logical Company Sheet job, durable receipts for each physical Threads post.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_threads_parts (
    job_id uuid NOT NULL REFERENCES public.company_sheet_dispatch_jobs(job_id) ON DELETE RESTRICT,
    part_no integer NOT NULL CHECK (part_no > 0),
    body text NOT NULL CHECK (length(body) BETWEEN 1 AND 500),
    state varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','PROCESSING','PUBLISHED','REVIEW')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    attempt_number integer,
    external_post_id varchar(255),
    published_at timestamptz,
    PRIMARY KEY (job_id,part_no),
    UNIQUE (job_id,attempt_number),
    UNIQUE (external_post_id),
    CHECK ((attempts=0 AND attempt_number IS NULL AND state='PENDING') OR (attempts>0 AND attempt_number>0)),
    CHECK ((state='PUBLISHED' AND external_post_id IS NOT NULL AND external_post_id ~ '^[0-9]+$' AND published_at IS NOT NULL)
        OR (state<>'PUBLISHED' AND external_post_id IS NULL AND published_at IS NULL))
);
