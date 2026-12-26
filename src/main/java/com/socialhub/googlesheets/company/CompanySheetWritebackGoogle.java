package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsReadGuard;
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
        String token;
        if(identities.workspaceIdentityEnabled(workspace)) token=identities.workspaceSheetToken(workspace,false);
        else {
            var credentials=GoogleCredentials.getApplicationDefault()
                    .createScoped(List.of("https://www.googleapis.com/auth/spreadsheets.readonly"));
            credentials.refreshIfExpired();
            if(credentials.getAccessToken()==null) credentials.refresh();
            token=credentials.getAccessToken().getTokenValue();
        }
        return CompanySheetWritebackGrid.parseHeader(request(spreadsheet,":getByDataFilter?fields="+
                URLEncoder.encode(GRID_FIELDS,StandardCharsets.UTF_8),CompanySheetWritebackGrid.headerRequest(gid),token),spreadsheet,gid);
    }
    private static final String GRID_FIELDS="spreadsheetId,sheets(properties(sheetId),data(startRow,startColumn,rowData(values(formattedValue,userEnteredValue,effectiveValue))))";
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
    void write(String spreadsheet,int gid,int row,Map<String,String> cells,Set<Integer> formulas,String token)
            throws IOException,InterruptedException {
        request(spreadsheet,":batchUpdate",CompanySheetWritebackGrid.writeRequest(gid,row,cells,formulas),token);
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
        var res=http.send(req,HttpResponse.BodyHandlers.ofString());
        if(scope!=null) readGuard.observe(scope,GoogleSheetsReadGuard.Operation.VALUES,res.statusCode(),
                GoogleSheetsReadGuard.Quota.UNKNOWN,0);
        if(res.statusCode()==401||res.statusCode()==403) throw new ApiException(HttpStatus.FORBIDDEN,"Google Sheet write permission unavailable");
        if(res.statusCode()==400||res.statusCode()==404) throw new IllegalArgumentException("Google Sheet grid or request rejected");
        if(res.statusCode()!=200) throw new IOException("Google Sheets HTTP "+res.statusCode());
        return mapper.readTree(res.body());
    }
}
