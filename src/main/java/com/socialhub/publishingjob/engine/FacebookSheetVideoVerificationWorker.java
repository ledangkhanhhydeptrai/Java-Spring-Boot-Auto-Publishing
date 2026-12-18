package com.socialhub.publishingjob.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.facebookoauth.storage.FacebookTokenStorage;
import com.socialhub.googlesheets.service.ConfirmedLinkSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** Read-only verification of accepted Sheet VIDEO uploads. Never invokes upload or publishing APIs. */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix="app.runtime",name="role",havingValue="api",matchIfMissing=true)
public class FacebookSheetVideoVerificationWorker {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final FacebookTokenStorage tokenStorage;
    private final com.socialhub.threads.ThreadsEgressRoutes egress;
    private final ObjectProvider<ConfirmedLinkSyncService> syncProvider;
    @Value("${app.facebook.sheet-run.enabled:false}") private boolean enabled;
    @Value("${app.company-sheet.fanpage-dispatch.enabled:false}") private boolean companyEnabled;
    @Value("${app.publisher-enabled:false}") private boolean publisherEnabled;
    @Value("${FACEBOOK_PUBLISHING_MODE:MOCK}") private String mode;
    @Value("${META_BASE_URL:http://127.0.0.1:9090}") private String base;
    @Value("${META_GRAPH_VERSION:v23.0}") private String version;
    private static final Pattern ACCEPTED=Pattern.compile("^Video uploaded to Meta [(]id=([0-9]+)[)]; check processing and public permalink before confirming publication$");
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private record Accepted(UUID job,int attempt,String message,UUID workspace,String page,UUID binding) {}

