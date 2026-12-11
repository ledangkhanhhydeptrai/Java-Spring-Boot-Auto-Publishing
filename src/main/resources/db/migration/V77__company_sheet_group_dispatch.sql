-- Company Group tasks are created and claimed ONLY by the scoped dispatcher.
SET LOCAL lock_timeout = '5s';
CREATE TABLE public.company_sheet_group_tasks (
    task_id uuid PRIMARY KEY REFERENCES public.group_publishing_tasks(id) ON DELETE CASCADE,
    source_id uuid NOT NULL,
    source_row_number integer NOT NULL,
    media_snapshot text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(source_id,source_row_number),
    FOREIGN KEY(source_id,source_row_number) REFERENCES public.company_sheet_draft_rows(source_id,source_row_number) ON DELETE CASCADE
);
CREATE OR REPLACE FUNCTION public.company_sheet_group_task_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE src record;
BEGIN
    IF TG_OP='UPDATE' THEN
        IF EXISTS (SELECT 1 FROM public.company_sheet_draft_rows WHERE post_id=OLD.post_id) THEN
            IF NEW.post_id IS DISTINCT FROM OLD.post_id OR NEW.facebook_group_id IS DISTINCT FROM OLD.facebook_group_id THEN
                RAISE EXCEPTION 'Cannot reroute company Group task' USING ERRCODE='23514';
            END IF;
            IF NEW.status IS DISTINCT FROM OLD.status THEN
                IF OLD.status='READY' AND NEW.status='PROCESSING' THEN
                    IF current_setting('app.company_sheet_group_claim',true) IS DISTINCT FROM NEW.id::text THEN
                        RAISE EXCEPTION 'Use scoped company Group dispatcher' USING ERRCODE='23514';
                    END IF;
                ELSIF NOT (OLD.status='PROCESSING' AND NEW.status IN ('PUBLISHED','FAILED','NEEDS_REVIEW')) THEN
                    RAISE EXCEPTION 'Company Group task cannot be reset or reassigned' USING ERRCODE='23514';
                END IF;
            END IF;
            RETURN NEW;
        END IF;
    END IF;
    SELECT s.id,s.target_platform,s.facebook_group_id,s.workspace_id INTO src
    FROM public.company_sheet_draft_rows d JOIN public.company_sheet_sources s ON s.id=d.source_id WHERE d.post_id=NEW.post_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF TG_OP<>'INSERT' OR src.target_platform<>'FACEBOOK_GROUP' OR src.facebook_group_id IS DISTINCT FROM NEW.facebook_group_id
       OR current_setting('app.company_sheet_group_create',true) IS DISTINCT FROM src.id::text
       OR NEW.status<>'READY' OR NOT EXISTS(SELECT 1 FROM public.posts p WHERE p.id=NEW.post_id AND p.workspace_id=src.workspace_id AND p.approval_status='APPROVED') THEN
        RAISE EXCEPTION 'Use scoped company Group task creation' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
DROP TRIGGER trg_company_sheet_group_task_guard ON public.group_publishing_tasks;
CREATE TRIGGER trg_company_sheet_group_task_guard
BEFORE INSERT OR UPDATE OF post_id,facebook_group_id,status ON public.group_publishing_tasks
FOR EACH ROW EXECUTE FUNCTION public.company_sheet_group_task_guard();
