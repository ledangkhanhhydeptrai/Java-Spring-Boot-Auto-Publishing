-- Opt-in background draft discovery. No changes to existing publishing jobs.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_discovery (
    source_id uuid PRIMARY KEY REFERENCES public.company_sheet_sources(id) ON DELETE CASCADE,
    actor_user_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    auto_enabled boolean NOT NULL DEFAULT false,
    next_row integer NOT NULL DEFAULT 2 CHECK (next_row BETWEEN 2 AND 10001),
    next_due_at timestamptz NOT NULL DEFAULT now(),
    lease_token uuid,
    lease_until timestamptz,
    last_scan_at timestamptz,
    last_cycle_at timestamptz,
    last_state varchar(40) NOT NULL DEFAULT 'IDLE',
    last_page_imported integer NOT NULL DEFAULT 0 CHECK (last_page_imported >= 0),
    last_scan_limit_reached boolean NOT NULL DEFAULT false,
    consecutive_errors integer NOT NULL DEFAULT 0 CHECK (consecutive_errors >= 0),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);
CREATE INDEX ix_company_sheet_discovery_due ON public.company_sheet_discovery(next_due_at)
    WHERE auto_enabled=true;
