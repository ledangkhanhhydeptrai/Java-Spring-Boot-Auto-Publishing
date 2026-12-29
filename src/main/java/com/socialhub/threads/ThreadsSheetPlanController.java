package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.implement.ExcelThreadsBridgeService;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Bounded schedule preparation only. No direct publishing, no new import, no scheduler. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/threads/sheet-plan")
public class ThreadsSheetPlanController {
    private static final Pattern URL=Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID=Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private static final ZoneId ZONE=ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsSyncService sync;
    private final ExcelThreadsBridgeService bridge;
    private final boolean enabled;
    private final ThreadsAppAvailability availability;
    public ThreadsSheetPlanController(JdbcTemplate db, AccessService access, GoogleSheetsSyncService sync,
        ExcelThreadsBridgeService bridge, ThreadsAppAvailability availability,
        @Value("${app.threads.sheet-pilot.enabled:false}") boolean pilot,
        @Value("${app.threads.publisher-enabled:false}") boolean scheduled,
        @Value("${app.automation.live.enabled:false}") boolean live,
        @Value("${app.publisher-enabled:false}") boolean facebook,
        @Value("${app.threads.auto-planner.enabled:false}") boolean planner,
        @Value("${APP_EXCEL_ORCHESTRATOR_WORKER_ENABLED:false}") boolean excel,
        @Value("${app.google-sheets.auto-sync-worker-enabled:false}") boolean syncWorker,
        @Value("${app.automation.queue.enabled:false}") boolean queue) {
        this.db=db;this.access=access;this.sync=sync;this.bridge=bridge;this.availability=availability;
        this.enabled=pilot&&!scheduled&&!live&&!facebook&&!planner&&!excel&&!syncWorker&&!queue;
    }
    public record Request(String spreadsheetUrl,String anchor,String token,Boolean confirm) {}
    public record Preview(int sheetRows,Map<String,Integer> reasons,boolean enabled,Integer row,String account,
                          String content,String scheduledAt,String anchor,String token,String note) {}
    public record Result(int created,String message) {}
    private record Account(UUID id,String name) {}
    private record Row(int row,UUID importId,UUID postId,Integer localRow,String content,String hash,String reason,String sheetDate,LocalDate importDate,LocalTime importTime) {}
    private record Plan(Preview view,UUID connection,Account account,Row row,ExcelThreadsBridgeService.Request bridgeRequest,String bridgeToken) {}
    @PostMapping("/preview")
    public synchronized Preview preview(@PathVariable UUID workspaceId,@RequestBody Request request) {
        access.admin(workspaceId);
        return plan(workspaceId,request,false).view();
    }
    @PostMapping("/prepare")
    public synchronized Result prepare(@PathVariable UUID workspaceId,@RequestBody Request request) {
        access.admin(workspaceId);
        if(!enabled || request==null || !Boolean.TRUE.equals(request.confirm()) || request.token()==null) throw conflict("Preparation disabled or missing confirmation");
        Plan p=plan(workspaceId,request,true);
        if(p.view().token()==null || !p.view().token().equals(request.token())) throw conflict("Sheet, account or plan changed; preview again");
        var r=p.bridgeRequest();
        var result=bridge.plan(workspaceId,p.row().importId(),new ExcelThreadsBridgeService.Request(r.threadsAccountId(),r.startDate(),r.startTime(),r.intervalMinutes(),1,false,true,p.bridgeToken(),r.fromRow(),r.toRow()));
        if(result.created()!=1) throw conflict("No new schedule created; refresh and review existing jobs");
        return new Result(1,"Đã tạo một lịch. Chưa gửi Threads; worker vẫn tắt.");
    }
    private Plan plan(UUID workspace,Request request,boolean confirming) {
        if(request==null || request.spreadsheetUrl()==null || request.spreadsheetUrl().length()>2048) throw conflict("Registered Google Sheets URL required");
        String url=request.spreadsheetUrl().trim();var m=URL.matcher(url);var g=GID.matcher(url);
        if(!m.matches() || !g.find()) throw conflict("Registered tab URL with gid required");
        String gid=g.group(1);while(g.find()) if(!gid.equals(g.group(1))) throw conflict("Conflicting tab gid");
        var connections=db.query("""
          SELECT id FROM google_sheet_connections c WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=?
            AND NOT c.threads_isolated
                  AND NOT EXISTS(SELECT 1 FROM google_sheet_connections isolated
                    WHERE isolated.workspace_id=c.workspace_id AND isolated.spreadsheet_id=c.spreadsheet_id
                      AND isolated.tab_gid=c.tab_gid AND isolated.threads_isolated)
                  AND tab_name IS NOT NULL AND btrim(tab_name)<>'' AND writeback_enabled=TRUE
            AND EXISTS(SELECT 1 FROM google_sheet_import_links l WHERE l.connection_id=c.id AND l.workspace_id=c.workspace_id AND l.enabled=TRUE)
          """,(rs,n)->rs.getObject(1,UUID.class),workspace,m.group(1),gid);
        if(connections.size()!=1) throw conflict("Sheet must be registered, linked and writeback enabled");
        UUID connection=connections.getFirst();var refreshed=sync.syncNow(workspace,connection);
        if(!"SYNCED".equals(refreshed.status())) throw conflict("Sheet sync not confirmed");
        var accounts=db.query("""
          SELECT id,display_name FROM social_accounts WHERE workspace_id=? AND platform='THREADS' AND status='CONNECTED' AND token_expires_at>now()
          ORDER BY id
          """,(rs,n)->new Account(rs.getObject(1,UUID.class),rs.getString(2)),workspace);
        Account account=accounts.size()==1 && availability.eligibleForAllocation(workspace,accounts.getFirst().id())?accounts.getFirst():null;
        List<Row> rows=db.query("""
          WITH linked AS (
            SELECT e.id AS import_id,r.source_row_number AS local_row,p.id AS post_id,p.content,p.status,p.approval_status,
                   r.source_publish_date,e.publish_time,r.processing_status,
                   count(*) OVER(PARTITION BY p.content) AS matches
            FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
            JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
            WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled=TRUE
          ), sheet AS (
            SELECT s.*,count(*) OVER(PARTITION BY s.content) AS matches FROM google_sheet_staged_rows s WHERE s.connection_id=? AND s.present_in_sheet=TRUE
          ) SELECT s.source_row_number,l.import_id,l.post_id,l.local_row,s.content,s.row_hash,
            CASE
              WHEN COALESCE(btrim(s.source_published_url),'')<>'' THEN 'ALREADY_LINKED_H'
              WHEN NOT s.publish_eligible THEN 'SHEET_STATUS_OR_CONTENT'
              WHEN s.matches<>1 THEN 'DUPLICATE_SHEET_CONTENT'
              WHEN l.post_id IS NULL THEN 'NO_UNIQUE_IMPORT_MATCH'
              WHEN l.processing_status LIKE 'SKIPPED_%' THEN 'IMPORT_SKIPPED'
              WHEN EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id JOIN posts p ON p.id=j.post_id
                  WHERE a.platform='THREADS' AND p.workspace_id=? AND p.content=s.content) THEN 'EXISTING_THREADS_JOB'
              WHEN l.approval_status IS DISTINCT FROM 'APPROVED' OR l.status NOT IN ('READY','SCHEDULED') THEN 'NOT_APPROVED_OR_READY'
              WHEN char_length(s.content) NOT BETWEEN 1 AND 500 THEN 'CONTENT_LENGTH'
              WHEN l.source_publish_date IS NULL OR l.publish_time IS NULL THEN 'MISSING_IMPORT_DATE_TIME'
              WHEN EXISTS(SELECT 1 FROM posts other WHERE other.workspace_id=? AND other.content=s.content AND other.id<>l.post_id) THEN 'DUPLICATE_POST_CONTENT'
              WHEN (SELECT count(*) FROM excel_import_rows r WHERE r.import_id=l.import_id AND r.source_row_number=l.local_row)<>1 THEN 'AMBIGUOUS_IMPORT_ROW'
              WHEN ARRAY(SELECT btrim(u) FROM unnest(ARRAY[s.image_1,s.image_2]) u WHERE NULLIF(btrim(u),'') IS NOT NULL)
                <> ARRAY(SELECT btrim(pm.public_url) FROM post_media pm WHERE pm.post_id=l.post_id ORDER BY pm.display_order,pm.id) THEN 'MEDIA_MISMATCH'
              WHEN EXISTS(SELECT 1 FROM post_media pm WHERE pm.post_id=l.post_id AND (pm.media_type IS NULL OR pm.public_url IS NULL OR NOT ((pm.media_type='IMAGE' AND pm.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$') OR (pm.media_type IN ('VIDEO','REEL') AND pm.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$')))) THEN 'MEDIA_INVALID'
              WHEN EXISTS(SELECT 1 FROM post_media pm WHERE pm.post_id=l.post_id AND pm.media_type IN ('VIDEO','REEL')) AND (SELECT count(*) FROM post_media pm WHERE pm.post_id=l.post_id)<>1 THEN 'MEDIA_MIXED'
              ELSE 'CANDIDATE'
            END AS reason,s.source_publish_date,l.source_publish_date,l.publish_time
          FROM sheet s LEFT JOIN linked l ON l.content=s.content AND l.matches=1 ORDER BY s.source_row_number
          """,(rs,n)->new Row(rs.getInt(1),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getObject(4,Integer.class),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getObject(9,LocalDate.class),rs.getObject(10,LocalTime.class)),connection,workspace,connection,workspace,workspace);
        Map<String,Integer> reasons=new LinkedHashMap<>();
        LocalDateTime now=LocalDateTime.now(ZONE);
        Row candidate=null;
        LocalDateTime anchor=null;
        for(Row row:rows) {
            String reason=row.reason();
            if("CANDIDATE".equals(reason)) {
                DateCheck check=checkDate(row.sheetDate(),row.importDate(),row.importTime(),now);
                reason=check.reason();
                if("CANDIDATE".equals(reason) && (anchor==null || check.time().isBefore(anchor))) {
                    candidate=row;anchor=check.time();
                }
            }
            reasons.merge(reason,1,Integer::sum);
        }
        String note=account==null?"Cần đúng một tài khoản Threads OAuth còn hạn trong workspace; không tự chọn giữa nhiều tài khoản.":candidate==null?"Không có dòng đủ điều kiện tạo lịch mới. Xem lý do bên dưới.":null;
        if(note!=null) return empty(refreshed.readRows(),reasons,note,connection);
        Boolean active=db.queryForObject("SELECT EXISTS(SELECT 1 FROM publishing_jobs WHERE social_account_id=? AND status IN ('PROCESSING','NEEDS_REVIEW'))",Boolean.class,account.id());
        if(Boolean.TRUE.equals(active)) return empty(refreshed.readRows(),reasons,"Tài khoản có job đang xử lý hoặc cần kiểm tra; chưa tạo lịch.",connection);
        if(confirming && !anchor.toString().equals(request.anchor())) throw conflict("Excel schedule changed; preview again");
        final Row selected=candidate;
        var br=new ExcelThreadsBridgeService.Request(account.id(),anchor.toLocalDate(),anchor.toLocalTime(),1440,1,true,false,null,candidate.localRow(),candidate.localRow());
        var bp=bridge.plan(workspace,candidate.importId(),br);
        var proposed=bp.rows().stream().filter(r->"READY_TO_CREATE".equals(r.action())&&selected.postId().equals(r.postId())).toList();
        if(bp.eligible()!=1||proposed.size()!=1) return empty(refreshed.readRows(),reasons,"Bộ lập lịch hiện có từ chối dòng đầu tiên; không thay giờ hay bỏ qua kiểm tra.",connection);
        var scheduled=proposed.getFirst().scheduledAt();
        if(scheduled==null || !scheduled.toInstant().equals(anchor.atZone(ZONE).toInstant()))
            return empty(refreshed.readRows(),reasons,"Lịch đề xuất khác ngày giờ Excel; không tạo lịch.",connection);
        String schedule=scheduled.toString();
        String token=hash(workspace+"|"+connection+"|"+candidate+"|"+account+"|"+anchor+"|"+schedule+"|"+bp.previewToken());
        return new Plan(new Preview(refreshed.readRows(),reasons,enabled,candidate.row(),account.name(),candidate.content(),schedule,anchor.toString(),token,"Chỉ chuẩn bị một lịch đúng ngày giờ Excel; nếu chỉ có ngày, dùng giờ đã lưu khi import. Không đăng thật."),connection,account,candidate,br,bp.previewToken());
    }
    private record DateCheck(String reason,LocalDateTime time) {}
    private static DateCheck checkDate(String raw,LocalDate imported,LocalTime importedTime,LocalDateTime now) {
        if(raw==null || raw.isBlank()) return new DateCheck("MISSING_SHEET_DATE",null);
        String value=raw.trim();
        if(!value.matches("(?:\\d{1,2}/\\d{1,2}/\\d{4}|\\d{4}-\\d{2}-\\d{2})(?:[ T]\\d{1,2}:\\d{2}(?::\\d{2})?)?")) return new DateCheck("INVALID_SHEET_DATE",null);
        try {
            String[] parts=value.split("[ T]",2);
            LocalDate date=parts[0].contains("/")?LocalDate.parse(parts[0],java.time.format.DateTimeFormatter.ofPattern("d/M/uuuu",Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT)):LocalDate.parse(parts[0]);
            LocalTime time=parts.length==2?LocalTime.parse(parts[1],java.time.format.DateTimeFormatter.ofPattern("H:mm[:ss]",Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT)):importedTime;
            if(time==null) return new DateCheck("MISSING_IMPORT_DATE_TIME",null);
            if(!date.equals(imported)||!time.equals(importedTime)) return new DateCheck("SHEET_IMPORT_SCHEDULE_MISMATCH",null);
            LocalDateTime target=date.atTime(time);
            if(!target.isAfter(now)) return new DateCheck("SHEET_DATE_OVERDUE",null);
            if(!target.isAfter(now.plusMinutes(5))) return new DateCheck("SHEET_DATE_TOO_CLOSE",null);
            return new DateCheck("CANDIDATE",target);
        } catch(DateTimeException e) {return new DateCheck("INVALID_SHEET_DATE",null);}
    }
    private Plan empty(int rows,Map<String,Integer> reasons,String note,UUID connection) {return new Plan(new Preview(rows,reasons,enabled,null,null,null,null,null,null,note),connection,null,null,null,null);}
    private static String hash(String value) {try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));} catch(Exception e){throw new IllegalStateException(e);}}
    private static ApiException conflict(String message){return new ApiException(HttpStatus.CONFLICT,message);}
}
