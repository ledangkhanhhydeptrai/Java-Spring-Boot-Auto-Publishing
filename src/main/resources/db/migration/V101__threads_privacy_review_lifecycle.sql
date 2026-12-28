-- Keep V100 byte-for-byte intact. No social account, job or sheet is changed by this migration.
SET LOCAL lock_timeout = '5s';

ALTER TABLE public.threads_privacy_requests
    DROP CONSTRAINT threads_privacy_requests_outcome_check,
    ADD COLUMN review_ticket varchar(80),
    ADD COLUMN review_started_at timestamptz,
    ADD COLUMN review_started_by text,
    ADD COLUMN completed_at timestamptz,
    ADD COLUMN completed_by text,
    ADD COLUMN erased_identity_count integer NOT NULL DEFAULT 0 CHECK (erased_identity_count >= 0),
    ADD CONSTRAINT threads_privacy_review_outcome_check CHECK (
        (event_kind = 'DEAUTHORIZE' AND outcome IN ('REVIEW_REQUIRED','TOKEN_REVOKED'))
        OR (event_kind = 'DATA_DELETION' AND outcome IN ('REVIEW_REQUIRED','PROCESSING','COMPLETED'))
    ),
    ADD CONSTRAINT threads_privacy_review_metadata_check CHECK (
        (outcome IN ('REVIEW_REQUIRED','TOKEN_REVOKED')
            AND review_ticket IS NULL AND review_started_at IS NULL AND review_started_by IS NULL
            AND completed_at IS NULL AND completed_by IS NULL AND erased_identity_count=0)
        OR
        (outcome IN ('PROCESSING','COMPLETED')
            AND review_ticket IS NOT NULL AND review_ticket ~ '^[A-Za-z0-9][A-Za-z0-9._-]{2,79}$'
            AND review_started_at IS NOT NULL AND review_started_by IS NOT NULL
            AND ((outcome = 'PROCESSING' AND completed_at IS NULL AND completed_by IS NULL)
              OR (outcome = 'COMPLETED' AND completed_at IS NOT NULL AND completed_by IS NOT NULL
                  AND completed_at >= review_started_at)))
    );

-- Local DBA/operator workflow ONLY. No HTTP endpoint or SECURITY DEFINER privilege elevation.
-- Serialize with ThreadsPrivacyService.receive/beforeGrant using the same lock key.
CREATE FUNCTION public.threads_privacy_begin_review(p_code uuid, p_ticket text)
RETURNS text LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, public
SET row_security = off
AS $$
DECLARE
    r public.threads_privacy_requests%ROWTYPE;
BEGIN
    IF p_ticket IS NULL OR p_ticket !~ '^[A-Za-z0-9][A-Za-z0-9._-]{2,79}$' THEN
        RAISE EXCEPTION 'Use a non-sensitive review ticket reference';
    END IF;
    SELECT * INTO STRICT r FROM public.threads_privacy_requests
        WHERE confirmation_code=p_code AND event_kind='DATA_DELETION';
    PERFORM pg_advisory_xact_lock(hashtextextended('threads-privacy:'||r.app_id||':'||r.external_user_id,0));
    SELECT * INTO STRICT r FROM public.threads_privacy_requests
        WHERE confirmation_code=p_code AND event_kind='DATA_DELETION' FOR UPDATE;
    IF r.outcome IN ('PROCESSING','COMPLETED') AND r.review_ticket=p_ticket THEN
        RETURN r.outcome;
    END IF;
    IF r.outcome <> 'REVIEW_REQUIRED' THEN
        RAISE EXCEPTION 'Deletion request already has a different review ticket';
    END IF;
    UPDATE public.threads_privacy_requests
       SET outcome='PROCESSING', review_ticket=p_ticket,
           review_started_at=clock_timestamp(), review_started_by=session_user
     WHERE confirmation_code=p_code;
    RETURN 'PROCESSING';
END;
$$;

-- Optional real erasure of an individually selected, proven, idle, unreferenced account.
-- All inbound account foreign keys are checked; no cascade is intentionally allowed.
-- Shared/legacy/used accounts require manual review, never guessed ownership.
CREATE FUNCTION public.threads_privacy_erase_unused_identity(
    p_code uuid, p_account uuid, p_ticket text, p_scope_reviewed boolean)
RETURNS text LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, public
SET row_security = off
AS $$
DECLARE
    r public.threads_privacy_requests%ROWTYPE;
    a public.social_accounts%ROWTYPE;
    fk record;
    referenced boolean;
