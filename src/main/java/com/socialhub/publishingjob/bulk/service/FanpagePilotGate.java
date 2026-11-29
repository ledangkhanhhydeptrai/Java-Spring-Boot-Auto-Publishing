package com.socialhub.publishingjob.bulk.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.UUID;

/** Does not create, approve, reschedule or dispatch a job. */
public final class FanpagePilotGate {
    private FanpagePilotGate() {}
    public static boolean linked(JdbcTemplate db, UUID run, UUID workspace, UUID connection) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM facebook_bulk_runs br
                JOIN google_sheet_connections c ON c.workspace_id=br.workspace_id
                WHERE br.id=? AND br.workspace_id=? AND c.id=? AND c.sync_status='SYNCED'
                  AND EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.bulk_run_id=br.id)
                  AND NOT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b
                    JOIN publishing_jobs j ON j.id=b.publishing_job_id
                    JOIN posts p ON p.id=j.post_id JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE b.bulk_run_id=br.id AND (p.workspace_id<>br.workspace_id OR a.workspace_id<>br.workspace_id
                    OR a.platform<>'FACEBOOK_PAGE' OR NOT EXISTS (
                        SELECT 1 FROM google_sheet_import_links l JOIN excel_import_rows r ON r.import_id=l.import_id
                        WHERE l.connection_id=c.id AND l.workspace_id=br.workspace_id AND l.enabled AND r.post_id=p.id))))
            """,Boolean.class,run,workspace,connection));
    }
    public static boolean clear(JdbcTemplate db, UUID run) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM facebook_bulk_runs br WHERE br.id=? AND br.status='RUNNING'
                AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                    WHERE b.bulk_run_id=br.id AND (j.status IN ('NEEDS_REVIEW','FAILED','PROCESSING')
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
