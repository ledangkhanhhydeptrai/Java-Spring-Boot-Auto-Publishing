-- A:Y has one result link/time/status; a registered tab must have one target.
-- Existing V243 registries were Threads-only, so preserve their behavior.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_sources
    ADD COLUMN target_platform varchar(32) NOT NULL DEFAULT 'THREADS',
    ADD CONSTRAINT ck_company_sheet_target_platform CHECK (target_platform IN ('THREADS','FACEBOOK_PAGE'));
CREATE INDEX ix_company_sheet_source_platform_order
    ON public.company_sheet_sources(workspace_id,target_platform,priority,created_at,id);

-- While Fanpage dispatcher/writeback is not integrated, do not let any old
-- scheduling API or direct job insert publish new Fanpage company drafts.
-- Also prevent a Threads company row from being routed to a different platform.
CREATE FUNCTION public.company_sheet_job_platform_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    target varchar(32);
    source_workspace uuid;
    account_platform varchar(32);
    account_workspace uuid;
BEGIN
    SELECT s.target_platform,s.workspace_id INTO target,source_workspace
    FROM public.company_sheet_draft_rows d JOIN public.company_sheet_sources s ON s.id=d.source_id
    WHERE d.post_id=NEW.post_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF target='FACEBOOK_PAGE' THEN
        RAISE EXCEPTION 'Company Fanpage dispatch is not integrated; retain DRAFT' USING ERRCODE='23514';
    END IF;
    SELECT a.platform,a.workspace_id INTO account_platform,account_workspace
    FROM public.social_accounts a WHERE a.id=NEW.social_account_id;
    IF target IS DISTINCT FROM account_platform OR source_workspace IS DISTINCT FROM account_workspace THEN
        RAISE EXCEPTION 'Company Sheet destination does not match source' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_company_sheet_job_platform_guard
BEFORE INSERT OR UPDATE OF post_id,social_account_id ON public.publishing_jobs
FOR EACH ROW EXECUTE FUNCTION public.company_sheet_job_platform_guard();

-- No Company Sheet Group receipt path yet: do not admit a Group task for an
-- A:Y draft via old planning APIs. Legacy posts have no company binding.
CREATE FUNCTION public.company_sheet_group_task_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.company_sheet_draft_rows WHERE post_id=NEW.post_id) THEN
        RAISE EXCEPTION 'Company Sheet Group dispatch is not integrated' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_company_sheet_group_task_guard
BEFORE INSERT OR UPDATE OF post_id,facebook_group_id ON public.group_publishing_tasks
FOR EACH ROW EXECUTE FUNCTION public.company_sheet_group_task_guard();