BEGIN
    IF p_scope_reviewed IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Document scope and non-FK/external references before erasure';
    END IF;
    SELECT * INTO STRICT r FROM public.threads_privacy_requests
        WHERE confirmation_code=p_code AND event_kind='DATA_DELETION';
    PERFORM pg_advisory_xact_lock(hashtextextended('threads-privacy:'||r.app_id||':'||r.external_user_id,0));
    SELECT * INTO STRICT r FROM public.threads_privacy_requests
        WHERE confirmation_code=p_code AND event_kind='DATA_DELETION' FOR UPDATE;
    IF r.outcome <> 'PROCESSING' OR r.review_ticket IS DISTINCT FROM p_ticket THEN
        RAISE EXCEPTION 'Start the matching deletion review first';
    END IF;
    -- Operator runs in a drained maintenance window; fail fast if writers are active.
    -- Exclude concurrent account/mapping writes and schema changes during dependency inspection.
    LOCK TABLE public.social_accounts IN SHARE ROW EXCLUSIVE MODE NOWAIT;
    LOCK TABLE public.company_sheet_brand_accounts IN SHARE MODE NOWAIT;
    -- FOR UPDATE conflicts with FK key-share locks taken by new referencing rows.
    SELECT * INTO STRICT a FROM public.social_accounts WHERE id=p_account FOR UPDATE;
    IF a.platform IS DISTINCT FROM 'THREADS'
       OR a.threads_oauth_app_id IS DISTINCT FROM r.app_id
       OR a.external_account_id IS DISTINCT FROM r.external_user_id
       OR a.status IS DISTINCT FROM 'DISCONNECTED'
       OR a.access_token_encrypted IS NOT NULL OR a.token_expires_at IS NOT NULL THEN
        RAISE EXCEPTION 'Account is not proven, disconnected and credential-free';
    END IF;
    IF EXISTS (SELECT 1 FROM public.company_sheet_brand_accounts b
        WHERE b.workspace_id=a.workspace_id AND b.external_account_id=a.external_account_id) THEN
        RAISE EXCEPTION 'Brand assignment exists; manual review required';
    END IF;
    -- Reject composite/non-id inbound FKs instead of attempting to interpret future schemas.
    FOR fk IN
        SELECT c.conrelid, c.conkey, c.confkey, src.attname AS source_column, dst.attname AS target_column
        FROM pg_constraint c
        LEFT JOIN pg_attribute src ON src.attrelid=c.conrelid AND src.attnum=c.conkey[1]
        LEFT JOIN pg_attribute dst ON dst.attrelid=c.confrelid AND dst.attnum=c.confkey[1]
        WHERE c.contype='f' AND c.confrelid='public.social_accounts'::regclass
    LOOP
        IF cardinality(fk.conkey) <> 1 OR cardinality(fk.confkey) <> 1
           OR fk.target_column IS DISTINCT FROM 'id' OR fk.source_column IS NULL THEN
            RAISE EXCEPTION 'Unsupported account dependency; manual review required';
        END IF;
        EXECUTE format('SELECT EXISTS (SELECT 1 FROM %s WHERE %I=$1)',
                       fk.conrelid::regclass, fk.source_column)
            INTO referenced USING a.id;
        IF referenced THEN
            RAISE EXCEPTION 'Account has dependent records; manual review required';
        END IF;
    END LOOP;
    -- No posts, jobs, mappings, or other identities are deleted.
    DELETE FROM public.social_accounts WHERE id=a.id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Account changed during review'; END IF;
    UPDATE public.threads_privacy_requests SET erased_identity_count=erased_identity_count+1
        WHERE confirmation_code=p_code;
    RETURN 'IDENTITY_ERASED';
END;
$$;

-- Completion is an operator attestation, not a claim to have automatically inspected external stores.
-- Must run during an approved quiesced maintenance window to prevent non-FK mapping races.
CREATE FUNCTION public.threads_privacy_complete_review(
    p_code uuid, p_ticket text, p_other_data_reviewed boolean, p_receipt_retention_approved boolean)
RETURNS text LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, public
SET row_security = off
AS $$
DECLARE
    r public.threads_privacy_requests%ROWTYPE;
BEGIN
    IF p_other_data_reviewed IS DISTINCT FROM true OR p_receipt_retention_approved IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Document remaining data cleanup and minimal receipt retention before completion';
    END IF;
    SELECT * INTO STRICT r FROM public.threads_privacy_requests
        WHERE confirmation_code=p_code AND event_kind='DATA_DELETION';
    PERFORM pg_advisory_xact_lock(hashtextextended('threads-privacy:'||r.app_id||':'||r.external_user_id,0));
    SELECT * INTO STRICT r FROM public.threads_privacy_requests
        WHERE confirmation_code=p_code AND event_kind='DATA_DELETION' FOR UPDATE;
    IF r.review_ticket IS DISTINCT FROM p_ticket OR r.outcome NOT IN ('PROCESSING','COMPLETED') THEN
        RAISE EXCEPTION 'Start the matching deletion review first';
    END IF;
    IF r.outcome='COMPLETED' THEN RETURN 'COMPLETED'; END IF;
    -- Briefly exclude writes while checking rows, especially non-FK brand assignments.
    LOCK TABLE public.social_accounts, public.company_sheet_brand_accounts IN SHARE MODE NOWAIT;
    -- Matching legacy or other-app numeric identities are ambiguous: block closure, do not touch them.
    IF EXISTS (SELECT 1 FROM public.social_accounts
          WHERE platform='THREADS' AND external_account_id=r.external_user_id)
       OR EXISTS (SELECT 1 FROM public.company_sheet_brand_accounts
          WHERE external_account_id=r.external_user_id) THEN
        RAISE EXCEPTION 'Matching account or brand records still exist; keep review open';
    END IF;
    UPDATE public.threads_privacy_requests
       SET outcome='COMPLETED', completed_at=clock_timestamp(), completed_by=session_user
     WHERE confirmation_code=p_code;
    RETURN 'COMPLETED';
END;
$$;

REVOKE EXECUTE ON FUNCTION public.threads_privacy_begin_review(uuid,text) FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION public.threads_privacy_erase_unused_identity(uuid,uuid,text,boolean) FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION public.threads_privacy_complete_review(uuid,text,boolean,boolean) FROM PUBLIC;
