package com.socialhub.googlesheets.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import java.util.UUID;
import java.io.IOException;

/** Only fixed diagnostic codes; never expose credentials, URLs or upstream messages. */
public final class GoogleSheetsReadFailure {
    private GoogleSheetsReadFailure() {}
    public enum Reason { AUTH_REJECTED, SCOPE_INSUFFICIENT, API_UNAVAILABLE, PERMISSION_DENIED, UNCLASSIFIED_403 }
    static Reason classify(ObjectMapper mapper,Object body,int status) {
        if(status==401) return Reason.AUTH_REJECTED;
        try {
            JsonNode root;
            if(body instanceof String text&&text.length()<=16384) root=mapper.readTree(text);
            else if(body instanceof byte[] bytes&&bytes.length<=16384) root=mapper.readTree(bytes);
            else return Reason.UNCLASSIFIED_403;
            if(root==null) return Reason.UNCLASSIFIED_403;
            var error=root.path("error");
            for(var detail:error.path("details")) {
                if(!"type.googleapis.com/google.rpc.ErrorInfo".equals(detail.path("@type").asText())
                        ||!"googleapis.com".equals(detail.path("domain").asText())) continue;
                switch(detail.path("reason").asText()) {
                    case "ACCESS_TOKEN_SCOPE_INSUFFICIENT": return Reason.SCOPE_INSUFFICIENT;
                    case "SERVICE_DISABLED": return Reason.API_UNAVAILABLE;
                    default: break;
                }
            }
            for(var entry:error.path("errors")) {
                if("accessNotConfigured".equals(entry.path("reason").asText())) return Reason.API_UNAVAILABLE;
            }
            if("PERMISSION_DENIED".equals(error.path("status").asText())) return Reason.PERMISSION_DENIED;
        } catch(IOException|RuntimeException ignored) {}
        return Reason.UNCLASSIFIED_403;
    }
    public static ApiException report(ObjectMapper mapper,Object body,UUID workspace,boolean dedicated,String operation,int status) {
        Reason reason=classify(mapper,body,status);
        LoggerFactory.getLogger(GoogleSheetsReadFailure.class).warn(
                "[SHEETS-AUTH] workspace={} dedicated={} operation={} upstream_http={} reason={}",
                workspace,dedicated,operation,status,reason);
        String message=switch(reason) {
            case AUTH_REJECTED -> "Google từ chối xác thực quyền đọc Sheet. Kiểm tra kết nối Google.";
            case SCOPE_INSUFFICIENT -> "Token Google thiếu quyền API cần thiết để đọc Sheet. Liên hệ quản trị viên.";
            case API_UNAVAILABLE -> "Google Sheets API chưa khả dụng với cấu hình hiện tại. Kiểm tra API trong Google Cloud.";
            case PERMISSION_DENIED, UNCLASSIFIED_403 -> "Google từ chối quyền đọc Sheet. Kiểm tra service account, quyền chia sẻ và chính sách Google.";
        };
        return new ApiException(HttpStatus.FORBIDDEN,message);
    }
}
