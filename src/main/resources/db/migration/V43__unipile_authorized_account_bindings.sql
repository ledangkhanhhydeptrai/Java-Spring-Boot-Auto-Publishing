-- Explicit workspace-scoped authorization, no backfill and no task mutation.
CREATE TABLE group_unipile_accounts (
    workspace_id UUID NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    account_id VARCHAR(128) NOT NULL,
    display_name TEXT NOT NULL,
    provider_status VARCHAR(64) NOT NULL,
    provider_locked BOOLEAN NOT NULL,
    paused BOOLEAN NOT NULL DEFAULT FALSE,
    pause_reason VARCHAR(64),
    resume_after TIMESTAMPTZ,
    checked_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, account_id)
);
CREATE TABLE group_unipile_task_accounts (
    task_id UUID PRIMARY KEY REFERENCES group_publishing_tasks(id) ON DELETE CASCADE,
    workspace_id UUID NOT NULL,
    account_id VARCHAR(128) NOT NULL,
    approved_sha256 CHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (workspace_id, account_id) REFERENCES group_unipile_accounts(workspace_id, account_id) ON DELETE RESTRICT
);
