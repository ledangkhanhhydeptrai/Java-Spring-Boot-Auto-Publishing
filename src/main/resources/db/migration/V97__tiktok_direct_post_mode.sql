
ALTER TABLE public.tiktok_draft_jobs
    ADD COLUMN publish_mode VARCHAR(20)
    NOT NULL DEFAULT 'INBOX';

ALTER TABLE public.tiktok_draft_jobs
    ADD CONSTRAINT tiktok_jobs_publish_mode_check
    CHECK (publish_mode IN ('INBOX', 'DIRECT_POST'));
