package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.maintenance.MaintenanceGate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Read-only verification of one confirmed receipt at its exact source tab and row. */
@Service
public class CompanySheetReceiptService {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetSourceService sources;
    private final GoogleSheetsPreviewService sheets;
    private final Semaphore slots=new Semaphore(2);
    public CompanySheetReceiptService(JdbcTemplate db,AccessService access,CompanySheetSourceService sources,GoogleSheetsPreviewService sheets){
        this.db=db;this.access=access;this.sources=sources;this.sheets=sheets;
    }
    private record Job(UUID jobId,String fingerprint,String status,String platform,UUID accountWorkspace,
                       String externalId,String url,OffsetDateTime at,String groupId) {}
    public record Preview(UUID sourceId,int row,UUID jobId,String state,Map<String,String> proposedCells,
                          boolean writebackIntegrated) {}
    public Preview preview(UUID workspace,UUID sourceId,int row){
        access.admin(workspace);
        if(row<2 || row>10001) throw new ApiException(HttpStatus.BAD_REQUEST,"row từ 2 đến 10001");
        if(!slots.tryAcquire()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đang bận; thử lại");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đang bảo trì");
            var source=sources.get(workspace,sourceId);
            boolean group="FACEBOOK_GROUP".equals(source.targetPlatform());
            var jobs=jobs(workspace,sourceId,row,group);
            if(jobs.size()!=1) return new Preview(sourceId,row,null,"NO_UNIQUE_JOB",Map.of(),false);
            Job j=jobs.getFirst();
            if(!"PUBLISHED".equals(j.status()) || !source.targetPlatform().equals(j.platform()) || !workspace.equals(j.accountWorkspace())
                    || !(group?j.at()!=null&&com.socialhub.grouppublishingtask.dispatch.GroupPublicationLink.matches(j.groupId(),j.url()):CompanySheetReceiptRules.validReceipt(j.platform(),j.externalId(),j.url(),j.at())))
                return new Preview(sourceId,row,j.jobId(),"NO_CONFIRMED_RECEIPT",Map.of(),false);
            String tab=sheets.tabNameForGid(workspace,source.spreadsheetUrl(),source.gid());
            if(tab==null || tab.isBlank() || tab.length()>80 || tab.contains("'") || tab.contains("\\n") || tab.contains("\\r"))
                throw new ApiException(HttpStatus.CONFLICT,"Tên tab không hợp lệ");
            String prefix="'"+tab+"'!";
            var header=sheets.preview(workspace,new GoogleSheetsDto.PreviewRequest(source.spreadsheetUrl(),prefix+"A1:Y1"));
            if(!source.spreadsheetId().equals(header.spreadsheetId()) || header.rows().size()!=1 || header.rows().getFirst().rowNumber()!=1)
                throw new ApiException(HttpStatus.CONFLICT,"Không xác minh được header");
            try {CompanySheetRows.validateHeader(header.rows().getFirst().cells());}
            catch(IllegalArgumentException e){throw new ApiException(HttpStatus.CONFLICT,"Header công ty đã thay đổi");}
            var live=sheets.preview(workspace,new GoogleSheetsDto.PreviewRequest(source.spreadsheetUrl(),prefix+"A"+row+":Y"+row));
            if(!source.spreadsheetId().equals(live.spreadsheetId()) || live.rows().size()!=1 || live.rows().getFirst().rowNumber()!=row
                    || !tab.equals(sheets.tabNameForGid(workspace,source.spreadsheetUrl(),source.gid())))
                return new Preview(sourceId,row,j.jobId(),"REVIEW_SOURCE",Map.of(),false);
            // Detect changed DB receipt while Google read was in flight. Preview is not write permission.
            if(!jobs.equals(jobs(workspace,sourceId,row,group))) return new Preview(sourceId,row,j.jobId(),"REVIEW_RECEIPT",Map.of(),false);
            var plan=group?CompanySheetReceiptRules.planGroup(row,j.fingerprint(),live.rows().getFirst().cells(),j.groupId(),j.url(),j.at())
                :CompanySheetReceiptRules.plan(j.platform(),row,j.fingerprint(),live.rows().getFirst().cells(),j.externalId(),j.url(),j.at());
            return new Preview(sourceId,row,j.jobId(),plan.state().name(),plan.proposedCells(),false);
        } finally {slots.release();}
    }
    private List<Job> jobs(UUID workspace,UUID source,int row,boolean group){
        String sql=group?"""
            SELECT t.id,d.fingerprint,t.status,s.target_platform,g.workspace_id,i.remote_post_id,t.published_url,t.published_at,g.external_group_id
            FROM company_sheet_sources s JOIN company_sheet_draft_rows d ON d.source_id=s.id
            JOIN company_sheet_group_tasks m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
            JOIN group_publishing_tasks t ON t.id=m.task_id AND t.post_id=d.post_id AND t.facebook_group_id=s.facebook_group_id
            JOIN posts p ON p.id=t.post_id AND p.workspace_id=s.workspace_id
            JOIN facebook_groups g ON g.id=t.facebook_group_id AND g.workspace_id=s.workspace_id
            JOIN group_dispatch_inbox i ON i.task_id=t.id AND i.state='PUBLISHED' AND i.result_code='PROVIDER_CONFIRMED'
            JOIN group_dispatch_outbox o ON o.event_id=i.event_id AND o.task_id=t.id AND o.state='DIRECT_RESERVED'
            WHERE s.workspace_id=? AND s.id=? AND d.source_row_number=? AND s.target_platform='FACEBOOK_GROUP'
            AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=p.id AND other.id<>t.id)
            AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id)
            ORDER BY t.id LIMIT 2
            """:"""
            SELECT j.id,d.fingerprint,j.status,a.platform,a.workspace_id,j.external_post_id,j.published_url,j.published_at,NULL::text
            FROM company_sheet_sources s JOIN company_sheet_draft_rows d ON d.source_id=s.id
            JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
            JOIN publishing_jobs j ON j.post_id=p.id
            JOIN company_sheet_dispatch_jobs m ON m.job_id=j.id AND m.source_id=d.source_id AND m.source_row_number=d.source_row_number
            LEFT JOIN social_accounts a ON a.id=j.social_account_id
            WHERE s.workspace_id=? AND s.id=? AND d.source_row_number=?
              AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id AND other.id<>j.id)
              ORDER BY j.id LIMIT 2
            """;
        return db.query(sql,(rs,n)->new Job(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getObject(5,UUID.class),rs.getString(6),rs.getString(7),rs.getObject(8,OffsetDateTime.class),rs.getString(9)),workspace,source,row);
    }
}
