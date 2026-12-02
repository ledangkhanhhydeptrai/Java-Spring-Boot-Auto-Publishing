-- Expand the V58 isolated fixture with the production columns used by the V59 view.
ALTER TABLE social_accounts ADD COLUMN workspace_id uuid, ADD COLUMN platform text, ADD COLUMN status text;
ALTER TABLE posts ADD COLUMN workspace_id uuid, ADD COLUMN content text, ADD COLUMN approval_status text, ADD COLUMN status text;
ALTER TABLE publishing_jobs ADD COLUMN post_id uuid, ADD COLUMN social_account_id uuid, ADD COLUMN status text, ADD COLUMN published_at timestamptz;
ALTER TABLE excel_imports ADD COLUMN social_account_id uuid;
ALTER TABLE excel_import_rows ADD COLUMN import_id uuid, ADD COLUMN post_id uuid, ADD COLUMN processing_status text;
ALTER TABLE google_sheet_connections ADD COLUMN sync_status text;
CREATE TABLE google_sheet_resolved_rows(connection_id uuid,workspace_id uuid,import_id uuid,excel_row_id uuid,post_id uuid,sheet_row_number int);
CREATE TABLE post_media(id uuid PRIMARY KEY DEFAULT gen_random_uuid(),post_id uuid,source_url text,public_url text,media_type text,display_order int);
CREATE TABLE facebook_bulk_runs(id uuid PRIMARY KEY,workspace_id uuid);
CREATE TABLE facebook_bulk_run_jobs(bulk_run_id uuid,publishing_job_id uuid);
UPDATE social_accounts SET workspace_id='00000000-0000-0000-0000-000000000001',platform='FACEBOOK_PAGE',status='CONNECTED';
UPDATE posts SET workspace_id='00000000-0000-0000-0000-000000000001',content='synthetic',approval_status='NOT_SUBMITTED',status='DRAFT';
UPDATE excel_imports SET social_account_id='00000000-0000-0000-0000-000000000004';
UPDATE excel_import_rows SET import_id='00000000-0000-0000-0000-000000000007',post_id='00000000-0000-0000-0000-000000000005',processing_status='AUTO_SCHEDULED';
UPDATE google_sheet_connections SET sync_status='SYNCED';
INSERT INTO google_sheet_resolved_rows SELECT connection_id,workspace_id,import_id,excel_row_id,parent_post_id,source_row FROM fanpage_media_preparations;
