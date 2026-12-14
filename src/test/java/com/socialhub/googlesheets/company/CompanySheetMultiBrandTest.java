package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CompanySheetMultiBrandTest {
    @Test void workspaceOptInDoesNotAffectOtherWorkspaces() {
        UUID mapped=UUID.randomUUID(), standard=UUID.randomUUID();
        JdbcTemplate db=mock(JdbcTemplate.class);
        when(db.queryForObject(anyString(),eq(Boolean.class),eq(mapped))).thenReturn(true);
        when(db.queryForObject(anyString(),eq(Boolean.class),eq(standard))).thenReturn(false);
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
