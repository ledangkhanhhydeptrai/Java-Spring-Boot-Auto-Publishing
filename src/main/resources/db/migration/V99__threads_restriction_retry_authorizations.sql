CREATE TABLE public.threads_restriction_retry_authorizations (
    job_id uuid NOT NULL
        REFERENCES public.publishing_jobs(id)
        ON DELETE CASCADE,

    attempt_number integer NOT NULL
        CHECK (attempt_number BETWEEN 1 AND 2),

    recovery_id uuid NOT NULL
        REFERENCES public.threads_restriction_recoveries(id)
        ON DELETE RESTRICT,

    authorized_at timestamptz NOT NULL
        DEFAULT clock_timestamp(),

    PRIMARY KEY (job_id, attempt_number)
);

CREATE INDEX threads_restriction_retry_recovery_idx
    ON public.threads_restriction_retry_authorizations (
        recovery_id
    );