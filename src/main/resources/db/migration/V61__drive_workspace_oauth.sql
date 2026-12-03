-- Additive: no existing publishing or media table is altered.
SET LOCAL lock_timeout = '5s';
CREATE TABLE drive_workspace_oauth (
 workspace_id uuid PRIMARY KEY REFERENCES workspaces(id) ON DELETE CASCADE,
 generation uuid NOT NULL,
 connected_by uuid NOT NULL,
 status varchar(16) NOT NULL CHECK (status IN ('PENDING','CONNECTED','DISCONNECTED')),
 state_hash varchar(64),
 verifier_cipher text,
 state_expires_at timestamptz,
 refresh_cipher text,
 updated_at timestamptz NOT NULL DEFAULT now(),
 CHECK ((status='PENDING' AND state_hash IS NOT NULL AND verifier_cipher IS NOT NULL AND state_expires_at IS NOT NULL AND refresh_cipher IS NULL)
 OR (status='CONNECTED' AND state_hash IS NULL AND verifier_cipher IS NULL AND state_expires_at IS NULL AND refresh_cipher IS NOT NULL)
 OR (status='DISCONNECTED' AND state_hash IS NULL AND verifier_cipher IS NULL AND state_expires_at IS NULL AND refresh_cipher IS NULL))
);
