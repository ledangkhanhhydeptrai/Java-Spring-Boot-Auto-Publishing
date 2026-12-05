-- Preserve all existing IDs and rows. One connection per workspace/tab/mode.
ALTER TABLE public.google_sheet_connections
    ADD CONSTRAINT uq_google_sheet_connection_mode
        UNIQUE (workspace_id, spreadsheet_id, tab_gid, threads_isolated);
ALTER TABLE public.google_sheet_connections
    DROP CONSTRAINT uq_google_sheet_connection;

-- Only explicit, consistent platform evidence may exempt a Post from the OTHER
-- platform's content guard. Unknown, mixed or missing ownership remains blocked.
CREATE FUNCTION public.sheet_post_exclusive_platform(target_post uuid, target_workspace uuid, target_platform text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT target_platform IN ('THREADS','FACEBOOK_PAGE')
        AND EXISTS (SELECT 1 FROM public.posts p WHERE p.id=target_post AND p.workspace_id=target_workspace)
        AND COALESCE((SELECT count(*)>0 AND bool_and(COALESCE(evidence.platform=target_platform,false))
          FROM (
            SELECT a.platform::text AS platform
            FROM public.excel_import_rows r
            LEFT JOIN public.excel_imports e ON e.id=r.import_id AND e.workspace_id=target_workspace
            LEFT JOIN public.social_accounts a ON a.id=e.social_account_id AND a.workspace_id=target_workspace
            WHERE r.post_id=target_post
            UNION ALL
            SELECT a.platform::text
            FROM public.publishing_jobs j
            LEFT JOIN public.social_accounts a ON a.id=j.social_account_id AND a.workspace_id=target_workspace
            WHERE j.post_id=target_post
          ) evidence),false);
$$;
