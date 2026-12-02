INSERT INTO fanpage_media_preparations(id,workspace_id,connection_id,import_id,excel_row_id,parent_post_id,account_id,source_row,fingerprint,source_date,content,part_count,actor_id)
VALUES ('00000000-0000-0000-0000-000000000009','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000006','00000000-0000-0000-0000-000000000007','00000000-0000-0000-0000-000000000008','00000000-0000-0000-0000-000000000005','00000000-0000-0000-0000-000000000004',2,repeat('a',64),'01/12/2026','synthetic',4,'00000000-0000-0000-0000-000000000003');
INSERT INTO fanpage_media_parts(preparation_id,part_number,part_key,media_type,asset_count)
SELECT '00000000-0000-0000-0000-000000000009',n,repeat(n::text,64),CASE WHEN n=1 THEN 'IMAGE' ELSE 'VIDEO' END,CASE WHEN n=1 THEN 5 ELSE 1 END FROM generate_series(1,4) n;
INSERT INTO fanpage_media_part_assets(preparation_id,part_number,asset_number,asset_key,media_type,public_url)
SELECT preparation_id,part_number,n,part_number||':'||n,media_type,CASE WHEN media_type='IMAGE' THEN 'https://res.cloudinary.com/demo/image/upload/'||n||'.png' END FROM fanpage_media_parts CROSS JOIN LATERAL generate_series(1,asset_count) n;
DO $$ BEGIN
  IF (SELECT count(*) FROM fanpage_media_part_assets)<>8 OR (SELECT count(*) FROM fanpage_media_part_assets WHERE public_url IS NOT NULL)<>5 THEN RAISE EXCEPTION 'asset mapping mismatch'; END IF;
  IF (SELECT count(*) FROM posts)<>1 OR (SELECT count(*) FROM publishing_jobs)<>0 THEN RAISE EXCEPTION 'unexpected job/post mutation'; END IF;
  BEGIN
    UPDATE fanpage_media_preparations SET workspace_id='00000000-0000-0000-0000-000000000002';
    RAISE EXCEPTION 'cross workspace change allowed';
  EXCEPTION WHEN foreign_key_violation THEN NULL; END;
  BEGIN
    UPDATE fanpage_media_parts SET asset_count=2 WHERE part_number=2;
    RAISE EXCEPTION 'multi-video part allowed';
  EXCEPTION WHEN check_violation THEN NULL; END;
  BEGIN
    INSERT INTO fanpage_media_part_assets SELECT preparation_id,part_number,asset_number+1,asset_key,media_type,public_url FROM fanpage_media_part_assets WHERE part_number=2;
    RAISE EXCEPTION 'duplicate asset allowed';
  EXCEPTION WHEN unique_violation THEN NULL; END;
END $$;
INSERT INTO fanpage_media_asset_cache VALUES ('00000000-0000-0000-0000-000000000001','2:1','VIDEO','https://res.cloudinary.com/demo/video/upload/example.mp4',now());
UPDATE fanpage_media_part_assets SET public_url=(SELECT public_url FROM fanpage_media_asset_cache WHERE asset_key='2:1') WHERE asset_key='2:1';
DO $$ BEGIN
  IF (SELECT count(*) FROM fanpage_media_part_assets WHERE public_url IS NOT NULL)<>6 THEN RAISE EXCEPTION 'receipt progress mismatch'; END IF;
END $$;
SELECT 'FANPAGE PREPARATION LEDGER FIXTURE PASS' AS result;
