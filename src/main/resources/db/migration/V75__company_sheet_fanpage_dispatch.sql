-- Keep V74 intact; enable only the scoped company Fanpage creation transaction.
SET LOCAL lock_timeout = '5s';
CREATE OR REPLACE FUNCTION public.company_sheet_job_platform_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    target varchar(32);
    source_workspace uuid;
    account_platform varchar(32);
    account_workspace uuid;
BEGIN
    IF TG_OP='UPDATE' THEN
        IF NEW.post_id IS NOT DISTINCT FROM OLD.post_id AND NEW.social_account_id IS NOT DISTINCT FROM OLD.social_account_id THEN RETURN NEW; END IF;
        IF EXISTS(SELECT 1 FROM public.company_sheet_draft_rows WHERE post_id=OLD.post_id) THEN
            RAISE EXCEPTION 'Cannot reroute a company Sheet job' USING ERRCODE='23514';
        END IF;
    END IF;
    SELECT s.target_platform,s.workspace_id INTO target,source_workspace
    FROM public.company_sheet_draft_rows d JOIN public.company_sheet_sources s ON s.id=d.source_id
    WHERE d.post_id=NEW.post_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF target='FACEBOOK_PAGE' AND (TG_OP<>'INSERT' OR current_setting('app.company_sheet_fanpage_dispatch',true) IS DISTINCT FROM 'on') THEN
        RAISE EXCEPTION 'Use scoped company Fanpage dispatcher' USING ERRCODE='23514';
    END IF;
    SELECT a.platform,a.workspace_id INTO account_platform,account_workspace FROM public.social_accounts a WHERE a.id=NEW.social_account_id;
    IF target IS DISTINCT FROM account_platform OR source_workspace IS DISTINCT FROM account_workspace THEN
        RAISE EXCEPTION 'Company Sheet destination does not match source' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
