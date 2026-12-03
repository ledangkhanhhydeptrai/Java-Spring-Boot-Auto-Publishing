-- Additive migration. Requires a migration-aware deployment procedure.
SET LOCAL lock_timeout = '5s';
CREATE TABLE drive_workspace_root_requests (
 workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
 root_id varchar(200) NOT NULL CHECK (root_id ~ '^[A-Za-z0-9_-]{10,200}$'),
 requested_by uuid NOT NULL,
 requested_at timestamptz NOT NULL DEFAULT now(),
 status varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REVOKED')),
 reviewed_at timestamptz,
 PRIMARY KEY(workspace_id,root_id),
 CHECK ((status='PENDING' AND reviewed_at IS NULL) OR (status<>'PENDING' AND reviewed_at IS NOT NULL))
);
CREATE UNIQUE INDEX drive_workspace_root_one_approved ON drive_workspace_root_requests(root_id) WHERE status='APPROVED';
