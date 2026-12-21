-- Additive isolated pilot. Existing accounts, jobs and sheets are not changed.
CREATE TABLE instagram_accounts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    external_id varchar(64) NOT NULL,
    username varchar(255) NOT NULL,
    token_cipher text,
    expires_at timestamptz,
    state varchar(20) NOT NULL CHECK (state IN ('CONNECTED','HOLD','DISCONNECTED')),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, external_id),
    UNIQUE (workspace_id, id)
);

CREATE TABLE instagram_pilot_jobs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL,
    account_id uuid NOT NULL,
    post_id uuid NOT NULL, -- immutable reference for audit; no cascade from legacy posts
    caption text NOT NULL,
    media_url text NOT NULL,
    media_type varchar(8) NOT NULL CHECK (media_type IN ('IMAGE','VIDEO')),
    state varchar(24) NOT NULL CHECK (state IN
      ('PREPARING','CONTAINER_CREATED','READY','PUBLISHING','PUBLISHED','FAILED','NEEDS_REVIEW')),
    container_id varchar(64),
    external_id varchar(64),
    permalink text,
    detail varchar(300),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY(workspace_id,account_id) REFERENCES instagram_accounts(workspace_id,id) ON DELETE CASCADE,
    UNIQUE(account_id,post_id),
    CHECK (state NOT IN ('CONTAINER_CREATED','READY','PUBLISHING','PUBLISHED') OR container_id IS NOT NULL),
    CHECK (state <> 'PUBLISHED' OR external_id IS NOT NULL)
);
-- One outstanding publication per account. Unknown outcomes cannot be retried.
CREATE UNIQUE INDEX instagram_one_active_job
    ON instagram_pilot_jobs(account_id)
    WHERE state IN ('PREPARING','CONTAINER_CREATED','READY','PUBLISHING','NEEDS_REVIEW');
CREATE INDEX instagram_jobs_workspace_idx ON instagram_pilot_jobs(workspace_id,created_at DESC);
