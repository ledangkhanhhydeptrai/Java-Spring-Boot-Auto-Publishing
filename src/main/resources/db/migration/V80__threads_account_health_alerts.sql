-- Additive: one current incident per connected Threads account. No job changes.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.threads_account_health_alerts (
    account_id uuid PRIMARY KEY REFERENCES public.social_accounts(id) ON DELETE CASCADE,
    state varchar(32) NOT NULL CHECK (state IN ('AUTH_INVALID','ACCESS_DENIED','RECOVERED')),
    http_status integer,
    provider_code varchar(32),
    provider_subcode varchar(32),
    changed_at timestamptz NOT NULL DEFAULT now()
);
