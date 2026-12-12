package com.socialhub.googlesheets.company;

import com.socialhub.grouppublishingtask.dispatch.UnipileAccountService;
import com.socialhub.grouppublishingtask.dispatch.UnipileManualPublishService;
import com.socialhub.postapproval.service.interfaces.PostApprovalService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** One scoped Group task at a time. Reuses the existing authorized one-shot transport. */
@Service
class CompanySheetGroupDispatch {
    private final JdbcTemplate db;
    private final CompanySheetDispatchGuard guard;
    private final UnipileAccountService accounts;
    private final UnipileManualPublishService publisher;
    private final PostApprovalService approvals;
    private final TransactionTemplate tx;
    private final CompanySheetFailureWriteback failureWriteback;
    CompanySheetGroupDispatch(JdbcTemplate db,CompanySheetDispatchGuard guard,UnipileAccountService accounts,
            UnipileManualPublishService publisher,PostApprovalService approvals,TransactionTemplate tx,
            CompanySheetFailureWriteback failureWriteback){
        this.db=db;this.guard=guard;this.accounts=accounts;this.publisher=publisher;this.approvals=approvals;this.tx=tx;this.failureWriteback=failureWriteback;
    }
    boolean configured(UUID w){
        if(!guard.groupEnabled())return false;
        try{return publisher.config(w).enabled();}catch(com.socialhub.common.ApiException e){return false;}
    }
    record Work(int row,UUID post,UUID task,String state,boolean mapped){}
    record Binding(String account,String hash){}
    String run(UUID w,UUID source){
        if(!configured(w))return "WORKER_DISABLED";
        UUID group=db.queryForObject("SELECT facebook_group_id FROM company_sheet_sources WHERE id=? AND workspace_id=? AND target_platform='FACEBOOK_GROUP'",UUID.class,source,w);
        if(group==null)return "REVIEW_DESTINATION";
        var rows=db.query("""
            SELECT d.source_row_number,d.post_id,t.id,
                CASE WHEN d.post_id IS NULL THEN 'REVIEW' WHEN t.id IS NULL THEN 'DRAFT'
                     WHEN t.status='PUBLISHED' AND wb.state IN ('REVIEW','AUTH_REQUIRED') THEN 'WRITEBACK_REVIEW'
                     WHEN t.status='PUBLISHED' THEN 'WAIT_WRITEBACK' ELSE t.status END,
                m.task_id IS NOT NULL AND m.task_id=t.id
            FROM company_sheet_draft_rows d
            LEFT JOIN group_publishing_tasks t ON t.post_id=d.post_id
            LEFT JOIN company_sheet_group_tasks m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
            LEFT JOIN company_sheet_receipt_writeback wb ON wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number AND wb.job_id=t.id
            WHERE d.source_id=? AND NOT coalesce(t.status='PUBLISHED' AND wb.state='WRITTEN' AND m.task_id=t.id,false)
            ORDER BY d.source_row_number,t.id LIMIT 2
            """,(rs,n)->new Work(rs.getInt(1),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getBoolean(5)),source);
        if(rows.isEmpty())return "IDLE";
        Work work=rows.getFirst();
        if(rows.size()>1&&work.row()==rows.get(1).row())return "MULTIPLE_JOBS_REVIEW";
        if(work.task()!=null&&!work.mapped())return "UNMANAGED_JOB_REVIEW";
        if("FAILED".equals(work.state())){
            failureWriteback.mark(w,source,work.row(),work.task(),true);
            return "REVIEW_FAILED";
        }
        if("READY".equals(work.state()))return send(w,group,work.task());
        if(!"DRAFT".equals(work.state()))return switch(work.state()){
            case "WAIT_WRITEBACK","WRITEBACK_REVIEW","PROCESSING" -> work.state();
            default -> "REVIEW_"+work.state();
        };
        var draft=guard.draft(source,work.row(),false);
        String media=guard.verifySource(draft);
        // Provider restrictions stop the workspace; never rotate to evade a restriction.
        if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM group_unipile_accounts WHERE workspace_id=? AND paused=true AND pause_reason IN ('HTTP_401','HTTP_403','HTTP_429'))",Boolean.class,w)))return "AUTH_REQUIRED";
        var candidates=accounts.list(w).stream().filter(a->"running".equals(a.status())&&!a.paused()&&!a.locked()).limit(10).toList();
        String account=null;
        for(var a:candidates){var membership=accounts.checkGroup(w,group,a.id());if(membership.eligible()&&membership.admin()){account=a.id();break;}}
        if(account==null)return "WAIT_ACCOUNT_OR_QUOTA";
        final String chosen=account;
        UUID task=Objects.requireNonNull(tx.execute(st->{
            var locked=guard.draft(source,work.row(),true);
            if(!locked.equals(draft))throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED");
            if(db.update("UPDATE posts SET status='READY' WHERE id=? AND workspace_id=? AND status='DRAFT' AND approval_status='NOT_SUBMITTED'",draft.post(),w)!=1)
                throw CompanySheetDispatchGuard.conflict("POST_CHANGED");
            approvals.submit(draft.post());approvals.approve(draft.post());
            db.queryForObject("SELECT set_config('app.company_sheet_group_create',?,true)",String.class,source.toString());
            UUID id=Objects.requireNonNull(db.queryForObject("INSERT INTO group_publishing_tasks(post_id,facebook_group_id,status,scheduled_at) VALUES(?,?,'READY',now()) RETURNING id",UUID.class,draft.post(),group));
            db.update("INSERT INTO company_sheet_group_tasks(task_id,source_id,source_row_number,media_snapshot) VALUES(?,?,?,?)",id,source,work.row(),media);
            accounts.bindCompanyTask(w,group,id,chosen);
            return id;
        }));
        return send(w,group,task);
    }
    private String send(UUID w,UUID group,UUID task){
        var binding=db.query("SELECT account_id,approved_sha256 FROM group_unipile_task_accounts WHERE workspace_id=? AND task_id=?",(rs,n)->new Binding(rs.getString(1),rs.getString(2)),w,task);
        if(binding.size()!=1)return "REVIEW_ACCOUNT_BINDING";
        var b=binding.getFirst();
        var result=publisher.publishCompanyBound(w,group,task,b.hash(),b.account(),guard);
        return "PUBLISHED".equals(result.status())?"WAIT_WRITEBACK":"REVIEW_"+result.status();
    }
}
