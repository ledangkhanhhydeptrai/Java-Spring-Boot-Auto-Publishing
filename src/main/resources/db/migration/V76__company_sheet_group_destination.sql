-- Group targets only; no Group task creation or dispatch authorization.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.facebook_groups ADD CONSTRAINT uq_company_group_workspace_id UNIQUE (workspace_id,id);
ALTER TABLE public.company_sheet_sources
    ADD COLUMN facebook_group_id uuid,
    DROP CONSTRAINT ck_company_sheet_target_platform,
    ADD CONSTRAINT ck_company_sheet_target_platform CHECK (target_platform IN ('THREADS','FACEBOOK_PAGE','FACEBOOK_GROUP')),
    ADD CONSTRAINT ck_company_sheet_group_destination CHECK ((target_platform='FACEBOOK_GROUP') = (facebook_group_id IS NOT NULL)),
    ADD CONSTRAINT fk_company_sheet_group_workspace FOREIGN KEY (workspace_id,facebook_group_id)
        REFERENCES public.facebook_groups(workspace_id,id);
-- Keep the V74 Group task guard intact. Never route company Group sources through publishing_jobs.
