-- Isolated fixture only; not for staging. IDs are integers in existing harness.
ALTER TABLE publishing_jobs ADD COLUMN processing_started_at timestamptz, ADD COLUMN last_error text;
ALTER TABLE social_accounts ADD COLUMN status text;
ALTER TABLE posts ADD COLUMN content text, ADD COLUMN approval_status text, ADD COLUMN status text;
ALTER TABLE fanpage_auto_start ADD COLUMN run_id int, ADD COLUMN workspace_id int, ADD COLUMN connection_id int;
ALTER TABLE fanpage_pilot_control ADD COLUMN run_id int, ADD COLUMN workspace_id int, ADD COLUMN connection_id int;
CREATE TABLE facebook_bulk_runs(id int PRIMARY KEY,workspace_id int,status text);
CREATE TABLE facebook_bulk_run_jobs(id int PRIMARY KEY,bulk_run_id int,publishing_job_id int UNIQUE);
CREATE TABLE google_sheet_connections(id int PRIMARY KEY,workspace_id int,sync_status text,writeback_enabled boolean);
CREATE TABLE excel_imports(id int PRIMARY KEY,workspace_id int,social_account_id int);
CREATE TABLE excel_import_rows(id int PRIMARY KEY,post_id int,import_id int,processing_status text);
CREATE TABLE google_sheet_resolved_rows(connection_id int,workspace_id int,import_id int,excel_row_id int,post_id int,sheet_row_number int);
CREATE TABLE fanpage_media_preparations(id int PRIMARY KEY,workspace_id int,connection_id int,import_id int,excel_row_id int,parent_post_id int,account_id int,source_row int,content text,source_date text,source_cells_hash text,part_count int,receipt_written_at timestamptz,receipt_error text);
CREATE TABLE fanpage_media_parts(preparation_id int,part_number int,publishing_job_id int UNIQUE,child_post_id int UNIQUE,asset_count int,media_type text,PRIMARY KEY(preparation_id,part_number));
CREATE TABLE fanpage_media_part_assets(preparation_id int,part_number int,asset_number int,public_url text,media_type text,PRIMARY KEY(preparation_id,part_number,asset_number));
CREATE TABLE post_media(post_id int,display_order int,public_url text,source_url text,media_type text);
CREATE VIEW fanpage_media_job_sources AS
SELECT f.id AS preparation_id,
     f.workspace_id,
     f.connection_id,
     f.import_id,
     f.excel_row_id,
     f.parent_post_id,
     f.account_id,
     f.source_row,
     f.content,
     f.source_date,
     f.source_cells_hash,
     f.part_count,
     t.part_number,
     t.publishing_job_id,
     t.child_post_id
    FROM fanpage_media_preparations f
      JOIN fanpage_media_parts t ON t.preparation_id = f.id
      JOIN publishing_jobs j ON j.id = t.publishing_job_id AND j.post_id = t.child_post_id AND j.social_account_id = f.account_id
      JOIN posts p ON p.id = t.child_post_id AND p.workspace_id = f.workspace_id AND p.content = f.content
      JOIN posts parent ON parent.id = f.parent_post_id AND parent.workspace_id = f.workspace_id AND parent.content = f.content
      JOIN social_accounts a ON a.id = f.account_id AND a.workspace_id = f.workspace_id AND a.platform::text = 'FACEBOOK_PAGE'::text AND a.status::text = 'CONNECTED'::text
      JOIN excel_imports e ON e.id = f.import_id AND e.workspace_id = f.workspace_id AND e.social_account_id = f.account_id
      JOIN google_sheet_resolved_rows m ON m.connection_id = f.connection_id AND m.workspace_id = f.workspace_id AND m.import_id = f.import_id AND m.excel_row_id = f.excel_row_id AND m.post_id = f.parent_post_id AND m.sheet_row_number = f.source_row
      JOIN excel_import_rows x ON x.id = f.excel_row_id AND x.post_id = f.parent_post_id AND x.import_id = f.import_id
   WHERE f.source_cells_hash IS NOT NULL AND (x.processing_status::text = ANY (ARRAY['IMPORTED'::character varying, 'AUTO_BLOCKED'::character varying, 'AUTO_SCHEDULED'::character varying, 'PUBLISHED'::character varying]::text[])) AND (parent.approval_status::text = ANY (ARRAY['NOT_SUBMITTED'::character varying, 'PENDING_APPROVAL'::character varying, 'APPROVED'::character varying]::text[])) AND p.approval_status::text = 'APPROVED'::text AND (p.status::text = ANY (ARRAY['READY'::character varying, 'SCHEDULED'::character varying]::text[])) AND NOT (EXISTS ( SELECT 1
            FROM publishing_jobs z
           WHERE z.post_id = f.parent_post_id AND z.social_account_id = f.account_id)) AND (( SELECT count(*) AS count
            FROM fanpage_media_parts z
           WHERE z.preparation_id = f.id)) = f.part_count AND NOT (EXISTS ( SELECT 1
            FROM fanpage_media_parts z
           WHERE z.preparation_id = f.id AND z.publishing_job_id IS NULL)) AND (( SELECT count(*) AS count
            FROM fanpage_media_part_assets z
           WHERE z.preparation_id = f.id AND z.part_number = t.part_number)) = t.asset_count AND (( SELECT count(*) AS count
            FROM post_media z
           WHERE z.post_id = t.child_post_id)) = t.asset_count AND NOT (EXISTS ( SELECT 1
            FROM fanpage_media_part_assets z
           WHERE z.preparation_id = f.id AND z.part_number = t.part_number AND (z.public_url IS NULL OR NOT (EXISTS ( SELECT 1
                    FROM post_media pm
                   WHERE pm.post_id = t.child_post_id AND pm.display_order = (z.asset_number - 1) AND pm.media_type::text = t.media_type::text AND pm.public_url = z.public_url AND pm.source_url = z.public_url AND z.media_type::text =
                         CASE
                             WHEN t.media_type::text = 'IMAGE'::text THEN 'IMAGE'::text
                             ELSE 'VIDEO'::text
                         END)))));
