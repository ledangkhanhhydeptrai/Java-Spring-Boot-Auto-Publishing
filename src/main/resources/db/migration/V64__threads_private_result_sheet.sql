-- Opt-in, independently authorized result files. No changes to source connections or jobs.
CREATE TABLE public.threads_private_result_sheets (
    connection_id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL,
    owner_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    generation uuid NOT NULL,
    state varchar(24) NOT NULL CHECK (state IN ('PENDING','READY','CREATING','ACTIVE','DISCONNECTED','REAUTH_REQUIRED','CREATE_UNKNOWN')),
    state_hash varchar(64),
    verifier_cipher text,
    state_expires_at timestamptz,
    refresh_cipher text,
    result_spreadsheet_id varchar(150) UNIQUE,
    last_hash varchar(64),
    last_synced_at timestamptz,
    last_rows integer NOT NULL DEFAULT 0 CHECK (last_rows BETWEEN 0 AND 10000),
    last_error varchar(240),
    next_sync_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT fk_tprs_connection_workspace FOREIGN KEY (connection_id,workspace_id)
        REFERENCES public.google_sheet_connections(id,workspace_id) ON DELETE CASCADE,
    CONSTRAINT ck_tprs_pending CHECK (
        (state='PENDING' AND state_hash IS NOT NULL AND verifier_cipher IS NOT NULL AND state_expires_at IS NOT NULL)
        OR (state<>'PENDING' AND state_hash IS NULL AND verifier_cipher IS NULL AND state_expires_at IS NULL)),
    CONSTRAINT ck_tprs_refresh CHECK (
        (state IN ('READY','CREATING','ACTIVE') AND refresh_cipher IS NOT NULL)
        OR (state NOT IN ('READY','CREATING','ACTIVE') AND refresh_cipher IS NULL)),
    CONSTRAINT ck_tprs_result CHECK (state<>'ACTIVE' OR result_spreadsheet_id IS NOT NULL),
    CONSTRAINT ck_tprs_create CHECK (state NOT IN ('READY','CREATING','CREATE_UNKNOWN') OR result_spreadsheet_id IS NULL)
);
CREATE INDEX idx_tprs_due ON public.threads_private_result_sheets(next_sync_at, connection_id) WHERE state='ACTIVE';
