package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.mockito.ArgumentMatchers;
import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.security.AccessService;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CompanySheetMultiBrandTest {
    @Test void workspaceOptInDoesNotAffectOtherWorkspaces() {
        UUID mapped=UUID.randomUUID(), standard=UUID.randomUUID();
        JdbcTemplate db=mock(JdbcTemplate.class);
        stubMode(db,mapped,CompanySheetAccountMapping.AccountSource.SHEET_MAPPING);
        stubMode(db,standard,CompanySheetAccountMapping.AccountSource.STANDARD);
        var mapping=new CompanySheetAccountMapping(null,null,db,null,false);
        assertTrue(mapping.strict(mapped));
        assertFalse(mapping.strict(standard));
        assertFalse(mapping.strict());
    }

    @Test void globalLegacyMappingRemainsCompatible() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        var mapping=new CompanySheetAccountMapping(null,null,db,null,true);
        assertTrue(mapping.strict(UUID.randomUUID()));
        verifyNoInteractions(db);
    }

    private static void stubMode(JdbcTemplate db,UUID workspace,CompanySheetAccountMapping.AccountSource mode){
        when(db.query(contains("SELECT account_source"),
            ArgumentMatchers.<RowMapper<CompanySheetAccountMapping.AccountSource>>any(),eq(workspace)))
            .thenReturn(mode==CompanySheetAccountMapping.AccountSource.STANDARD?List.of():List.of(mode));
    }

    @Test void poolEnablesMultipleBrandsWithoutSheetMappingAndDoesNotLeakAcrossWorkspaces(){
        UUID pool=UUID.randomUUID(),standard=UUID.randomUUID(),legacy=UUID.randomUUID();
        JdbcTemplate db=mock(JdbcTemplate.class);
        stubMode(db,pool,CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL);
        stubMode(db,standard,CompanySheetAccountMapping.AccountSource.STANDARD);
        stubMode(db,legacy,CompanySheetAccountMapping.AccountSource.SHEET_MAPPING);
        var mapping=new CompanySheetAccountMapping(null,null,db,null,false);
        assertTrue(mapping.strict(pool));
        assertFalse(mapping.sheetMappingRequired(pool));
        assertFalse(mapping.strict(standard));
        assertTrue(mapping.sheetMappingRequired(legacy));
    }

    @Test void poolAuditNeverReadsSettingsOrPretendsToSelectAnAccount(){
        assertPoolAudit(true);
    }
    @Test void disconnectedPoolDoesNotReportReady(){
        assertPoolAudit(false);
    }
    private static void assertPoolAudit(boolean ready){
        UUID w=UUID.randomUUID(),source=UUID.randomUUID();
        JdbcTemplate db=mock(JdbcTemplate.class);
        var sheets=mock(GoogleSheetsPreviewService.class);
        var sources=mock(CompanySheetSourceService.class);
        var access=mock(AccessService.class);
        stubMode(db,w,CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL);
        var account=new CompanySheetAccountMapping.PoolAccount(UUID.randomUUID(),"Test account",ready);
        when(db.query(contains("FROM social_accounts WHERE workspace_id=? AND platform='THREADS'"),
            ArgumentMatchers.<RowMapper<CompanySheetAccountMapping.PoolAccount>>any(),eq(w))).thenReturn(List.of(account));
        when(sources.get(w,source)).thenReturn(new CompanySheetSourceService.Source(source,"Test brand","test","1","Lập lịch post","test",1,false,false,null,null,"THREADS",null));
        var eligible=new CompanySheetRows.Row(2,CompanySheetRows.Reason.ELIGIBLE,"test","","TEXT",List.of(),"Đăng",false,false,"fingerprint","");
        var completed=new CompanySheetRows.Row(3,CompanySheetRows.Reason.COMPLETED,"old","",null,List.of(),"Hoàn thành",false,false,null,"");
        when(sources.auditSource(w,source,2)).thenReturn(new CompanySheetAuditService.Page("test","1","Lập lịch post",3,2,3,null,false,Map.of(),List.of(eligible,completed)));
        var report=new CompanySheetAccountMapping(sheets,sources,db,access,false).preview(w,source,2);
        assertFalse(report.strictEnabled());
        assertEquals(CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL,report.accountSource());
        assertEquals(List.of(account),report.accounts());
        assertEquals(ready?"POOL_READY":"POOL_NO_ACCOUNT",report.findings().getFirst().state());
        assertNull(report.findings().getFirst().username());
        assertEquals("POOL_NOT_ELIGIBLE",report.findings().getLast().state());
        verify(access).admin(w);
        verifyNoInteractions(sheets);
    }

    @Test void oldClientCannotAuthorizeSharedPool(){
        var access=mock(AccessService.class);
        var db=mock(JdbcTemplate.class);
        var guard=mock(CompanySheetDispatchGuard.class);
        var service=new CompanySheetDispatchService(db,access,guard,null,null,null,null,null,null,null,null,100,10,false,2);
        try {
            UUID w=UUID.randomUUID();
            var error=assertThrows(ApiException.class,()->service.enableMultiBrand(w,true,null));
            assertEquals("WORKSPACE_POOL_CONFIRM_REQUIRED",error.getMessage());
            verify(access).admin(w);
            verifyNoInteractions(db);
        } finally {service.destroy();}
    }

    private record Source(UUID workspace,String platform,int id){}
    @Test void pilotDoesNotParallelizeUnmappedWorkspace() {
        UUID mapped=UUID.randomUUID(), standard=UUID.randomUUID();
        var a=new Source(mapped,"THREADS",1);
        var b=new Source(mapped,"THREADS",2);
        var c=new Source(standard,"THREADS",3);
        var d=new Source(standard,"THREADS",4);
        var pilot=new CompanySheetScalePilot(true,4,true,true);
        assertEquals(List.of(a,b),pilot.batch(List.of(a,b,c),Source::workspace,Source::platform,mapped::equals));
        assertEquals(List.of(c),pilot.batch(List.of(c,d,a),Source::workspace,Source::platform,mapped::equals));
        var off=new CompanySheetScalePilot(false,4,true,true);
        assertEquals(List.of(a),off.batch(List.of(a,b),Source::workspace,Source::platform,mapped::equals));
    }

    @Test void accountKeysAreLocalToEachSpreadsheet() {
        var header=List.of("Account_key","Threads_username","Threads_User_Id");
        var left=CompanySheetAccountMappingRules.parse(List.of(header,List.of("1","brand_a","111")));
        var right=CompanySheetAccountMappingRules.parse(List.of(header,List.of("1","brand_b","222")));
        assertEquals("111",CompanySheetAccountMappingRules.resolve(left,"","1").target().externalId());
        assertEquals("222",CompanySheetAccountMappingRules.resolve(right,"","1").target().externalId());
        assertNull(CompanySheetAccountMappingRules.resolve(left,"222","1").target());
        assertNull(CompanySheetAccountMappingRules.resolve(right,"","missing").target());
    }
}
