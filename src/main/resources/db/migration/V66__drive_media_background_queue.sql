SET LOCAL lock_timeout = '5s';
CREATE TABLE drive_media_background_runs (
 id uuid PRIMARY KEY,
 workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
 requested_by uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 last_claimed_at timestamptz NOT NULL DEFAULT now(),
 finished_at timestamptz,
 UNIQUE(id,workspace_id)
);
CREATE UNIQUE INDEX drive_media_background_one_active ON drive_media_background_runs(workspace_id) WHERE finished_at IS NULL;
CREATE TABLE drive_media_background_items (
 run_id uuid NOT NULL REFERENCES drive_media_background_runs(id) ON DELETE CASCADE,
 ordinal integer NOT NULL CHECK(ordinal>=0 AND ordinal<4000),
 source_url varchar(2048) NOT NULL,
 state varchar(16) NOT NULL DEFAULT 'QUEUED' CHECK(state IN ('QUEUED','RUNNING','READY','WAITING','FAILED')),
 note varchar(400),
 updated_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(run_id,ordinal)
);
CREATE INDEX drive_media_background_ready_queue ON drive_media_background_items(run_id,ordinal) WHERE state='QUEUED';
