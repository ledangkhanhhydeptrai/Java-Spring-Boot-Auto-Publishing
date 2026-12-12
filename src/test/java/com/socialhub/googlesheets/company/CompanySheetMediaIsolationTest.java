package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.interfaces.ExcelImportService;
import com.socialhub.media.drive.DriveMediaCenterService;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CompanySheetMediaIsolationTest {
    private static final String GOOD="https://drive.google.com/file/d/goodFile0001/view";
    private static final String BAD="https://drive.google.com/file/d/badFile00001/view";
    private static final String LATER="https://drive.google.com/file/d/laterFile001/view";
    private final UUID w=UUID.randomUUID(), source=UUID.randomUUID(), claim=UUID.randomUUID(), actor=UUID.randomUUID();
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final AccessService access=mock(AccessService.class);
    private final DriveMediaCenterService drive=mock(DriveMediaCenterService.class);
    private final ExcelImportService importer=mock(ExcelImportService.class);
    private final CompanySheetDraftService service=new CompanySheetDraftService(db,access,null,importer,drive,
            mock(PlatformTransactionManager.class),null,true,true,true);

    @BeforeEach void authorize() {
        when(access.userId()).thenReturn(actor);
        when(db.queryForObject(anyString(),eq(Boolean.class),eq(w),eq(source),eq(actor),eq(claim))).thenReturn(true);
        when(drive.beginThreadsImport(w)).thenReturn(mock(DriveMediaCenterService.ThreadsImportSession.class));
    }
    private static CompanySheetRows.Media media(String col,String url) {
        return new CompanySheetRows.Media(col,url,"IMAGE");
    }
    private static CompanySheetRows.Row row(int n,CompanySheetRows.Media... media) {
        return new CompanySheetRows.Row(n,CompanySheetRows.Reason.ELIGIBLE,"content "+n,"topic","IMAGE",
                List.of(media),"Đăng",true,false,"fingerprint-"+n,"");
    }
    private static DriveMediaCenterService.Request request(String url) {
        return new DriveMediaCenterService.Request(url,"",null,false);
    }
    private static DriveMediaCenterService.Result result(String type,String publicUrl) {
        return new DriveMediaCenterService.Result(true,"a".repeat(64),100,
                List.of(new DriveMediaCenterService.Item("testFileId00","test",type,100,"1",publicUrl,"PLANNED")),List.of());
    }
    private static DriveMediaCenterService.Result mapped(String type) {
        return result(type,"https://res.cloudinary.com/test/image/upload/test.png");
    }
    @Test void wrongTypeDefersWholeRowAndSharedBadUrlDoesNotPass() {
        when(drive.restore(w,request(GOOD))).thenReturn(mapped("IMAGE"));
        when(drive.restore(w,request(BAD))).thenReturn(mapped("VIDEO"));
        when(drive.restore(w,request(LATER))).thenReturn(mapped("IMAGE"));
        var rows=List.of(row(126,media("P",GOOD)),row(127,media("P",BAD),media("Q",GOOD)),
                row(128,media("P",BAD)),row(129,media("P",LATER)),row(130,media("P",GOOD)));
        var blocked=service.prepareAutomaticMedia(w,source,claim,rows);
        assertEquals(Set.of(127,128),blocked);
        assertEquals(List.of(126,129,130),CompanySheetDraftService.withoutBlockedMediaRows(rows,blocked)
                .stream().map(CompanySheetRows.Row::rowNumber).toList());
        verify(drive,times(2)).restore(w,request(BAD));
        verify(drive,times(1)).restore(w,request(GOOD));
        verify(drive).restore(w,request(LATER));
        verify(drive,never()).direct(any(),any(),anyBoolean());
        verifyNoInteractions(importer);
    }
    @Test void allRowsDeferredCanReturnZeroWithoutCreatingAnImport() {
        when(drive.restore(w,request(BAD))).thenReturn(new DriveMediaCenterService.Result(true,"a".repeat(64),0,List.of(),List.of()));
        var rows=List.of(row(127,media("P",BAD)));
        var blocked=service.prepareAutomaticMedia(w,source,claim,rows);
        assertEquals(Set.of(127),blocked);
        assertTrue(CompanySheetDraftService.withoutBlockedMediaRows(rows,blocked).isEmpty());
        verifyNoInteractions(importer);
    }
    @Test void providerConflictAndPermissionFailureRemainFailClosed() {
        var rows=List.of(row(127,media("P",BAD)),row(128,media("P",LATER)));
        for(var status:List.of(HttpStatus.CONFLICT,HttpStatus.FORBIDDEN,HttpStatus.UNAUTHORIZED,HttpStatus.TOO_MANY_REQUESTS,HttpStatus.SERVICE_UNAVAILABLE)) {
            var error=new ApiException(status,"provider error");
            doAnswer(invocation->{throw error;}).when(drive).restore(w,request(BAD));
            assertSame(error,assertThrows(ApiException.class,()->service.prepareAutomaticMedia(w,source,claim,rows)));
        }
        verify(drive,never()).restore(w,request(LATER));
        verifyNoInteractions(importer);
    }
    @Test void missingMappingAfterConvertIsNotSilentlyDeferred() {
        when(drive.restore(w,request(BAD))).thenReturn(result("IMAGE",null));
        when(drive.direct(eq(w),any(DriveMediaCenterService.Request.class),eq(true))).thenReturn(result("IMAGE",null));
        assertEquals(HttpStatus.CONFLICT,assertThrows(ApiException.class,
                ()->service.prepareAutomaticMedia(w,source,claim,List.of(row(127,media("P",BAD))))).status);
        verifyNoInteractions(importer);
    }
    @Test void revokedClaimDoesNotCallMediaProvider() {
        when(db.queryForObject(anyString(),eq(Boolean.class),eq(w),eq(source),eq(actor),eq(claim))).thenReturn(false);
        assertThrows(ApiException.class,()->service.prepareAutomaticMedia(w,source,claim,List.of(row(127,media("P",BAD)))));
        verify(drive,never()).restore(any(),any());
        verifyNoInteractions(importer);
    }
}
