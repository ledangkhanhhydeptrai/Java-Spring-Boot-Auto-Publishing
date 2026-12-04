BEGIN;
DO $$
DECLARE
  w uuid := '00000000-0000-0000-0000-000000000001';
  other_w uuid := '00000000-0000-0000-0000-000000000002';
  p uuid := '00000000-0000-0000-0000-000000000005';
  a uuid := gen_random_uuid(); b uuid := gen_random_uuid(); c uuid := gen_random_uuid();
  k1 text := 'drive_v2_'||repeat('a',64); k2 text := 'drive_v2_'||repeat('b',64);
  f text := 'https://drive.google.com/drive/folders/fixture_folder_01';
  u1 text := 'https://res.cloudinary.com/fixture/image/upload/a.png';
  u2 text := 'https://res.cloudinary.com/fixture/image/upload/b.png';
  u3 text := 'https://res.cloudinary.com/fixture/image/upload/c.png';
BEGIN
  IF NOT drive_media_sheet_matches(p,ARRAY[]::text[]) THEN RAISE EXCEPTION 'empty legacy post failed'; END IF;
  INSERT INTO post_media(id,post_id,source_url,public_url,media_type,display_order) VALUES(a,p,u1,u1,'IMAGE',0);
  IF NOT drive_media_sheet_matches(p,ARRAY[u1]) OR drive_media_sheet_matches(p,ARRAY[u2]) THEN RAISE EXCEPTION 'legacy exact match failed'; END IF;
  DELETE FROM post_media WHERE id=a;
  INSERT INTO drive_persistent_media_mapping(workspace_id,asset_key,public_url) VALUES(w,k1,u1),(w,k2,u2),(other_w,k1,u1);
  INSERT INTO post_media(id,post_id,source_url,public_url,media_type,display_order) VALUES(a,p,f,u1,'IMAGE',0),(b,p,f,u2,'IMAGE',1),(c,p,u3,u3,'IMAGE',2);
  INSERT INTO drive_import_media_bindings(post_media_id,workspace_id,source_ordinal,source_url,asset_key,media_type) VALUES(a,w,1,f,k1,'IMAGE'),(b,w,1,f,k2,'IMAGE'),(c,w,2,u3,NULL,'IMAGE');
  IF NOT drive_media_sheet_matches(p,ARRAY[f,u3]) THEN RAISE EXCEPTION 'folder mapping failed'; END IF;
  IF drive_media_sheet_matches(p,ARRAY[u3,f]) OR drive_media_sheet_matches(p,ARRAY[f]) OR drive_media_sheet_matches(p,ARRAY[u1,u2,u3]) THEN RAISE EXCEPTION 'source order/identity accepted incorrectly'; END IF;
  UPDATE post_media SET public_url=u3 WHERE id=a;
  IF drive_media_sheet_matches(p,ARRAY[f,u3]) THEN RAISE EXCEPTION 'delivery drift accepted'; END IF;
  UPDATE post_media SET public_url=u1 WHERE id=a;
  UPDATE drive_import_media_bindings SET workspace_id=other_w WHERE post_media_id=a;
  IF drive_media_sheet_matches(p,ARRAY[f,u3]) THEN RAISE EXCEPTION 'cross-workspace binding accepted'; END IF;
  UPDATE drive_import_media_bindings SET workspace_id=w WHERE post_media_id=a;
  UPDATE post_media SET media_type='VIDEO' WHERE id=a;
  IF drive_media_sheet_matches(p,ARRAY[f,u3]) THEN RAISE EXCEPTION 'type drift accepted'; END IF;
  UPDATE post_media SET media_type='IMAGE' WHERE id=a;
  UPDATE post_media SET display_order=3 WHERE id=a;
  IF drive_media_sheet_matches(p,ARRAY[f,u3]) THEN RAISE EXCEPTION 'non-contiguous sources accepted'; END IF;
  UPDATE post_media SET display_order=0 WHERE id=a;
  DELETE FROM drive_import_media_bindings WHERE post_media_id=b;
  IF drive_media_sheet_matches(p,ARRAY[f,u3]) THEN RAISE EXCEPTION 'partial receipt accepted'; END IF;
  RAISE NOTICE 'Legacy and mapped provenance checks passed';
END $$;
ROLLBACK;
