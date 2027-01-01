package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsReadGuard;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import com.socialhub.media.drive.WorkspaceGoogleIdentityService;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Same credential routing as the legacy Google writeback; no publisher dependency. */
@Component
class CompanySheetWritebackGoogle {
    private final WorkspaceGoogleIdentityService identities;
    private final ObjectMapper mapper;
    private final GoogleSheetsReadGuard readGuard;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private GoogleCredentials adc;
    CompanySheetWritebackGoogle(WorkspaceGoogleIdentityService identities,ObjectMapper mapper,GoogleSheetsReadGuard readGuard){
        this.identities=identities;this.mapper=mapper;this.readGuard=readGuard;
    }
    synchronized String token(UUID workspace) throws IOException {
        if(identities.workspaceIdentityEnabled(workspace)) return identities.workspaceSheetToken(workspace,true);
        if(adc==null) adc=GoogleCredentials.getApplicationDefault()
                .createScoped(List.of("https://www.googleapis.com/auth/spreadsheets"));
        adc.refreshIfExpired();
        if(adc.getAccessToken()==null) adc.refresh();
        return adc.getAccessToken().getTokenValue();
    }
    // DataFilter POST endpoints require a broader OAuth scope. Keep the read-only
    // grant and use spreadsheets.get with exact, quoted A1 ranges instead.
    List<String> readHeader(UUID workspace,String spreadsheet,int gid,String tab) throws IOException,InterruptedException {
        return CompanySheetWritebackGrid.parseHeader(readOnlyGrid(workspace,spreadsheet,gid,tab,
                List.of("1:1"),false,"HEADER"),spreadsheet,gid);
    }
    CompanySheetWritebackGrid.Page readPage(UUID workspace,String spreadsheet,int gid,String tab,int start,int end)
            throws IOException,InterruptedException {
        if(start<2||end<start||end-start>=200) throw new IllegalArgumentException("Invalid page");
        return CompanySheetWritebackGrid.parsePage(readOnlyGrid(workspace,spreadsheet,gid,tab,
                List.of("1:1",start+":"+end),false,"PAGE"),spreadsheet,gid,start,end);
    }
    private JsonNode readOnlyGrid(UUID workspace,String spreadsheet,int gid,String tab,List<String> ranges,
                                  boolean sparse,String operation) throws IOException,InterruptedException {
        var uri=readOnlyUri(spreadsheet,tab,ranges,sparse);
        boolean dedicated=identities.workspaceIdentityEnabled(workspace);
        var scope=new GoogleSheetsReadGuard.Scope(workspace,dedicated);
        readGuard.check(scope,GoogleSheetsReadGuard.Operation.VALUES);
        String token;
        if(dedicated) token=identities.workspaceSheetToken(workspace,false);
        else {
            var credentials=GoogleCredentials.getApplicationDefault()
                    .createScoped(List.of("https://www.googleapis.com/auth/spreadsheets.readonly"));
            credentials.refreshIfExpired();
            if(credentials.getAccessToken()==null) credentials.refresh();
            token=credentials.getAccessToken().getTokenValue();
        }
        var req=readOnlyRequest(uri,token);
        var root=send(req,scope,operation);
        // A1 uses a name: reject a rename, name reuse, incorrect tab or spreadsheet
        // before returning any rows to mapping/discovery/receipt callers.
        CompanySheetWritebackGrid.validateReadSheet(root,spreadsheet,gid,tab);
        return root;
    }
    static HttpRequest readOnlyRequest(URI uri,String token) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                .header("Authorization","Bearer "+token).header("Accept","application/json").GET().build();
    }
    static URI readOnlyUri(String spreadsheet,String tab,List<String> ranges,boolean sparse) {
        if(spreadsheet==null||!spreadsheet.matches("[A-Za-z0-9_-]{20,200}")
                ||tab==null||tab.isBlank()||tab.length()>80||tab.contains("'")||tab.contains("\r")||tab.contains("\n")
                ||ranges.isEmpty()||ranges.size()>3) throw new IllegalArgumentException("Invalid read-only grid");
        String fields="spreadsheetId,sheets(properties(sheetId,title,gridProperties(rowCount,columnCount)),data(startRow,startColumn,rowData(values("
                +(sparse?"formattedValue":"formattedValue,userEnteredValue,effectiveValue")+"))))";
        StringBuilder url=new StringBuilder("https://sheets.googleapis.com/v4/spreadsheets/").append(spreadsheet)
                .append("?fields=").append(URLEncoder.encode(fields,StandardCharsets.UTF_8));
        for(String range:ranges) {
            if(!range.matches("[1-9][0-9]*:[1-9][0-9]*|[A-Z]{1,3}1:[A-Z]{1,3}([1-9][0-9]*)?"))
                throw new IllegalArgumentException("Invalid read-only range");
            url.append("&ranges=").append(URLEncoder.encode("'"+tab+"'!"+range,StandardCharsets.UTF_8));
        }
        return URI.create(url.toString());
    }
    /** Read sparse approval/result columns, then recheck the physical header. */
    List<List<String>> readOrderColumns(UUID workspace,String spreadsheet,int gid,String tab,int beforeRow,boolean approvalOnly)
            throws IOException,InterruptedException {
        if(!approvalOnly&&beforeRow<3) throw new IllegalArgumentException("Invalid approval prefix");
        var layout=CompanySheetColumnLayout.resolve(readHeader(workspace,spreadsheet,gid,tab));
        int[] roles=approvalOnly?new int[]{6}:new int[]{6,11,12};
        List<String> ranges=new ArrayList<>();
        for(int role:roles) {
            String col=CompanySheetColumnLayout.letter(layout.physical(role));
            ranges.add(col+"1:"+col+(approvalOnly?"":Integer.toString(beforeRow-1)));
        }
        var root=readOnlyGrid(workspace,spreadsheet,gid,tab,ranges,true,"ORDER");
        var result=CompanySheetWritebackGrid.parseOrderColumns(root,spreadsheet,gid,beforeRow,approvalOnly,layout);
        if(!layout.equals(CompanySheetColumnLayout.resolve(readHeader(workspace,spreadsheet,gid,tab))))
            throw new IllegalArgumentException("Layout changed while reading approval");
        return result;
    }
    private static final String GRID_FIELDS="spreadsheetId,sheets(properties(sheetId,gridProperties(columnCount)),data(startRow,startColumn,rowData(values(formattedValue,userEnteredValue,effectiveValue))))";
    CompanySheetWritebackGrid.Grid read(String spreadsheet,int gid,int row,String token) throws IOException,InterruptedException {
        var result=request(spreadsheet,":getByDataFilter?fields="+URLEncoder.encode(GRID_FIELDS,StandardCharsets.UTF_8),
                CompanySheetWritebackGrid.readRequest(gid,row),token);
        return CompanySheetWritebackGrid.parse(result,spreadsheet,gid,row);
    }
    // Receipt read/verification shares the same budget as company discovery.
    // The legacy read method remains unchanged for other callers.
    CompanySheetWritebackGrid.Grid readReceipt(UUID workspace,String spreadsheet,int gid,int row,String token)
            throws IOException,InterruptedException {
        var scope=new GoogleSheetsReadGuard.Scope(workspace,identities.workspaceIdentityEnabled(workspace));
        var result=request(spreadsheet,":getByDataFilter?fields="+URLEncoder.encode(GRID_FIELDS,StandardCharsets.UTF_8),
                CompanySheetWritebackGrid.readRequest(gid,row),token,scope);
        return CompanySheetWritebackGrid.parse(result,spreadsheet,gid,row);
    }
    void write(UUID workspace,String spreadsheet,int gid,int row,Map<String,String> cells,
               CompanySheetWritebackGrid.Grid expected,String token) throws IOException,InterruptedException {
        var fresh=readReceipt(workspace,spreadsheet,gid,row,token);
        if(!fresh.equals(expected)) throw new IllegalArgumentException("Source grid changed before write");
        request(spreadsheet,":batchUpdate",CompanySheetWritebackGrid.writeRequest(gid,row,cells,
                fresh.formulas(),fresh.layout()),token);
    }
    private JsonNode request(String id,String action,Map<String,Object> body,String token) throws IOException,InterruptedException {
        return request(id,action,body,token,null);
    }
    private JsonNode request(String id,String action,Map<String,Object> body,String token,GoogleSheetsReadGuard.Scope scope)
            throws IOException,InterruptedException {
        if(id==null || !id.matches("[A-Za-z0-9_-]{20,200}")) throw new IllegalArgumentException("Invalid spreadsheet ID");
        var req=HttpRequest.newBuilder(URI.create("https://sheets.googleapis.com/v4/spreadsheets/"+id+action))
                .timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+token)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        return send(req,scope,null);
    }
    private JsonNode send(HttpRequest req,GoogleSheetsReadGuard.Scope scope,String operation)
            throws IOException,InterruptedException {
        if(scope!=null) readGuard.admit(scope,GoogleSheetsReadGuard.Operation.VALUES);
        var res=http.send(req,info->GoogleSheetsPreviewService.boundedCompanyBody(8*1024*1024));
        if(scope!=null) {
            var quota=res.statusCode()==429?GoogleSheetsPreviewService.quotaKind(mapper,res.body()):GoogleSheetsReadGuard.Quota.UNKNOWN;
            long retry=res.statusCode()==429||res.statusCode()==503?GoogleSheetsReadGuard.retryAfterMillis(
                    res.headers().firstValue("Retry-After").orElse(null),Instant.now()):0;
            readGuard.observe(scope,GoogleSheetsReadGuard.Operation.VALUES,res.statusCode(),quota,retry);
            readGuard.deferUpstream(scope,GoogleSheetsReadGuard.Operation.VALUES,res.statusCode());
        }
        if(res.statusCode()==401||res.statusCode()==403) {
            if(operation!=null) throw com.socialhub.googlesheets.service.GoogleSheetsReadFailure.report(
                    mapper,res.body(),scope.workspace(),scope.dedicated(),"GRID_"+operation,res.statusCode());
            throw new ApiException(HttpStatus.FORBIDDEN,"Google Sheet permission unavailable");
        }
        if(res.statusCode()==400||res.statusCode()==404) throw new IllegalArgumentException("Google Sheet grid or request rejected");
        if(res.statusCode()!=200) throw new IOException("Google Sheets HTTP "+res.statusCode());
        return mapper.readTree(res.body());
    }
}
