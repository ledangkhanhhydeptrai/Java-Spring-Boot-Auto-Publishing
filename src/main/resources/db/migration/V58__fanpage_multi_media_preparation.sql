-- Additive only. Never rewrite existing Excel rows, Posts, media, jobs or Sheet links.
-- Preparation ledger is NOT an authorization to publish. The existing worker cannot consume it.
CREATE TABLE fanpage_media_preparations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id UUID NOT NULL REFERENCES workspaces(id),
    connection_id UUID NOT NULL,
    import_id UUID NOT NULL,
    excel_row_id UUID NOT NULL UNIQUE REFERENCES excel_import_rows(id),
    parent_post_id UUID NOT NULL UNIQUE REFERENCES posts(id),
    account_id UUID NOT NULL REFERENCES social_accounts(id),
    source_row INTEGER NOT NULL CHECK (source_row BETWEEN 2 AND 10001),
    fingerprint VARCHAR(64) NOT NULL CHECK (fingerprint ~ '^[a-f0-9]{64}$'),
    source_date TEXT NOT NULL,
    content TEXT NOT NULL,
    part_count INTEGER NOT NULL CHECK (part_count BETWEEN 2 AND 5000),
    actor_id UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (connection_id,workspace_id) REFERENCES google_sheet_connections(id,workspace_id),
    FOREIGN KEY (import_id,workspace_id) REFERENCES excel_imports(id,workspace_id),
    UNIQUE (connection_id,source_row)
);
CREATE TABLE fanpage_media_parts (
    preparation_id UUID NOT NULL REFERENCES fanpage_media_preparations(id),
    part_number INTEGER NOT NULL CHECK (part_number BETWEEN 1 AND 5000),
    part_key VARCHAR(64) NOT NULL UNIQUE CHECK (part_key ~ '^[a-f0-9]{64}$'),
    media_type VARCHAR(10) NOT NULL CHECK (media_type IN ('IMAGE','VIDEO','REEL')),
    asset_count INTEGER NOT NULL CHECK (asset_count BETWEEN 1 AND 10),
    -- Reserved for a future, transactionally authorized dispatch integration.
    child_post_id UUID UNIQUE REFERENCES posts(id),
    publishing_job_id UUID UNIQUE REFERENCES publishing_jobs(id),
    PRIMARY KEY (preparation_id,part_number),
    CHECK (media_type='IMAGE' OR asset_count=1),
    CHECK ((child_post_id IS NULL)=(publishing_job_id IS NULL))
);
CREATE TABLE fanpage_media_part_assets (
    preparation_id UUID NOT NULL,
    part_number INTEGER NOT NULL,
    asset_number INTEGER NOT NULL CHECK (asset_number BETWEEN 1 AND 10),
    asset_key VARCHAR(96) NOT NULL,
    media_type VARCHAR(10) NOT NULL CHECK (media_type IN ('IMAGE','VIDEO')),
    public_url TEXT,
    PRIMARY KEY (preparation_id,part_number,asset_number),
    UNIQUE (preparation_id,asset_key),
    FOREIGN KEY (preparation_id,part_number) REFERENCES fanpage_media_parts(preparation_id,part_number),
    CHECK (public_url IS NULL OR public_url LIKE 'https://res.cloudinary.com/%')
);
-- Persistent, workspace-local reuse across rows and restarts. A failed/unknown upload
-- has no cache entry; the deterministic Cloudinary public_id and overwrite=false remain in force.
CREATE TABLE fanpage_media_asset_cache (
    workspace_id UUID NOT NULL REFERENCES workspaces(id),
    asset_key VARCHAR(96) NOT NULL,
    media_type VARCHAR(10) NOT NULL CHECK (media_type IN ('IMAGE','VIDEO')),
    public_url TEXT NOT NULL CHECK (public_url LIKE 'https://res.cloudinary.com/%'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id,asset_key)
);
