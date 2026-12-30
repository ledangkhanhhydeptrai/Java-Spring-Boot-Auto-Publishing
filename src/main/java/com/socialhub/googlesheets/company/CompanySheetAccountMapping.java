package com.socialhub.googlesheets.company;

import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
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
    private final CompanySheetWritebackGoogle google;
    CompanySheetAccountMapping(GoogleSheetsPreviewService sheets,CompanySheetSourceService sources,
            JdbcTemplate db,AccessService access,boolean strict) {
        this(sheets,sources,db,access,strict,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public CompanySheetAccountMapping(GoogleSheetsPreviewService sheets,CompanySheetSourceService sources,
            JdbcTemplate db,AccessService access,
            @Value("${app.company-sheet.threads-account-mapping.enabled:false}") boolean strict,CompanySheetWritebackGoogle google) {
        this.sheets=sheets;this.sources=sources;this.db=db;this.access=access;this.strict=strict;this.google=google;
    }
    public enum AccountSource { STANDARD, SHEET_MAPPING, WORKSPACE_POOL }
    boolean strict(){return strict;} // Legacy deployment-wide flag, retained for compatibility.
    AccountSource accountSource(UUID workspace){
        if(strict) return AccountSource.SHEET_MAPPING;
        var modes=db.query("SELECT account_source FROM company_sheet_multibrand_modes WHERE workspace_id=?",
                (rs,n)->AccountSource.valueOf(rs.getString(1)),workspace);
        return modes.isEmpty()?AccountSource.STANDARD:modes.getFirst();
    }
    boolean strict(UUID workspace){return accountSource(workspace)!=AccountSource.STANDARD;}
    boolean sheetMappingRequired(UUID workspace){return accountSource(workspace)==AccountSource.SHEET_MAPPING;}
    public record PoolAccount(UUID id,String name,boolean connectionReady) {}
    List<PoolAccount> poolAccounts(UUID workspace){
        return List.copyOf(db.query("""
            SELECT id,coalesce(nullif(btrim(display_name),''),external_account_id),
                   coalesce(status='CONNECTED' AND token_expires_at>now()
                     AND nullif(btrim(access_token_encrypted),'') IS NOT NULL
                     AND external_account_id ~ '^[0-9]+$',false)
            FROM social_accounts WHERE workspace_id=? AND platform='THREADS'
            ORDER BY display_name,id
            """,(rs,n)->new PoolAccount(rs.getObject(1,UUID.class),rs.getString(2),rs.getBoolean(3)),workspace));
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
    public record Report(UUID sourceId,boolean strictEnabled,int startRow,int endRow,Integer nextRow,List<Finding> findings,AccountSource accountSource,List<PoolAccount> accounts) {}
    /** Read-only preflight of the selected page, including unapproved rows. */
    public Report preview(UUID w,UUID source,Integer requested) {
        access.admin(w);
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw CompanySheetDispatchGuard.conflict("MAINTENANCE_ACTIVE");
            var s=sources.get(w,source);
            if(!"THREADS".equals(s.targetPlatform())) throw CompanySheetDispatchGuard.conflict("THREADS_ONLY");
            var page=sources.auditSource(w,source,requested);
            var mode=accountSource(w);
            var pool=poolAccounts(w);
            if(mode==AccountSource.WORKSPACE_POOL && CompanySheetBrandAccounts.configured(db,source)){
                var assigned=new HashSet<>(db.query("""
                    SELECT a.id FROM social_accounts a WHERE a.workspace_id=? AND a.platform='THREADS' AND
                    """ + CompanySheetBrandAccounts.ALLOWED,(rs,n)->rs.getObject(1,UUID.class),w,source));
                pool=pool.stream().filter(a->assigned.contains(a.id())).toList();
            }
            if(page.endRow()<page.startRow()) return new Report(source,mode==AccountSource.SHEET_MAPPING,page.startRow(),page.endRow(),page.nextRow(),List.of(),mode,pool);
            if(mode!=AccountSource.SHEET_MAPPING){
                boolean ready=pool.stream().anyMatch(PoolAccount::connectionReady);
                var findings=page.rows().stream().map(row->new Finding(row.rowNumber(),
                    row.reason()==CompanySheetRows.Reason.ELIGIBLE?(ready?"POOL_READY":"POOL_NO_ACCOUNT"):"POOL_NOT_ELIGIBLE",null)).toList();
                return new Report(source,false,page.startRow(),page.endRow(),page.nextRow(),findings,mode,pool);
            }
            var lookup=lookup(w,s.spreadsheetUrl());
            CompanySheetWritebackGrid.Page values;
            try {values=google.readPage(w,s.spreadsheetId(),Integer.parseInt(s.gid()),page.tabName(),page.startRow(),page.endRow());}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw CompanySheetDispatchGuard.conflict("ACCOUNT_SETTINGS_INVALID");}
            catch(java.io.IOException|IllegalArgumentException e){throw CompanySheetDispatchGuard.conflict("ACCOUNT_SETTINGS_INVALID");}
            Map<Integer,List<String>> keys=new HashMap<>();
            int number=page.startRow();
            for(var row:values.rows()) keys.put(number++,List.of(row.get(8),row.get(9)));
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
            return new Report(source,true,page.startRow(),page.endRow(),page.nextRow(),List.copyOf(findings),mode,pool);
        }
    }
}
