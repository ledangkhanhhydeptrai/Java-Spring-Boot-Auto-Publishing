ALTER TABLE public.tiktok_accounts
    ADD COLUMN publish_scope_granted BOOLEAN NOT NULL DEFAULT FALSE;
