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
    // A read-only credential for the Audit fallback, not write authorization.
    List<String> readHeader(UUID workspace,String spreadsheet,int gid) throws IOException,InterruptedException {
        return CompanySheetWritebackGrid.parseHeader(readOnlyGrid(workspace,spreadsheet,
                CompanySheetWritebackGrid.headerRequest(gid)),spreadsheet,gid);
    }
    CompanySheetWritebackGrid.Page readPage(UUID workspace,String spreadsheet,int gid,int start,int end)
            throws IOException,InterruptedException {
        return CompanySheetWritebackGrid.parsePage(readOnlyGrid(workspace,spreadsheet,
                CompanySheetWritebackGrid.pageRequest(gid,start,end)),spreadsheet,gid,start,end);
    }
    private JsonNode readOnlyGrid(UUID workspace,String spreadsheet,Map<String,Object> body)
            throws IOException,InterruptedException {
        String token;
        boolean dedicated=identities.workspaceIdentityEnabled(workspace);
        if(dedicated) token=identities.workspaceSheetToken(workspace,false);
        else {
            var credentials=GoogleCredentials.getApplicationDefault()
                    .createScoped(List.of("https://www.googleapis.com/auth/spreadsheets.readonly"));
            credentials.refreshIfExpired();
            if(credentials.getAccessToken()==null) credentials.refresh();
            token=credentials.getAccessToken().getTokenValue();
        }
        return request(spreadsheet,":getByDataFilter?fields="+URLEncoder.encode(GRID_FIELDS,StandardCharsets.UTF_8),
                body,token,new GoogleSheetsReadGuard.Scope(workspace,dedicated));
    }
    /** Read sparse columns at the exact numeric gid, never by a mutable tab name. */
    List<List<String>> readOrderColumns(UUID workspace,String spreadsheet,int gid,int beforeRow,boolean approvalOnly)
            throws IOException,InterruptedException {
        var layout=CompanySheetColumnLayout.resolve(readHeader(workspace,spreadsheet,gid));
        int[] roles=approvalOnly?new int[]{6}:new int[]{6,11,12};
        List<Map<String,Object>> filters=new ArrayList<>();
        for(int role:roles){
            Map<String,Integer> range=new LinkedHashMap<>();
            range.put("sheetId",gid); range.put("startRowIndex",0);
            if(!approvalOnly) range.put("endRowIndex",beforeRow-1);
            range.put("startColumnIndex",layout.physical(role)); range.put("endColumnIndex",layout.physical(role)+1);
            filters.add(Map.of("gridRange",range));
        }
        boolean dedicated=identities.workspaceIdentityEnabled(workspace);
        String token;
        if(dedicated) token=identities.workspaceSheetToken(workspace,false);
        else {
            var credentials=GoogleCredentials.getApplicationDefault().createScoped(List.of("https://www.googleapis.com/auth/spreadsheets.readonly"));
            credentials.refreshIfExpired(); if(credentials.getAccessToken()==null) credentials.refresh();
            token=credentials.getAccessToken().getTokenValue();
        }
        var root=request(spreadsheet,"/values:batchGetByDataFilter",
                Map.of("dataFilters",filters,"valueRenderOption","FORMATTED_VALUE","majorDimension","ROWS"),token,
                new GoogleSheetsReadGuard.Scope(workspace,dedicated));
        var result=parseOrderColumns(root,spreadsheet,gid,beforeRow,approvalOnly,layout);
        if(!layout.equals(CompanySheetColumnLayout.resolve(readHeader(workspace,spreadsheet,gid))))
            throw new IllegalArgumentException("Layout changed while reading approval");
        return result;
    }
    static List<List<String>> parseOrderColumns(JsonNode root,String spreadsheet,int gid,int beforeRow,
            boolean approvalOnly,CompanySheetColumnLayout layout){
        int[] roles=approvalOnly?new int[]{6}:new int[]{6,11,12};
        if(!spreadsheet.equals(root.path("spreadsheetId").asText())) throw new IllegalArgumentException("Unexpected spreadsheet");
        var responses=root.path("valueRanges");
        if(!responses.isArray()||responses.size()!=roles.length) throw new IllegalArgumentException("Unexpected approval ranges");
        List<List<String>> columns=new ArrayList<>(Collections.nCopies(roles.length,null));
        int size=0;
        for(var response:responses){
            var matched=response.path("dataFilters");
            if(!matched.isArray()||matched.size()!=1) throw new IllegalArgumentException("Unexpected approval filter");
            int index=-1;
            for(int j=0;j<roles.length;j++){
                JsonNode range=matched.get(0).path("gridRange");
                int physical=layout.physical(roles[j]);
                if(range.isObject() && range.path("sheetId").asInt(0)==gid
                        && range.path("startRowIndex").asInt(0)==0
                        && range.path("startColumnIndex").asInt(0)==physical
                        && range.path("endColumnIndex").asInt(-1)==physical+1
                        && (approvalOnly?!range.has("endRowIndex"):range.path("endRowIndex").asInt(-1)==beforeRow-1))
                    index=j;
            }
            if(index<0||columns.get(index)!=null) throw new IllegalArgumentException("Unexpected approval filter");
            var values=response.path("valueRange").path("values");
            if(!values.isArray()||values.isEmpty()||(!approvalOnly&&values.size()>=beforeRow))
                throw new IllegalArgumentException("Unexpected approval values");
            List<String> column=new ArrayList<>();
            for(var row:values){
                if(!row.isArray()||row.size()>1) throw new IllegalArgumentException("Unexpected approval cells");
                column.add(row.path(0).asText(""));
            }
            // Formula-owned time header is validated from the full grid. Recheck the
            // physical header after the values request before returning the snapshot.
            if(roles[index]!=12&&!Objects.equals(CompanySheetColumnLayout.role(column.getFirst()),roles[index]))
                throw new IllegalArgumentException("Approval header changed");
            columns.set(index,column); size=Math.max(size,column.size());
        }
        List<List<String>> result=new ArrayList<>();
        for(int i=0;i<size;i++){
            List<String> row=new ArrayList<>(Collections.nCopies(approvalOnly?1:7,""));
            for(int j=0;j<roles.length;j++){
                var column=columns.get(j);
                row.set(roles[j]-6,i==0?CompanySheetRows.HEADER.get(roles[j]):i<column.size()?column.get(i):"");
            }
            result.add(List.copyOf(row));
        }
        return List.copyOf(result);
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
        if(scope!=null) readGuard.admit(scope,GoogleSheetsReadGuard.Operation.VALUES);
        var res=http.send(req,info->GoogleSheetsPreviewService.boundedCompanyBody(8*1024*1024));
        if(scope!=null) {
            var quota=res.statusCode()==429?GoogleSheetsPreviewService.quotaKind(mapper,res.body()):GoogleSheetsReadGuard.Quota.UNKNOWN;
            long retry=res.statusCode()==429?GoogleSheetsReadGuard.retryAfterMillis(
                    res.headers().firstValue("Retry-After").orElse(null),Instant.now()):0;
            readGuard.observe(scope,GoogleSheetsReadGuard.Operation.VALUES,res.statusCode(),quota,retry);
        }
        if(res.statusCode()==401||res.statusCode()==403) throw new ApiException(HttpStatus.FORBIDDEN,"Google Sheet permission unavailable");
        if(res.statusCode()==400||res.statusCode()==404) throw new IllegalArgumentException("Google Sheet grid or request rejected");
        if(res.statusCode()!=200) throw new IOException("Google Sheets HTTP "+res.statusCode());
        return mapper.readTree(res.body());
    }
}
