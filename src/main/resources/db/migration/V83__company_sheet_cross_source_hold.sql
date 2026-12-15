-- New cross-source copies are isolated drafts, never automatically publishable.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_draft_rows
    ADD COLUMN hold_reason varchar(40),
    ADD CONSTRAINT ck_company_sheet_draft_hold_reason
        CHECK (hold_reason IS NULL OR hold_reason = 'CROSS_SOURCE_DUPLICATE');

CREATE FUNCTION public.company_sheet_held_post_job_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.company_sheet_draft_rows d
               WHERE d.post_id=NEW.post_id AND d.hold_reason IS NOT NULL) THEN
        RAISE EXCEPTION 'Company Sheet duplicate held for reconciliation' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_company_sheet_held_post_job_guard
BEFORE INSERT OR UPDATE OF post_id ON public.publishing_jobs
FOR EACH ROW EXECUTE FUNCTION public.company_sheet_held_post_job_guard();
CREATE TRIGGER trg_company_sheet_held_post_group_guard
BEFORE INSERT OR UPDATE OF post_id ON public.group_publishing_tasks
FOR EACH ROW EXECUTE FUNCTION public.company_sheet_held_post_job_guard();