INSERT INTO social_accounts VALUES(2,'FACEBOOK_PAGE',1,'CONNECTED');
INSERT INTO posts VALUES(10,1,'fixture','APPROVED','READY'),(11,1,'fixture','APPROVED','SCHEDULED'),(12,1,'fixture','APPROVED','SCHEDULED');
INSERT INTO facebook_bulk_runs VALUES(10,1,'RUNNING');
INSERT INTO fanpage_auto_start(state,run_id,workspace_id,connection_id) VALUES('PAUSED',10,1,10);
INSERT INTO fanpage_pilot_control(enabled,run_id,workspace_id,connection_id) VALUES(false,10,1,10);
INSERT INTO google_sheet_connections VALUES(10,1,'SYNCED',true);
INSERT INTO excel_imports VALUES(10,1,2);
INSERT INTO excel_import_rows VALUES(10,10,10,'AUTO_SCHEDULED');
INSERT INTO google_sheet_resolved_rows VALUES(10,1,10,10,10,2);
INSERT INTO fanpage_media_preparations VALUES(10,1,10,10,10,10,2,2,'fixture','2099-01-01','fixture-hash',2,NULL,NULL);
INSERT INTO publishing_jobs(id,status,post_id,social_account_id,attempt_count,scheduled_at,published_at,external_post_id,published_url)
 VALUES(10,'PUBLISHED',11,2,1,'2099-01-01','2099-01-01','fixture-external','https://example.invalid/published'),
       (11,'PENDING',12,2,0,'2099-01-01',NULL,NULL,NULL);
INSERT INTO facebook_bulk_run_jobs VALUES(10,10,10),(11,10,11);
INSERT INTO fanpage_media_parts VALUES(10,1,10,11,1,'IMAGE'),(10,2,11,12,1,'VIDEO');
INSERT INTO fanpage_media_part_assets VALUES(10,1,1,'https://example.invalid/image','IMAGE'),(10,2,1,'https://example.invalid/video','VIDEO');
INSERT INTO post_media VALUES(11,0,'https://example.invalid/image','https://example.invalid/image','IMAGE'),(12,0,'https://example.invalid/video','https://example.invalid/video','VIDEO');
