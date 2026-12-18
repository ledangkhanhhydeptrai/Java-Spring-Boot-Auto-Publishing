-- Company-managed static network routes; proxy credentials remain outside the DB.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.threads_egress_bindings (
    account_id uuid PRIMARY KEY REFERENCES public.social_accounts(id) ON DELETE CASCADE,
    proxy_key varchar(80) NOT NULL CHECK (proxy_key ~ '^[A-Za-z0-9_-]{1,80}$'),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX threads_egress_bindings_proxy_idx ON public.threads_egress_bindings(proxy_key);
