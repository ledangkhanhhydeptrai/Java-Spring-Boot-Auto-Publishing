-- Four actual jobs for the original 5-image + 3-video row. Nothing calls Meta.
UPDATE fanpage_media_preparations SET source_cells_hash=repeat('b',64);
UPDATE fanpage_media_part_assets SET public_url='https://res.cloudinary.com/demo/video/upload/'||part_number||'.mp4' WHERE media_type='VIDEO';
INSERT INTO posts SELECT ('00000000-0000-0000-0000-00000000001'||part_number)::uuid,'00000000-0000-0000-0000-000000000001','synthetic','APPROVED','READY' FROM fanpage_media_parts;
INSERT INTO publishing_jobs SELECT ('00000000-0000-0000-0000-00000000002'||part_number)::uuid,('00000000-0000-0000-0000-00000000001'||part_number)::uuid,'00000000-0000-0000-0000-000000000004','PENDING',NULL FROM fanpage_media_parts;
UPDATE fanpage_media_parts SET child_post_id=('00000000-0000-0000-0000-00000000001'||part_number)::uuid,publishing_job_id=('00000000-0000-0000-0000-00000000002'||part_number)::uuid;
INSERT INTO post_media(post_id,source_url,public_url,media_type,display_order)
 SELECT t.child_post_id,a.public_url,a.public_url,t.media_type,a.asset_number-1 FROM fanpage_media_parts t JOIN fanpage_media_part_assets a USING(preparation_id,part_number);
INSERT INTO facebook_bulk_runs VALUES ('00000000-0000-0000-0000-000000000030','00000000-0000-0000-0000-000000000001');
INSERT INTO facebook_bulk_run_jobs SELECT '00000000-0000-0000-0000-000000000030',publishing_job_id FROM fanpage_media_parts;
DO $$ BEGIN
 IF (SELECT count(*) FROM fanpage_media_job_sources)<>4 THEN RAISE EXCEPTION 'Expected four exact child mappings'; END IF;
 IF (SELECT count(*) FROM post_media)<>8 THEN RAISE EXCEPTION 'Lost media'; END IF;
 IF (SELECT count(*) FROM posts WHERE id='00000000-0000-0000-0000-000000000005' AND status='DRAFT')<>1 THEN RAISE EXCEPTION 'Parent mutated'; END IF;
 UPDATE post_media SET public_url='https://res.cloudinary.com/demo/image/upload/wrong.jpg' WHERE post_id='00000000-0000-0000-0000-000000000011' AND display_order=0;
 IF (SELECT count(*) FROM fanpage_media_job_sources)<>3 THEN RAISE EXCEPTION 'Changed asset still eligible'; END IF;
 UPDATE post_media SET public_url=source_url;
 UPDATE posts SET approval_status='REJECTED' WHERE id='00000000-0000-0000-0000-000000000005';
 IF EXISTS(SELECT 1 FROM fanpage_media_job_sources) THEN RAISE EXCEPTION 'Rejected source still eligible'; END IF;
 UPDATE posts SET approval_status='NOT_SUBMITTED' WHERE id='00000000-0000-0000-0000-000000000005';
 INSERT INTO publishing_jobs VALUES ('00000000-0000-0000-0000-000000000099','00000000-0000-0000-0000-000000000005','00000000-0000-0000-0000-000000000004','PENDING',NULL);
 IF EXISTS(SELECT 1 FROM fanpage_media_job_sources) THEN RAISE EXCEPTION 'Parent and parts both eligible'; END IF;
 DELETE FROM publishing_jobs WHERE id='00000000-0000-0000-0000-000000000099';
 UPDATE google_sheet_resolved_rows SET sheet_row_number=3;
 IF EXISTS(SELECT 1 FROM fanpage_media_job_sources) THEN RAISE EXCEPTION 'Moved source row still eligible'; END IF;
 UPDATE google_sheet_resolved_rows SET sheet_row_number=2;
 UPDATE social_accounts SET workspace_id='00000000-0000-0000-0000-000000000002';
 IF EXISTS(SELECT 1 FROM fanpage_media_job_sources) THEN RAISE EXCEPTION 'Cross-workspace child still eligible'; END IF;
 UPDATE social_accounts SET workspace_id='00000000-0000-0000-0000-000000000001';
 IF (SELECT count(*) FROM fanpage_media_job_sources)<>4 THEN RAISE EXCEPTION 'Valid mapping not restored'; END IF;
END $$;
SELECT 'FANPAGE MULTI DISPATCH MAPPING PASS';
