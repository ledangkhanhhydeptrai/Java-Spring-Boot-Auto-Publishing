package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class CompanySheetScalePilotTest {
    private static final UUID W=UUID.randomUUID(), OTHER=UUID.randomUUID();
    private record Source(UUID workspace,String platform,int id){}
    private static final Source A=new Source(W,"THREADS",1), B=new Source(W,"THREADS",2), C=new Source(W,"THREADS",3),
            OTHER_A=new Source(OTHER,"THREADS",4), OTHER_B=new Source(OTHER,"THREADS",5), PAGE=new Source(W,"FACEBOOK_PAGE",6),
            GROUP=new Source(W,"FACEBOOK_GROUP",7), MISSING=new Source(null,"THREADS",8);
    private static List<Source> batch(CompanySheetScalePilot p,Source... due) {
        return p.batch(List.of(due),Source::workspace,Source::platform);
    }
    @Test void defaultIsSerial(){
        var p=new CompanySheetScalePilot(false,2,true,true);
        assertFalse(p.active()); assertEquals(1,p.selectionLimit()); assertEquals(List.of(A),batch(p,A,B));
        assertEquals(List.of(OTHER_A),batch(p,OTHER_A,OTHER_B));
    }
    @Test void missingPrerequisitesFailClosed(){
        for(var p:List.of(new CompanySheetScalePilot(true,2,false,true),new CompanySheetScalePilot(true,2,true,false),
                new CompanySheetScalePilot(true,5,true,true),new CompanySheetScalePilot(true,1,true,true))) {
            assertFalse(p.active());assertEquals(1,p.selectionLimit());assertEquals(List.of(A),batch(p,A,B));
        }
    }
    @Test void allWorkspacesEligibleWithoutConfiguredId(){
        var p=new CompanySheetScalePilot(true,2,true,true);
        assertTrue(p.active());assertEquals(2,p.selectionLimit());
        assertEquals(List.of(A,B),batch(p,A,B,C));assertEquals(List.of(OTHER_A,OTHER_B),batch(p,OTHER_A,OTHER_B));
        assertEquals(List.of(),batch(p));
    }
    @Test void batchesPreserveTenantAndPlatformIsolation(){
        var p=new CompanySheetScalePilot(true,4,true,true);
        assertEquals(List.of(A,B,C),batch(p,A,B,C));
        assertEquals(List.of(OTHER_A),batch(p,OTHER_A,A,B));
        assertEquals(List.of(PAGE),batch(p,PAGE,A,B));assertEquals(List.of(GROUP),batch(p,GROUP,A,B));
        assertEquals(List.of(A),batch(p,A,PAGE,B));assertEquals(List.of(A),batch(p,A,OTHER_A,B));
        assertEquals(List.of(MISSING),batch(p,MISSING,A));
    }
}
