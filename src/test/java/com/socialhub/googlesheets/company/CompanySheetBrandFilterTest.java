package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CompanySheetBrandFilterTest {
    private static final String BRAND = "FS x A%_B";
    private final UUID workspace = UUID.randomUUID();

    @Test void normalizeAndValidate() {
        CompanySheetBrandFilterSmoke.main(new String[0]);
    }

    @Test void registryFilterIsBoundAndWorkspaceScoped() {
        var db=mock(JdbcTemplate.class);
        var access=mock(AccessService.class);
        var service=new CompanySheetSourceService(db,null);
        var controller=new CompanySheetSourceController(access,service);
        controller.list(workspace,BRAND);
        verify(access).admin(workspace);
        verify(db).query(contains("WHERE workspace_id=? AND brand_name=?"),
                ArgumentMatchers.<RowMapper<CompanySheetSourceService.Source>>any(),eq(workspace),eq(BRAND));
    }

    @Test void unfilteredRegistryKeepsOriginalQuery() {
        var db=mock(JdbcTemplate.class);
        new CompanySheetSourceService(db,null).list(workspace);
        verify(db).query(contains("WHERE workspace_id=? ORDER BY"),
                ArgumentMatchers.<RowMapper<CompanySheetSourceService.Source>>any(),eq(workspace));
    }

    @Test void progressScopesBothSourceQueriesAndAccountAggregates() {
        var db=mock(JdbcTemplate.class);
        var access=mock(AccessService.class);
        new CompanySheetProgressService(db,access).report(workspace,BRAND);
        verify(access).admin(workspace);
        verify(db).query(contains("WITH row_state AS"),
                ArgumentMatchers.<RowMapper<CompanySheetProgressService.Source>>any(),
                eq(workspace),eq(BRAND),eq(BRAND),eq(workspace),eq(BRAND),eq(BRAND));
        verify(db).query(contains("HAVING CAST(? AS text) IS NULL OR count(j.social_account_id)>0"),
                ArgumentMatchers.<RowMapper<CompanySheetProgressService.Account>>any(),
                eq(workspace),eq(BRAND),eq(BRAND),eq(workspace),eq(BRAND));
        verify(db).query(contains("HAVING CAST(? AS text) IS NULL OR count(j.account_id)>0"),
                ArgumentMatchers.<RowMapper<CompanySheetProgressService.GroupAccount>>any(),
                eq(workspace),eq(BRAND),eq(BRAND),eq(workspace),eq(BRAND));
    }

    @Test void dispatchScopesReadButKeepsWorkspaceMode() {
        var db=mock(JdbcTemplate.class);
        var access=mock(AccessService.class);
        var guard=mock(CompanySheetDispatchGuard.class);
        var group=mock(CompanySheetGroupDispatch.class);
        when(guard.accountSource(workspace)).thenReturn(CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL);
        when(guard.poolAccounts(workspace)).thenReturn(List.of());
        var service=new CompanySheetDispatchService(db,access,guard,null,null,null,null,null,group,null,null,100,10,false,2);
        try {
            var result=service.report(workspace,BRAND);
            assertEquals(CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL,result.multiBrand().accountSource());
            verify(access).admin(workspace);
            verify(db).query(contains("WHERE s.workspace_id=? AND (CAST(? AS text) IS NULL OR s.brand_name=?)"),
                    ArgumentMatchers.<RowMapper<CompanySheetDispatchService.SourceStatus>>any(),
                    eq(false),eq(false),eq(false),eq(workspace),eq(BRAND),eq(BRAND));
        } finally { service.destroy(); }
    }

    @Test void invalidBrandNeverRunsProgressQuery() {
        var db=mock(JdbcTemplate.class);
        var access=mock(AccessService.class);
        assertThrows(ApiException.class,()->new CompanySheetProgressService(db,access).report(workspace," "));
        verify(access).admin(workspace);
        verifyNoInteractions(db);
    }
}
