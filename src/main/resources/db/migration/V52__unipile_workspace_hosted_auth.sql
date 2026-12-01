CREATE TABLE group_unipile_workspace_scopes (
    workspace_id UUID PRIMARY KEY REFERENCES workspaces(id) ON DELETE CASCADE,
    scope_id VARCHAR(128) NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, scope_id)
);
ALTER TABLE group_unipile_accounts ADD COLUMN provider_scope_id VARCHAR(128);
ALTER TABLE group_unipile_accounts ADD CONSTRAINT group_unipile_account_scope_fk
    FOREIGN KEY (workspace_id, provider_scope_id) REFERENCES group_unipile_workspace_scopes(workspace_id, scope_id);
CREATE TABLE group_unipile_connect_sessions (
    state UUID PRIMARY KEY,
    workspace_id UUID NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    actor_id UUID NOT NULL,
    completed_account_id VARCHAR(128),
    expires_at TIMESTAMPTZ NOT NULL
);
