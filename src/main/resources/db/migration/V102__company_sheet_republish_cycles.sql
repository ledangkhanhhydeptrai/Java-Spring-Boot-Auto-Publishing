-- Keep original posts, jobs, receipts and source IDs. A republish is a new
-- source incarnation of the same workspace + physical tab, never a job reset.
SET LOCAL lock_timeout = '5s';
ALTER TABLE public.company_sheet_sources
    ADD COLUMN archived_at timestamptz,
    ADD COLUMN republish_root_id uuid,
    ADD COLUMN republish_cycle integer NOT NULL DEFAULT 1,
    ADD COLUMN republish_expected_rows integer,
    ADD CONSTRAINT ck_company_sheet_republish_cycle CHECK (
        (republish_cycle=1 AND republish_root_id IS NULL AND republish_expected_rows IS NULL)
        OR (republish_cycle>=2 AND republish_root_id IS NOT NULL
            AND republish_expected_rows IS NOT NULL AND republish_expected_rows BETWEEN 1 AND 10000)),
    ADD CONSTRAINT ck_company_sheet_archive_paused CHECK (archived_at IS NULL OR NOT desired_enabled),
    ADD CONSTRAINT ck_company_sheet_republish_threads CHECK ((archived_at IS NULL AND republish_cycle=1) OR target_platform='THREADS'),
    DROP CONSTRAINT uq_company_sheet_source;
CREATE UNIQUE INDEX uq_company_sheet_active_source
    ON public.company_sheet_sources(workspace_id,spreadsheet_id,tab_gid) WHERE archived_at IS NULL;
CREATE UNIQUE INDEX uq_company_sheet_republish_generation
    ON public.company_sheet_sources(workspace_id,(coalesce(republish_root_id,id)),republish_cycle);
CREATE INDEX ix_company_sheet_republish_lineage
    ON public.company_sheet_sources(workspace_id,(coalesce(republish_root_id,id)));

-- Defense in depth: stale clients cannot reactivate or mutate archived registry entries.
CREATE FUNCTION public.company_sheet_archive_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
    IF OLD.archived_at IS NOT NULL AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'Archived company sheet cycle is read-only' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_company_sheet_archive_guard BEFORE UPDATE ON public.company_sheet_sources
    FOR EACH ROW EXECUTE FUNCTION public.company_sheet_archive_guard();

CREATE FUNCTION public.company_sheet_archived_worker_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
BEGIN
    IF TG_OP='UPDATE' THEN
        IF NEW.source_id=OLD.source_id
           AND (to_jsonb(NEW)->>'auto_enabled') IS NOT DISTINCT FROM (to_jsonb(OLD)->>'auto_enabled')
           AND (to_jsonb(NEW)->>'live_enabled') IS NOT DISTINCT FROM (to_jsonb(OLD)->>'live_enabled') THEN
            RETURN NEW;
        END IF;
    END IF;
    IF (to_jsonb(NEW)->>'auto_enabled')::boolean IS TRUE
       OR (to_jsonb(NEW)->>'live_enabled')::boolean IS TRUE THEN
        PERFORM 1 FROM public.company_sheet_sources s WHERE s.id=NEW.source_id FOR SHARE;
        IF EXISTS (SELECT 1 FROM public.company_sheet_sources s
                   WHERE s.id=NEW.source_id AND s.archived_at IS NOT NULL) THEN
            RAISE EXCEPTION 'Archived company sheet cycle cannot run' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_company_sheet_archived_discovery BEFORE INSERT OR UPDATE ON public.company_sheet_discovery
    FOR EACH ROW EXECUTE FUNCTION public.company_sheet_archived_worker_guard();
CREATE TRIGGER trg_company_sheet_archived_dispatch BEFORE INSERT OR UPDATE ON public.company_sheet_dispatch_status
    FOR EACH ROW EXECUTE FUNCTION public.company_sheet_archived_worker_guard();

-- Preserve terminal receipts; prevent new jobs or retries of archived posts even
-- through a legacy job API. Existing published jobs may still be read.
CREATE FUNCTION public.company_sheet_archived_job_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE retired timestamptz;
BEGIN
    SELECT s.archived_at INTO retired FROM public.company_sheet_draft_rows d
      JOIN public.company_sheet_sources s ON s.id=d.source_id
      WHERE d.post_id=NEW.post_id FOR SHARE OF s;
    IF retired IS NOT NULL THEN
        RAISE EXCEPTION 'Archived company sheet post cannot be queued' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_company_sheet_archived_job_insert BEFORE INSERT ON public.publishing_jobs
    FOR EACH ROW EXECUTE FUNCTION public.company_sheet_archived_job_guard();
CREATE TRIGGER trg_company_sheet_archived_job_retry BEFORE UPDATE OF status,post_id ON public.publishing_jobs
    FOR EACH ROW WHEN (NEW.status IN ('PENDING','PROCESSING','RETRY') OR NEW.post_id IS DISTINCT FROM OLD.post_id)
    EXECUTE FUNCTION public.company_sheet_archived_job_guard();
