package com.socialhub.publishingjob.bulk.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.UUID;

/** Does not create, approve, reschedule or dispatch a job. */
public final class FanpagePilotGate {
    private FanpagePilotGate() {}
    public static boolean linked(JdbcTemplate db, UUID run, UUID workspace, UUID connection) {
        // Materialize each source set once, independently of the outer run/job rows.
        return Boolean.TRUE.equals(db.queryForObject("""
            WITH resolved AS MATERIALIZED (
                SELECT m.post_id, e.social_account_id AS account_id
                FROM google_sheet_resolved_rows m
                JOIN excel_imports e ON e.id=m.import_id AND e.workspace_id=m.workspace_id
                WHERE m.workspace_id=? AND m.connection_id=?
            ),
            media_sources AS MATERIALIZED (
                SELECT v.publishing_job_id, v.account_id
                FROM fanpage_media_job_sources v
                WHERE v.workspace_id=? AND v.connection_id=?
            )
            SELECT EXISTS(SELECT 1 FROM facebook_bulk_runs br
                JOIN google_sheet_connections c ON c.workspace_id=br.workspace_id
                WHERE br.id=? AND br.workspace_id=? AND c.id=? AND c.sync_status='SYNCED'
                  AND EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.bulk_run_id=br.id)
                  AND NOT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b
                    JOIN publishing_jobs j ON j.id=b.publishing_job_id
                    JOIN posts p ON p.id=j.post_id JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE b.bulk_run_id=br.id AND (p.workspace_id<>br.workspace_id OR a.workspace_id<>br.workspace_id
                    OR a.platform<>'FACEBOOK_PAGE' OR (
                        NOT EXISTS (SELECT 1 FROM resolved m WHERE m.post_id=p.id AND m.account_id=a.id)
                        AND NOT EXISTS (SELECT 1 FROM media_sources v WHERE v.publishing_job_id=j.id AND v.account_id=a.id)
                    ))))
            """,Boolean.class,workspace,connection,workspace,connection,run,workspace,connection));
    }
    public static boolean clear(JdbcTemplate db, UUID run) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM facebook_bulk_runs br WHERE br.id=? AND br.status='RUNNING'
                AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                    WHERE b.bulk_run_id=br.id AND (j.status IN ('FAILED','PROCESSING')
                    OR (j.status='NEEDS_REVIEW' AND NOT EXISTS (
                        SELECT 1 FROM fanpage_pilot_control g JOIN publishing_attempts pa ON pa.publishing_job_id=j.id
                        WHERE g.run_id=br.id AND pa.attempt_number=j.attempt_count AND pa.status='UNKNOWN'
                          AND pa.error_message=j.last_error AND pa.finished_at>NOW()-INTERVAL '30 minutes'
                          AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
                          AND ((pa.error_message ~ '^Video uploaded to Meta [(]id=[0-9]+[)]; check processing and public permalink before confirming publication$'
                               AND (SELECT COUNT(*) FROM post_media m WHERE m.post_id=j.post_id)=1
                               AND EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=j.post_id AND m.media_type='VIDEO'))
                            OR (pa.error_message ~ '^Facebook Reel FINISH accepted [(]video_id=[0-9]+[)]; verify status/permalink before completing publication$'
                               AND EXISTS(SELECT 1 FROM facebook_reel_publications r WHERE r.publishing_job_id=j.id
                                    AND r.attempt_number=j.attempt_count AND r.phase='FINISH_ACCEPTED')))))
                    OR (j.status='PENDING' AND (j.attempt_count<>0 OR j.scheduled_at IS NULL
                        OR j.scheduled_at<NOW()-INTERVAL '5 minutes')))))
            """,Boolean.class,run));
    }
    /** Called within the existing claim transaction; pause serializes with claim, not network I/O. */
    public static boolean permitsClaim(JdbcTemplate db, UUID run) {
        if(run==null || !TransactionSynchronizationManager.isActualTransactionActive()) return false;
        var gates=db.query("""
            SELECT workspace_id,connection_id FROM fanpage_pilot_control
            WHERE run_id=? AND enabled FOR UPDATE
            """,(r,n)->new UUID[]{r.getObject(1,UUID.class),r.getObject(2,UUID.class)},run);
        return gates.size()==1 && linked(db,run,gates.getFirst()[0],gates.getFirst()[1]) && clear(db,run);
    }
}
