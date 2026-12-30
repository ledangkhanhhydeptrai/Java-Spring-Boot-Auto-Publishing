package com.socialhub.googlesheets.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public final class GoogleSheetsReadFailureSmoke {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static int checks;
    private static void check(boolean value) {
        if(!value) throw new AssertionError("check "+(checks+1));
        checks++;
    }
    private static String error(String reason,String domain) {
        return """
            {"error":{"code":403,"status":"PERMISSION_DENIED","message":"DO_NOT_LEAK",
            "details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"%s","domain":"%s"}]}}
            """.formatted(reason,domain);
    }
    public static void main(String[] args) {
        var scope=error("ACCESS_TOKEN_SCOPE_INSUFFICIENT","googleapis.com");
        check(GoogleSheetsReadFailure.classify(JSON,scope,403)==GoogleSheetsReadFailure.Reason.SCOPE_INSUFFICIENT);
        check(GoogleSheetsReadFailure.classify(JSON,scope.getBytes(StandardCharsets.UTF_8),403)==GoogleSheetsReadFailure.Reason.SCOPE_INSUFFICIENT);
        check(GoogleSheetsReadFailure.classify(JSON,error("SERVICE_DISABLED","googleapis.com"),403)==GoogleSheetsReadFailure.Reason.API_UNAVAILABLE);
        check(GoogleSheetsReadFailure.classify(JSON,error("ACCESS_TOKEN_SCOPE_INSUFFICIENT","untrusted"),403)==GoogleSheetsReadFailure.Reason.PERMISSION_DENIED);
        check(GoogleSheetsReadFailure.classify(JSON,error("DO_NOT_LEAK","googleapis.com"),403)==GoogleSheetsReadFailure.Reason.PERMISSION_DENIED);
        check(GoogleSheetsReadFailure.classify(JSON,"{\"error\":{\"errors\":[{\"reason\":\"accessNotConfigured\"}]}}",403)==GoogleSheetsReadFailure.Reason.API_UNAVAILABLE);
        check(GoogleSheetsReadFailure.classify(JSON,"bad json",403)==GoogleSheetsReadFailure.Reason.UNCLASSIFIED_403);
        check(GoogleSheetsReadFailure.classify(JSON,null,403)==GoogleSheetsReadFailure.Reason.UNCLASSIFIED_403);
        check(GoogleSheetsReadFailure.classify(JSON," ".repeat(16385)+scope,403)==GoogleSheetsReadFailure.Reason.UNCLASSIFIED_403);
        check(GoogleSheetsReadFailure.classify(JSON,scope,401)==GoogleSheetsReadFailure.Reason.AUTH_REJECTED);
        var failure=GoogleSheetsReadFailure.report(JSON,scope,UUID.randomUUID(),true,"GRID_PAGE",403);
        check(failure.status==HttpStatus.FORBIDDEN);
        check(failure.getMessage().contains("thiếu quyền")&&!failure.getMessage().contains("DO_NOT_LEAK"));
        System.out.println("SHEETS READ FAILURE PASS: "+checks+" checks");
    }
}
