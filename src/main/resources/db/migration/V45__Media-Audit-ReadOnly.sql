-- Read-only. Does not select tokens or modify jobs.
WITH items AS (
    SELECT j.id, j.status,
           COUNT(m.id) AS total_media,
           COUNT(m.id) FILTER (WHERE m.media_type='IMAGE') AS images,
           COUNT(m.id) FILTER (WHERE m.media_type IN ('VIDEO','REEL')) AS videos,
           COUNT(m.id) FILTER (WHERE m.media_type IS NULL OR m.media_type NOT IN ('IMAGE','VIDEO','REEL') OR NULLIF(BTRIM(m.public_url),'') IS NULL) AS invalid_media
    FROM publishing_jobs j
    JOIN posts p ON p.id=j.post_id
    JOIN social_accounts a ON a.id=j.social_account_id
    LEFT JOIN post_media m ON m.post_id=p.id
    WHERE a.platform='THREADS'
      AND p.workspace_id='69fcacde-08f0-4e35-b6fb-e802f5b2f993'
    GROUP BY j.id,j.status
)
SELECT status,total_media,images,videos,invalid_media,COUNT(*) AS jobs
FROM items GROUP BY 1,2,3,4,5 ORDER BY 1,2,3,4,5;
