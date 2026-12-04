-- Additive only. No modification of existing jobs, posts, OAuth or source sheets.
SET LOCAL lock_timeout = '5s';
CREATE TABLE drive_persistent_media_mapping (
    workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    asset_key varchar(73) NOT NULL CHECK (asset_key ~ '^drive_v2_[a-f0-9]{64}$'),
    public_url text NOT NULL CHECK (length(public_url) BETWEEN 1 AND 4096),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, asset_key)
);

-- Bind mapped import media to the exact verified source and ordered source slot.
-- Existing post_media and publishing rows are not modified or backfilled.
CREATE TABLE drive_import_media_bindings (
    post_media_id uuid PRIMARY KEY REFERENCES post_media(id) ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES workspaces(id) ON DELETE CASCADE,
    source_ordinal integer NOT NULL CHECK (source_ordinal BETWEEN 1 AND 20),
    source_url text NOT NULL CHECK (length(source_url) BETWEEN 1 AND 2048),
    asset_key varchar(73),
    media_type varchar(30) NOT NULL CHECK (media_type IN ('IMAGE','VIDEO','REEL')),
    FOREIGN KEY (workspace_id,asset_key) REFERENCES drive_persistent_media_mapping(workspace_id,asset_key) ON DELETE CASCADE
);
CREATE INDEX drive_import_media_binding_mapping ON drive_import_media_bindings(workspace_id,asset_key);

-- Preserve the old exact public-URL comparison for posts with no mapped bindings.
-- A mapped post must have a complete, ordered, workspace-scoped receipt set.
CREATE FUNCTION public.drive_media_sheet_matches(target_post uuid, original_sources text[])
RETURNS boolean LANGUAGE sql STABLE SECURITY INVOKER SET search_path=pg_catalog,public AS $$
    WITH media AS (
        SELECT m.id,m.display_order,m.source_url,m.public_url,m.media_type,p.workspace_id,
               b.post_media_id AS binding_id,b.workspace_id AS binding_workspace,b.source_ordinal,
               b.source_url AS binding_source,b.asset_key,b.media_type AS binding_type,d.public_url AS mapped_url
        FROM public.post_media m JOIN public.posts p ON p.id=m.post_id
        LEFT JOIN public.drive_import_media_bindings b ON b.post_media_id=m.id
        LEFT JOIN public.drive_persistent_media_mapping d ON d.workspace_id=b.workspace_id AND d.asset_key=b.asset_key
        WHERE m.post_id=target_post
    ), source_groups AS (
        SELECT source_ordinal,min(binding_source) AS source,min(display_order) AS first_order,
               count(DISTINCT binding_source)=1 AS consistent
        FROM media GROUP BY source_ordinal
    )
    SELECT coalesce(CASE
        WHEN original_sources IS NULL OR NOT EXISTS(SELECT 1 FROM public.posts p WHERE p.id=target_post) THEN false
        WHEN NOT EXISTS(SELECT 1 FROM media WHERE binding_id IS NOT NULL)
            THEN original_sources=ARRAY(SELECT btrim(public_url) FROM media ORDER BY display_order,id)
        ELSE
            (SELECT count(*) BETWEEN 1 AND 20 AND count(DISTINCT display_order)=count(*) FROM media)
            AND EXISTS(SELECT 1 FROM media WHERE asset_key IS NOT NULL)
            AND (SELECT bool_and(coalesce(binding_id IS NOT NULL AND binding_workspace=workspace_id
                 AND source_url=binding_source AND media_type=binding_type AND public_url IS NOT NULL
                 AND ((asset_key IS NULL AND public_url=source_url) OR (asset_key IS NOT NULL AND public_url=mapped_url)),false)) FROM media)
            AND (SELECT bool_and(consistent) FROM source_groups)
            AND ARRAY(SELECT source_ordinal FROM source_groups ORDER BY source_ordinal)
                = ARRAY(SELECT generate_series(1,(SELECT count(*)::integer FROM source_groups)))
            AND ARRAY(SELECT source_ordinal FROM media ORDER BY display_order,id)
                = ARRAY(SELECT source_ordinal FROM media ORDER BY source_ordinal,display_order,id)
            AND original_sources=ARRAY(SELECT source FROM source_groups ORDER BY source_ordinal)
        END,false);
$$;
