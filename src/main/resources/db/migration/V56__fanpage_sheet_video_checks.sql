-- Add with the next unused Flyway migration version. Read-only verifier throttle; no publication evidence.
CREATE TABLE IF NOT EXISTS facebook_sheet_video_checks (
  job_id uuid NOT NULL REFERENCES publishing_jobs(id) ON DELETE CASCADE,
  attempt_number integer NOT NULL CHECK (attempt_number > 0),
  last_checked_at timestamptz NOT NULL,
  PRIMARY KEY(job_id,attempt_number)
);
