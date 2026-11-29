package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

/** One explicitly confirmed, previously bound test-group post. No polling, account switching or retry. */
@Service
public class GroupSheetConfirmedExecution {
    private final JdbcTemplate db;
    private final UnipileAccountService accounts;
    private final UnipileManualPublishService publisher;
    public GroupSheetConfirmedExecution(JdbcTemplate db,UnipileAccountService accounts,UnipileManualPublishService publisher) {
        this.db=db;this.accounts=accounts;this.publisher=publisher;
    }
    public record Prepared(int row,UUID taskId,UUID postId,String content,String accountId,String accountName,
                           int mediaCount,List<String> mediaUrls,String approvedHash,String previewToken) {}
    record Ref(String source,String publicUrl) {}
    public static List<String> mediaUrls(String first,String second) {
        List<String> urls=new ArrayList<>();
        for(String cell:new String[]{first,second}) if(cell!=null) for(String line:cell.split("\\R")) {
            String url=line.trim(); if(!url.isEmpty()) urls.add(url);
        }
        return List.copyOf(urls);
    }
    static boolean sameMedia(List<String> sheet,List<Ref> db) {
        if(sheet.size()!=db.size()) return false;
        for(int i=0;i<sheet.size();i++) {
            String url=sheet.get(i);var ref=db.get(i);
            if(url.isBlank() || (!url.equals(ref.source()) && !url.equals(ref.publicUrl()))) return false;
        }
        return true;
    }
    static String token(Object... values) {
        var b=new StringBuilder();
        for(Object value:values) {String text=Objects.toString(value,"");b.append(text.length()).append(':').append(text);}
        return UnipilePilotPayload.hash(b.toString());
    }
    public Prepared prepare(UUID workspace,UUID connection,UUID group,UUID task,int row,String content,List<String> sheetMedia) {
        if(task==null || content.isBlank() || row<2) return null;
        try {
            if(!publisher.config(workspace).enabled()) return null;
            var binding=accounts.binding(workspace,task);
            var payloads=UnipilePilotPayload.load(db,workspace,group,task);
            if(binding==null || payloads.size()!=1) return null;
            var payload=payloads.getFirst();
            if(!content.equals(payload.text()) || !UnipileManualPublishService.validReady(payload,binding.hash())) return null;
            var authorized=accounts.list(workspace).stream().filter(a->a.id().equals(binding.accountId()) && "running".equals(a.status()) && !a.locked() && !a.paused()).toList();
            if(authorized.size()!=1) return null;
            var refs=db.query("SELECT source_url,public_url FROM post_media WHERE post_id=? ORDER BY display_order,id",(rs,n)->new Ref(rs.getString(1),rs.getString(2)),payload.postId());
            if(!sameMedia(sheetMedia,refs) || refs.size()!=payload.mediaCount()) return null;
            String fingerprint=token(workspace,connection,group,task,payload.postId(),row,content,binding.accountId(),binding.hash(),sheetMedia.size(),token(sheetMedia.toArray()));
            return new Prepared(row,task,payload.postId(),content,binding.accountId(),authorized.getFirst().name(),sheetMedia.size(),List.copyOf(sheetMedia),binding.hash(),fingerprint);
        } catch(ApiException e) { return null; }
    }
    public UnipileManualPublishService.Result execute(UUID workspace,UUID group,Prepared candidate) {
        if(candidate==null) throw new ApiException(HttpStatus.CONFLICT,"No confirmed Group candidate");
        return publisher.publishBound(workspace,group,candidate.taskId(),candidate.approvedHash(),true,candidate.accountId());
    }
}
