package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
public class CompanySheetAccountMapping {
    private final GoogleSheetsPreviewService sheets;
    private final CompanySheetSourceService sources;
    private final JdbcTemplate db;
    private final AccessService access;
    private final boolean strict;
    public CompanySheetAccountMapping(GoogleSheetsPreviewService sheets,CompanySheetSourceService sources,
            JdbcTemplate db,AccessService access,
            @Value("${app.company-sheet.threads-account-mapping.enabled:false}") boolean strict) {
        this.sheets=sheets;this.sources=sources;this.db=db;this.access=access;this.strict=strict;
    }
    boolean strict(){return strict;} // Legacy deployment-wide flag, retained for compatibility.
    boolean strict(UUID workspace){
        return strict || Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM company_sheet_multibrand_modes WHERE workspace_id=?)
            """,Boolean.class,workspace));
    }
    private CompanySheetAccountMappingRules.Lookup lookup(UUID w,String url) {
        try{return CompanySheetAccountMappingRules.parse(sheets.companyAccountSettings(w,url));}
        catch(IllegalArgumentException e){throw CompanySheetDispatchGuard.conflict("ACCOUNT_SETTINGS_HEADER");}
    }
    String requireTarget(UUID w,String spreadsheet,int gid,List<String> row) {
        var lookup=lookup(w,new CompanySheetSourceRules.Identity(spreadsheet,gid).url());
        var result=CompanySheetAccountMappingRules.resolve(lookup,CompanySheetAccountMappingRules.cell(row,8),CompanySheetAccountMappingRules.cell(row,9));
        if(result.target()==null) throw CompanySheetDispatchGuard.conflict(result.state());
        return result.target().externalId();
    }
    public record Finding(int rowNumber,String state,String username) {}
    public record Report(UUID sourceId,boolean strictEnabled,int startRow,int endRow,Integer nextRow,List<Finding> findings) {}
    /** Read-only preflight of the selected page, including unapproved rows. */
    public Report preview(UUID w,UUID source,Integer requested) {
        access.admin(w);
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw CompanySheetDispatchGuard.conflict("MAINTENANCE_ACTIVE");
            var s=sources.get(w,source);
            if(!"THREADS".equals(s.targetPlatform())) throw CompanySheetDispatchGuard.conflict("THREADS_ONLY");
            var page=sources.auditSource(w,source,requested);
            if(page.endRow()<page.startRow()) return new Report(source,strict(w),page.startRow(),page.endRow(),page.nextRow(),List.of());
            var lookup=lookup(w,s.spreadsheetUrl());
            String range="'"+page.tabName()+"'!I"+page.startRow()+":J"+page.endRow();
            var values=sheets.preview(w,new GoogleSheetsDto.PreviewRequest(s.spreadsheetUrl(),range));
            if(!s.spreadsheetId().equals(values.spreadsheetId()) || values.rows().size()>page.endRow()-page.startRow()+1)
                throw CompanySheetDispatchGuard.conflict("ACCOUNT_SETTINGS_INVALID");
            Map<Integer,List<String>> keys=new HashMap<>();
            int expected=page.startRow();
            for(var row:values.rows()) {
                if(row.rowNumber()!=expected++) throw CompanySheetDispatchGuard.conflict("ACCOUNT_SETTINGS_INVALID");
                keys.put(row.rowNumber(),row.cells());
            }
            var accounts=new HashMap<String,Boolean>();
            db.query("""
                SELECT external_account_id, bool_or(status='CONNECTED' AND token_expires_at>now()
                       AND nullif(btrim(access_token_encrypted),'') IS NOT NULL)
                FROM social_accounts WHERE workspace_id=? AND platform='THREADS'
                GROUP BY external_account_id
                """,rs->{accounts.put(rs.getString(1),rs.getBoolean(2));},w);
            List<Finding> findings=new ArrayList<>();
            for(var row:page.rows()) {
                var cells=keys.getOrDefault(row.rowNumber(),List.of());
                var result=CompanySheetAccountMappingRules.resolve(lookup,CompanySheetAccountMappingRules.cell(cells,0),CompanySheetAccountMappingRules.cell(cells,1));
                if(result.target()==null) findings.add(new Finding(row.rowNumber(),result.state(),null));
                else findings.add(new Finding(row.rowNumber(),Boolean.TRUE.equals(accounts.get(result.target().externalId()))?"MAPPED_CONNECTED":"MAPPED_NOT_CONNECTED",result.target().username()));
            }
            return new Report(source,strict(w),page.startRow(),page.endRow(),page.nextRow(),List.copyOf(findings));
        }
    }
}
