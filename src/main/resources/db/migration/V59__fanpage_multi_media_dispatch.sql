-- Additive integration; V58 is left byte-identical.
ALTER TABLE fanpage_media_preparations ADD COLUMN source_cells_hash varchar(64),
 ADD COLUMN receipt_written_at timestamptz, ADD COLUMN receipt_error text;
ALTER TABLE fanpage_media_preparations ADD CONSTRAINT fanpage_media_source_hash_check
 CHECK (source_cells_hash IS NULL OR source_cells_hash ~ '^[a-f0-9]{64}$');
ALTER TABLE fanpage_media_preparations DROP CONSTRAINT fanpage_media_preparations_part_count_check;
ALTER TABLE fanpage_media_preparations ADD CONSTRAINT fanpage_media_preparations_part_count_check CHECK (part_count BETWEEN 1 AND 5000);
-- A child is in scope only if the original linked Excel row and every saved asset still match.
CREATE VIEW fanpage_media_job_sources AS
SELECT f.id AS preparation_id,f.workspace_id,f.connection_id,f.import_id,f.excel_row_id,
 f.parent_post_id,f.account_id,f.source_row,f.content,f.source_date,f.source_cells_hash,
 f.part_count,t.part_number,t.publishing_job_id,t.child_post_id
FROM fanpage_media_preparations f JOIN fanpage_media_parts t ON t.preparation_id=f.id
JOIN publishing_jobs j ON j.id=t.publishing_job_id AND j.post_id=t.child_post_id AND j.social_account_id=f.account_id
JOIN posts p ON p.id=t.child_post_id AND p.workspace_id=f.workspace_id AND p.content=f.content
JOIN posts parent ON parent.id=f.parent_post_id AND parent.workspace_id=f.workspace_id AND parent.content=f.content
JOIN social_accounts a ON a.id=f.account_id AND a.workspace_id=f.workspace_id AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
JOIN excel_imports e ON e.id=f.import_id AND e.workspace_id=f.workspace_id AND e.social_account_id=f.account_id
JOIN google_sheet_resolved_rows m ON m.connection_id=f.connection_id AND m.workspace_id=f.workspace_id AND m.import_id=f.import_id
 AND m.excel_row_id=f.excel_row_id AND m.post_id=f.parent_post_id AND m.sheet_row_number=f.source_row
JOIN excel_import_rows x ON x.id=f.excel_row_id AND x.post_id=f.parent_post_id AND x.import_id=f.import_id
WHERE f.source_cells_hash IS NOT NULL AND x.processing_status IN ('IMPORTED','AUTO_BLOCKED','AUTO_SCHEDULED','PUBLISHED')
 AND parent.approval_status IN ('NOT_SUBMITTED','PENDING_APPROVAL','APPROVED')
 AND p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED')
 AND NOT EXISTS (SELECT 1 FROM publishing_jobs z WHERE z.post_id=f.parent_post_id AND z.social_account_id=f.account_id)
 AND (SELECT count(*) FROM fanpage_media_parts z WHERE z.preparation_id=f.id)=f.part_count
 AND NOT EXISTS (SELECT 1 FROM fanpage_media_parts z WHERE z.preparation_id=f.id AND z.publishing_job_id IS NULL)
 AND (SELECT count(*) FROM fanpage_media_part_assets z WHERE z.preparation_id=f.id AND z.part_number=t.part_number)=t.asset_count
 AND (SELECT count(*) FROM post_media z WHERE z.post_id=t.child_post_id)=t.asset_count
 AND NOT EXISTS (SELECT 1 FROM fanpage_media_part_assets z WHERE z.preparation_id=f.id AND z.part_number=t.part_number
  AND (z.public_url IS NULL OR NOT EXISTS (SELECT 1 FROM post_media pm WHERE pm.post_id=t.child_post_id
     AND pm.display_order=z.asset_number-1 AND pm.media_type=t.media_type AND pm.public_url=z.public_url AND pm.source_url=z.public_url
     AND z.media_type=CASE WHEN t.media_type='IMAGE' THEN 'IMAGE' ELSE 'VIDEO' END)));
