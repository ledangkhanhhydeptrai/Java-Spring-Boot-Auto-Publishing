-- Explicit operator-verified delegation. Keep the original unique direct grant.
SET LOCAL lock_timeout = '5s';
CREATE TABLE drive_workspace_shared_roots (
 source_workspace_id uuid NOT NULL,
 root_id varchar(200) NOT NULL,
 target_workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
 granted_at timestamptz NOT NULL DEFAULT now(),
 revoked_at timestamptz,
 PRIMARY KEY(source_workspace_id,root_id,target_workspace_id),
 FOREIGN KEY(source_workspace_id,root_id) REFERENCES drive_workspace_root_requests(workspace_id,root_id) ON DELETE CASCADE,
 CHECK(source_workspace_id<>target_workspace_id),
 CHECK(revoked_at IS NULL OR revoked_at>=granted_at)
);
CREATE INDEX drive_workspace_shared_roots_target ON drive_workspace_shared_roots(target_workspace_id,root_id);
