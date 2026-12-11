package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** DB-only preview of the next wave of company Threads drafts. Never creates jobs. */
@Service
public class CompanySheetScheduleService {
    private final JdbcTemplate db;
    private final AccessService access;
    private final int localCap;
    public CompanySheetScheduleService(JdbcTemplate db, AccessService access,
        @Value("${app.threads.multi-plan.max-per-24-hours:50}") int configuredCap) {
        this.db=db; this.access=access;
        this.localCap=Math.max(0,Math.min(100,configuredCap));
    }
    public record Source(UUID id,String brand,int priority,long bound,long published,long unfinished) {}
    public record Account(UUID id,String name,boolean blocked,long localUsage,Instant earliestLocalSlot) {}
    private record Identity(UUID id,String name,String external) {}
    public record Preview(Instant snapshotAt,int intervalMinutes,int localCap,boolean metaQuotaVerified,
        boolean dispatchIntegrated,String state,Source selected,List<Source> sources,List<Account> accounts,
        List<CompanySheetScheduleRules.Assignment> assignments) {}

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Preview preview(UUID w) {
        access.admin(w);
        Instant now=Objects.requireNonNull(db.queryForObject("SELECT transaction_timestamp()",OffsetDateTime.class)).toInstant();
        List<Source> sources=db.query("""
            SELECT s.id,s.brand_name,s.priority,count(d.source_id),
                count(d.source_id) FILTER (WHERE done.ok),
                count(d.source_id) FILTER (WHERE NOT done.ok)
            FROM company_sheet_sources s
            LEFT JOIN company_sheet_draft_rows d ON d.source_id=s.id
            LEFT JOIN LATERAL (
                SELECT EXISTS(SELECT 1 FROM publishing_jobs j
                    JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE j.post_id=d.post_id AND a.platform='THREADS'
                    AND j.status='PUBLISHED' AND nullif(btrim(j.published_url),'') IS NOT NULL) AS ok
            ) done ON true
            WHERE s.workspace_id=? AND s.target_platform='THREADS' AND s.desired_enabled=true
            GROUP BY s.id,s.brand_name,s.priority,s.created_at
            ORDER BY s.priority,s.created_at,s.id
            """,(rs,n)->new Source(rs.getObject(1,UUID.class),rs.getString(2),rs.getInt(3),
               rs.getLong(4),rs.getLong(5),rs.getLong(6)),w);
        // Do not skip an empty first source: it could contain approved, not-yet-imported rows.
        Source selected=sources.stream().filter(s->s.bound()==0 || s.unfinished()>0).findFirst().orElse(null);
        List<Account> accounts=new ArrayList<>();
        List<CompanySheetScheduleRules.Account> pool=new ArrayList<>();
        if(localCap>0) {
            var ids=db.query("""
                SELECT id,display_name,external_account_id FROM social_accounts
                WHERE workspace_id=? AND platform='THREADS' AND status='CONNECTED'
                  AND token_expires_at>now() AND nullif(btrim(external_account_id),'') IS NOT NULL
                ORDER BY id
                """,(rs,n)->new Identity(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3)),w);
            for(Identity a:ids) {
                List<Instant> usage=db.query("""
                    WITH jobs AS MATERIALIZED (
                      SELECT j.id,j.status,j.published_at FROM social_accounts alias
                      JOIN publishing_jobs j ON j.social_account_id=alias.id
                      WHERE alias.platform='THREADS' AND alias.external_account_id=?
                    ), attempts AS MATERIALIZED (
                      SELECT pa.publishing_job_id,pa.started_at FROM publishing_attempts pa
                      JOIN jobs j ON j.id=pa.publishing_job_id
                      WHERE pa.started_at>now()-interval '24 hours'
                    )
                    SELECT started_at AS used_at FROM attempts
                    UNION ALL
                    SELECT j.published_at FROM jobs j WHERE j.status='PUBLISHED'
                      AND j.published_at>now()-interval '24 hours'
                      AND NOT EXISTS(SELECT 1 FROM attempts a WHERE a.publishing_job_id=j.id)
                    ORDER BY used_at
                    """,(rs,n)->rs.getObject(1,OffsetDateTime.class).toInstant(),a.external());
                boolean blocked=Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(
                      SELECT 1 FROM social_accounts alias JOIN publishing_jobs j ON j.social_account_id=alias.id
                      WHERE alias.platform='THREADS' AND alias.external_account_id=?
                        AND j.status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW')
                    ) OR EXISTS(
                      SELECT 1 FROM social_accounts alias JOIN threads_sheet_auto_runs r ON r.account_id=alias.id
                      WHERE alias.platform='THREADS' AND alias.external_account_id=?
                        AND r.state IN ('QUEUED','PREPARING','RUNNING')
                    )
                    """,Boolean.class,a.external(),a.external()));
                pool.add(new CompanySheetScheduleRules.Account(a.id(),a.external(),usage,blocked));
                accounts.add(new Account(a.id(),a.name(),blocked,usage.size(),
                    blocked?null:CompanySheetScheduleRules.nextSlot(now,usage,localCap)));
            }
        }
        List<CompanySheetScheduleRules.Assignment> assigned=List.of();
        String state;
        if (localCap==0) state="INVALID_LOCAL_CAP";
        else if(selected==null) state="NO_BOUND_WORK";
        else if(selected.bound()==0) state="WAIT_IMPORT";
        else {
            var rows=db.query("""
                SELECT d.source_row_number,p.id FROM company_sheet_draft_rows d
                JOIN company_sheet_sources s ON s.id=d.source_id
                JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
                WHERE s.workspace_id=? AND s.id=? AND s.target_platform='THREADS' AND s.desired_enabled=true
                  AND p.status='DRAFT' AND p.approval_status='NOT_SUBMITTED'
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id)
                ORDER BY d.source_row_number LIMIT 100
                """,(rs,n)->new CompanySheetScheduleRules.Candidate(rs.getInt(1),rs.getObject(2,UUID.class)),w,selected.id());
            assigned=CompanySheetScheduleRules.nextWave(now,localCap,rows,pool);
            state=rows.isEmpty()?"WAIT_REVIEW_OR_EXISTING_JOBS":assigned.isEmpty()?"NO_FREE_ACCOUNT":"PREVIEW_ONLY";
        }
        return new Preview(now,5,localCap,false,false,state,selected,List.copyOf(sources),List.copyOf(accounts),assigned);
    }
}
