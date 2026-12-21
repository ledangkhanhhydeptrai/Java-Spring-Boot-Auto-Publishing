-- Isolated, additive TikTok draft pilot. No legacy queue, post or sheet modifications.
CREATE TABLE tiktok_oauth_states (
    state_hash char(64) PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    client_key varchar(128) NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX tiktok_oauth_expiry_idx ON tiktok_oauth_states(expires_at);

CREATE TABLE tiktok_accounts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    client_key varchar(128) NOT NULL,
    open_id varchar(255) NOT NULL,
    display_name varchar(255) NOT NULL,
    access_cipher text,
    refresh_cipher text,
    access_expires_at timestamptz,
    refresh_expires_at timestamptz,
    state varchar(20) NOT NULL CHECK (state IN ('CONNECTED','HOLD','DISCONNECTED')),
    detail varchar(300),
    posting_restricted boolean NOT NULL DEFAULT false,
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (client_key,open_id),
    UNIQUE (workspace_id,id),
    CHECK (state <> 'CONNECTED' OR
      (access_cipher IS NOT NULL AND refresh_cipher IS NOT NULL AND access_expires_at IS NOT NULL AND refresh_expires_at IS NOT NULL)),
    CHECK (state <> 'DISCONNECTED' OR (access_cipher IS NULL AND refresh_cipher IS NULL))
);
CREATE INDEX tiktok_accounts_workspace_idx ON tiktok_accounts(workspace_id,client_key);

CREATE TABLE tiktok_draft_jobs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL,
    account_id uuid NOT NULL,
    file_name varchar(255) NOT NULL,
    file_sha256 char(64) NOT NULL,
    file_size bigint NOT NULL CHECK (file_size > 0 AND file_size <= 20971520),
    state varchar(24) NOT NULL CHECK (state IN ('INITIALIZING','UPLOADING','PROCESSING','INBOX','PUBLISHED','FAILED','NEEDS_REVIEW')),
    publish_id varchar(64),
    detail varchar(300),
    last_checked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (workspace_id,account_id) REFERENCES tiktok_accounts(workspace_id,id) ON DELETE CASCADE,
    UNIQUE (account_id,file_sha256),
    UNIQUE (account_id,publish_id),
    CHECK (state NOT IN ('UPLOADING','PROCESSING','INBOX','PUBLISHED') OR publish_id IS NOT NULL)
);
CREATE UNIQUE INDEX tiktok_one_inflight_idx ON tiktok_draft_jobs(account_id)
    WHERE state IN ('INITIALIZING','UPLOADING');
CREATE INDEX tiktok_jobs_workspace_idx ON tiktok_draft_jobs(workspace_id,created_at DESC);
CREATE INDEX tiktok_jobs_account_created_idx ON tiktok_draft_jobs(account_id,created_at DESC);