    @Scheduled(fixedDelayString="${app.facebook.sheet-video-verify-poll-ms:15000}")
    public void reconcile() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if((!enabled&&!companyEnabled)||!publisherEnabled||!"LIVE".equalsIgnoreCase(mode)||!"https://graph.facebook.com".equals(base)
                    ||version==null||!version.matches("v[0-9]+\\.[0-9]+"))return;
            try {
                var jobs=db.query("""
                    SELECT j.id,j.attempt_count,j.last_error,a.workspace_id,a.external_account_id,j.facebook_connection_id
                    FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
                    JOIN publishing_attempts pa ON pa.publishing_job_id=j.id AND pa.attempt_number=j.attempt_count
                    LEFT JOIN facebook_sheet_video_checks v ON v.job_id=j.id AND v.attempt_number=j.attempt_count
                    WHERE j.status='NEEDS_REVIEW' AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
                      AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND j.facebook_connection_id IS NOT NULL
                      AND pa.status='UNKNOWN' AND pa.error_message=j.last_error
                      AND j.last_error ~ '^Video uploaded to Meta [(]id=[0-9]+[)]; check processing and public permalink before confirming publication$'
                      AND (SELECT COUNT(*) FROM post_media m WHERE m.post_id=j.post_id)=1
                      AND EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=j.post_id AND m.media_type='VIDEO')
                      AND ((? AND EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b JOIN fanpage_pilot_control g ON g.run_id=b.bulk_run_id
                          AND g.workspace_id=a.workspace_id WHERE b.publishing_job_id=j.id))
                        OR (? AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m JOIN company_sheet_sources s ON s.id=m.source_id
                          JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number
                          WHERE m.job_id=j.id AND d.post_id=j.post_id AND s.workspace_id=a.workspace_id AND s.target_platform='FACEBOOK_PAGE')))
                      AND (v.last_checked_at IS NULL OR v.last_checked_at<NOW()-INTERVAL '15 seconds')
                    ORDER BY v.last_checked_at NULLS FIRST,j.id LIMIT 5
                    """,(r,n)->new Accepted(r.getObject(1,UUID.class),r.getInt(2),r.getString(3),r.getObject(4,UUID.class),r.getString(5),r.getObject(6,UUID.class)),enabled,companyEnabled);
                for(var job:jobs)try { verify(job); }catch(Exception ex){log.warn("[VIDEO VERIFY] deferred job={} type={}",job.job(),ex.getClass().getSimpleName());}
            }catch(RuntimeException ex){log.warn("[VIDEO VERIFY] scan deferred: {}",ex.getClass().getSimpleName());}
        }
    }
    private void verify(Accepted j)throws Exception {
        var match=ACCEPTED.matcher(j.message());
        if(!match.matches()||j.page()==null||!j.page().matches("[0-9]+")||j.workspace()==null||j.binding()==null)return;
        String id=match.group(1);
        // The check row is only a read throttle, not evidence of a publication.
        int claimed=db.update("""
            INSERT INTO facebook_sheet_video_checks(job_id,attempt_number,last_checked_at) VALUES (?,?,NOW())
            ON CONFLICT(job_id,attempt_number) DO UPDATE SET last_checked_at=NOW()
            WHERE facebook_sheet_video_checks.last_checked_at<NOW()-INTERVAL '15 seconds'
            """,j.job(),j.attempt());
        if(claimed!=1)return;
        String token=tokenStorage.getPageAccessToken(j.workspace(),j.page(),j.binding());
        if(token==null||token.isBlank())return;
        HttpClient http=egress.forJob(j.job(),HTTP);
        String verifiedUrl="";
        try {
            JsonNode node=graph(http,id,"id,status,permalink_url",token);
            if(id.equals(node.path("id").asText("")) && "published".equalsIgnoreCase(
                node.path("status").path("publishing_phase").path("publish_status").asText("")))
                verifiedUrl=absolute(node.path("permalink_url").asText(""));
        }catch(Exception ignored){ /* A separate Page post read can still confirm publication. */ }
        if(!valid(verifiedUrl)) verifiedUrl=findPublishedPost(http,j.page(),id,token);
        if(!valid(verifiedUrl))return;
        final String url=verifiedUrl;
        transactions.executeWithoutResult(tx->{
            int changed=db.update("""
                UPDATE publishing_jobs j SET status='PUBLISHED',external_post_id=?,published_url=?,published_at=NOW(),
                    last_error=NULL,locked_until=NULL,next_retry_at=NULL
                WHERE j.id=? AND j.status='NEEDS_REVIEW' AND j.attempt_count=? AND j.last_error=?
                  AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
                  AND j.facebook_connection_id=?
                  AND EXISTS(SELECT 1 FROM social_accounts a WHERE a.id=j.social_account_id AND a.workspace_id=?
                    AND a.external_account_id=? AND a.platform='FACEBOOK_PAGE')
                  AND EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
                    AND pa.attempt_number=j.attempt_count AND pa.status='UNKNOWN' AND pa.error_message=j.last_error)
                  AND ((? AND EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b JOIN fanpage_pilot_control g ON g.run_id=b.bulk_run_id
                    AND g.workspace_id=? WHERE b.publishing_job_id=j.id)) OR (? AND EXISTS(
                    SELECT 1 FROM company_sheet_dispatch_jobs m JOIN company_sheet_sources s ON s.id=m.source_id
                    JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number
                    WHERE m.job_id=j.id AND d.post_id=j.post_id AND s.workspace_id=? AND s.target_platform='FACEBOOK_PAGE')))
                """,id,url,j.job(),j.attempt(),j.message(),j.binding(),j.workspace(),j.page(),enabled,j.workspace(),companyEnabled,j.workspace());
            if(changed!=1)return;
            if(db.update("UPDATE publishing_attempts SET status='SUCCESS',error_message=NULL WHERE publishing_job_id=? AND attempt_number=? AND status='UNKNOWN' AND error_message=?",j.job(),j.attempt(),j.message())!=1)
                throw new IllegalStateException("Video attempt changed during verification");
            db.update("""
                UPDATE excel_import_rows e SET processing_status='PUBLISHED',published_at=j.published_at,published_url=j.published_url
                FROM publishing_jobs j WHERE j.id=? AND j.post_id=e.post_id AND e.processing_status IN ('IMPORTED','AUTO_SCHEDULED','PUBLISHED')
                """,j.job());
            completeBulkRunIfAllPublished(j.job());
            var sync=syncProvider.getIfAvailable();if(sync!=null)sync.syncPublishedFanpageJobAfterCommit(j.job());
            log.info("[VIDEO VERIFY] confirmed PUBLISHED job={}",j.job());
        });
    }
    private String findPublishedPost(HttpClient http,String page,String video,String token)throws Exception {
        // Graph may omit publishing_phase for an ordinary Video. Match a real published Page post,
        // never guess a Page post ID from the uploaded video ID.
        String cursor="";
        for(int i=0;i<3;i++) {
            JsonNode data=graphPath(http,page+"/published_posts?fields=id,object_id,is_published,permalink_url&limit=25"+cursor,token);
            for(JsonNode post:data.path("data")) {
                if(video.equals(post.path("object_id").asText("")) && post.path("is_published").isBoolean()
                        && post.path("is_published").asBoolean() && valid(absolute(post.path("permalink_url").asText(""))))
                    return absolute(post.path("permalink_url").asText(""));
            }
            String after=data.path("paging").path("cursors").path("after").asText("");
            if(after.isBlank()||!data.path("paging").hasNonNull("next"))break;
            cursor="&after="+java.net.URLEncoder.encode(after,java.nio.charset.StandardCharsets.UTF_8);
        }
        return "";
    }
    private static String absolute(String raw) {
        return raw.startsWith("/")&&!raw.startsWith("//")?"https://www.facebook.com"+raw:raw;
    }
    private JsonNode graph(HttpClient http,String id,String fields,String token)throws Exception {
        return graphPath(http,id+"?fields="+fields,token);
    }
    private JsonNode graphPath(HttpClient http,String path,String token)throws Exception {
        var req=HttpRequest.newBuilder(URI.create(base+"/"+version+"/"+path)).timeout(Duration.ofSeconds(20))
                .header("Authorization","Bearer "+token).GET().build();
        var response=http.send(req,HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200)throw new IllegalStateException("Graph HTTP "+response.statusCode());
        return json.readTree(response.body());
    }
    private static boolean valid(String link){
        try{var u=URI.create(link);String h=u.getHost();return "https".equalsIgnoreCase(u.getScheme())&&h!=null&&u.getUserInfo()==null&&u.getPort()==-1
                    &&(h.equalsIgnoreCase("facebook.com")||h.toLowerCase(Locale.ROOT).endsWith(".facebook.com"))&&u.getPath()!=null&&!u.getPath().isBlank();}
        catch(IllegalArgumentException ex){return false;}
    }
    private void completeBulkRunIfAllPublished(UUID publishedJobId) {
        List<UUID> runIds = db.query("""
                        SELECT br.id
                        FROM facebook_bulk_runs br
                        JOIN facebook_bulk_run_jobs bj
                          ON bj.bulk_run_id = br.id
                        WHERE bj.publishing_job_id = ?
                          AND br.status = 'RUNNING'
                        ORDER BY br.id
                        FOR UPDATE OF br
                        """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                publishedJobId
        );

        for (UUID runId : runIds) {
            int completed = db.update("""
                    UPDATE facebook_bulk_runs br
                    SET status = 'COMPLETED',
                        finished_at = NOW()
                    WHERE br.id = ?
                      AND br.status = 'RUNNING'
                      AND EXISTS (
                          SELECT 1
                          FROM facebook_bulk_run_jobs bj
                          WHERE bj.bulk_run_id = br.id
                      )
                      AND NOT EXISTS (
                          SELECT 1
                          FROM facebook_bulk_run_jobs bj
                          JOIN publishing_jobs j
                            ON j.id = bj.publishing_job_id
                          WHERE bj.bulk_run_id = br.id
                            AND j.status IS DISTINCT FROM 'PUBLISHED'
                      )
                    """, runId);

            if (completed == 1) {
                log.info("[FACEBOOK BULK] Completed run={} after published job={}",
                        runId, publishedJobId);
            }
        }
    }

}
