package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.interfaces.ExcelImportService;
import com.socialhub.media.drive.DriveMediaCenterService;
import com.socialhub.media.drive.DriveMediaRetryReason;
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
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(mapped("VIDEO"));
        when(drive.restoreCompanyMedia(w,request(LATER),"THREADS")).thenReturn(mapped("IMAGE"));
        var rows=List.of(row(126,media("P",GOOD)),row(127,media("P",BAD),media("Q",GOOD)),
                row(128,media("P",BAD)),row(129,media("P",LATER)),row(130,media("P",GOOD)));
        var blocked=service.prepareAutomaticMedia(w,source,claim,rows);
        assertEquals(Set.of(127,128),blocked);
        assertEquals(List.of(126,129,130),CompanySheetDraftService.withoutBlockedMediaRows(rows,blocked)
                .stream().map(CompanySheetRows.Row::rowNumber).toList());
        verify(drive,times(2)).restoreCompanyMedia(w,request(BAD),"THREADS");
        verify(drive,times(1)).restoreCompanyMedia(w,request(GOOD),"THREADS");
        verify(drive).restoreCompanyMedia(w,request(LATER),"THREADS");
        verify(drive,never()).convertCompanyMedia(any(),any(),anyString());
        verifyNoInteractions(importer);
    }
    @Test void unsupportedMimeAtP34DefersWholeRowAndImportsOtherRows() {
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenThrow(new DriveMediaCenterService.UnsupportedMediaMime());
        when(drive.restoreCompanyMedia(w,request(LATER),"THREADS")).thenReturn(mapped("IMAGE"));
        var rows=List.of(row(33,media("P",GOOD)),row(34,media("P",BAD),media("Q",LATER)),
                row(35,media("P",LATER)),row(36,media("P",BAD)));
        var blocked=service.prepareAutomaticMedia(w,source,claim,rows);
        assertEquals(Set.of(34,36),blocked);
        assertEquals(List.of(33,35),CompanySheetDraftService.withoutBlockedMediaRows(rows,blocked)
                .stream().map(CompanySheetRows.Row::rowNumber).toList());
        verify(drive,times(2)).restoreCompanyMedia(w,request(BAD),"THREADS");
        verify(drive).restoreCompanyMedia(w,request(LATER),"THREADS");
        verifyNoInteractions(importer);
        // Fixing the file permits the same row in the next discovery cycle.
        doReturn(mapped("IMAGE")).when(drive).restoreCompanyMedia(w,request(BAD),"THREADS");
        assertTrue(service.prepareAutomaticMedia(w,source,claim,rows).isEmpty());
    }
    @Test void oversizeVideoDefersOnlyThatRowAndNextRowIsReady() {
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS"))
                .thenThrow(new DriveMediaCenterService.MediaSizeRejected("VIDEO",100_000_000,99_614_720));
        when(drive.restoreCompanyMedia(w,request(LATER),"THREADS")).thenReturn(mapped("IMAGE"));
        var rows=List.of(row(2,new CompanySheetRows.Media("O",BAD,"VIDEO")),row(3,media("P",LATER)));
        var batch=service.prepareMediaBatch(w,source,claim,rows,true,"THREADS");
        assertEquals(Set.of(3),batch.readyRows());
        assertEquals(1,batch.invalidRows());
        assertNull(batch.resumeRow());
        assertFalse(batch.uploadRetry());
        verify(drive).restoreCompanyMedia(w,request(LATER),"THREADS");
        verifyNoInteractions(importer);
    }
    @Test void missingRevisionDefersWholeThreadsRowOnly() {
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenThrow(new DriveMediaCenterService.MissingMediaRevision());
        when(drive.restoreCompanyMedia(w,request(LATER),"THREADS")).thenReturn(mapped("IMAGE"));
        var batch=service.prepareMediaBatch(w,source,claim,List.of(row(84,media("P",GOOD)),
                row(85,media("P",GOOD),media("Q",BAD)),row(86,media("P",LATER))),true,"THREADS");
        assertEquals(Set.of(84,86),batch.readyRows());
        assertEquals(1,batch.invalidRows());
        assertFalse(batch.uploadRetry());
        verifyNoInteractions(importer);
    }
    @Test void unrelatedBadRequestStillAbortsInsteadOfSkipping() {
        var error=new ApiException(HttpStatus.BAD_REQUEST,"Unrelated validation failure");
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenThrow(error);
        assertSame(error,assertThrows(ApiException.class,()->service.prepareAutomaticMedia(w,source,claim,
                List.of(row(34,media("P",BAD)),row(35,media("P",LATER))))));
        verify(drive,never()).restoreCompanyMedia(w,request(LATER),"THREADS");
    }
    @Test void unsupportedMimeAfterRestoreAlsoDefersWholeRow() {
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("IMAGE",null));
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS")))
                .thenThrow(new DriveMediaCenterService.UnsupportedMediaMime());
        when(drive.restoreCompanyMedia(w,request(LATER),"THREADS")).thenReturn(mapped("IMAGE"));
        var rows=List.of(row(34,media("P",BAD)),row(35,media("P",LATER)));
        assertEquals(Set.of(34),service.prepareAutomaticMedia(w,source,claim,rows));
        verify(drive).restoreCompanyMedia(w,request(LATER),"THREADS");
    }
    @Test void allRowsDeferredCanReturnZeroWithoutCreatingAnImport() {
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(new DriveMediaCenterService.Result(true,"a".repeat(64),0,List.of(),List.of()));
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
            doAnswer(invocation->{throw error;}).when(drive).restoreCompanyMedia(w,request(BAD),"THREADS");
            assertSame(error,assertThrows(ApiException.class,()->service.prepareAutomaticMedia(w,source,claim,rows)));
        }
        verify(drive,never()).restoreCompanyMedia(w,request(LATER),"THREADS");
        verifyNoInteractions(importer);
    }
    @Test void missingMappingAfterConvertIsNotSilentlyDeferred() {
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("IMAGE",null));
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS"))).thenReturn(result("IMAGE",null));
        assertEquals(HttpStatus.CONFLICT,assertThrows(ApiException.class,
                ()->service.prepareAutomaticMedia(w,source,claim,List.of(row(127,media("P",BAD))))).status);
        verifyNoInteractions(importer);
    }
    @Test void incrementalBudgetCommitsOnlyFullyReadyPrefix() {
        var rows=new java.util.ArrayList<CompanySheetRows.Row>();
        for(int n=2;n<=7;n++) {
            String url="https://drive.google.com/file/d/batchFile000"+n+"/view";
            rows.add(row(n,media("P",url)));
            when(drive.restoreCompanyMedia(w,request(url),"THREADS")).thenReturn(result("IMAGE",null));
        }
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS"))).thenReturn(mapped("IMAGE"));
        var batch=service.prepareMediaBatch(w,source,claim,rows,true);
        assertEquals(Set.of(2,3,4,5,6),batch.readyRows());
        assertEquals(7,batch.resumeRow());
        assertFalse(batch.uploadRetry());
        verify(drive,times(5)).convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS"));
    }
    @Test void failedSecondAttachmentDoesNotImportFirstAttachmentAlone() {
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("IMAGE",null));
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS")))
                .thenThrow(new DriveMediaCenterService.MediaUploadPending());
        var rows=List.of(row(26,media("P",GOOD)),row(28,media("P",GOOD),media("Q",BAD)),row(29,media("P",LATER)));
        var batch=service.prepareMediaBatch(w,source,claim,rows,true);
        assertEquals(Set.of(26),batch.readyRows());
        assertEquals(29,batch.resumeRow());
        assertTrue(batch.uploadRetry());
        verify(drive,never()).restoreCompanyMedia(w,request(LATER),"THREADS");
    }
    @Test void videoNormalizationInProgressDoesNotBindOrSkipApproval() {
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("VIDEO",null));
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS")))
                .thenThrow(new com.socialhub.media.service.implement.ThreadsVideoNormalizer.Pending());
        var batch=service.prepareMediaBatch(w,source,claim,List.of(
                row(26,new CompanySheetRows.Media("O",BAD,"VIDEO")),row(27,media("P",LATER))),true,"THREADS");
        assertTrue(batch.readyRows().isEmpty());
        assertEquals(27,batch.resumeRow());
        assertTrue(batch.uploadRetry());
        verifyNoInteractions(importer);
    }
    @Test void generic503AndAuthorizationErrorsRemainFailClosed() {
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("IMAGE",null));
        for(var status:List.of(HttpStatus.SERVICE_UNAVAILABLE,HttpStatus.TOO_MANY_REQUESTS,HttpStatus.FORBIDDEN,HttpStatus.UNAUTHORIZED,HttpStatus.CONFLICT)) {
            var error=new ApiException(status,"provider error");
            doThrow(error).when(drive).convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS"));
            assertSame(error,assertThrows(ApiException.class,()->service.prepareMediaBatch(w,source,claim,
                List.of(row(26,media("P",GOOD)),row(28,media("P",BAD))),true)));
        }
    }
    @Test void revokedClaimDoesNotCallMediaProvider() {
        when(db.queryForObject(anyString(),eq(Boolean.class),eq(w),eq(source),eq(actor),eq(claim))).thenReturn(false);
        assertThrows(ApiException.class,()->service.prepareAutomaticMedia(w,source,claim,List.of(row(127,media("P",BAD)))));
        verify(drive,never()).restoreCompanyMedia(any(),any(),anyString());
        verifyNoInteractions(importer);
    }
    @Test void driveReadFailureOnImageOfMixedRowPreservesReadyPrefixAndResume() {
        String video="https://drive.google.com/file/d/videoFile001/view";
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(video),"THREADS"))
                .thenReturn(result("VIDEO","https://res.cloudinary.com/test/video/upload/test.mp4"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("IMAGE",null));
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS")))
                .thenThrow(new DriveMediaCenterService.MediaReadPending(DriveMediaRetryReason.CHECKSUM_CHANGED));
        var rows=List.of(row(27,media("P",GOOD)),row(28,new CompanySheetRows.Media("O",video,"VIDEO"),media("P",BAD)),row(29,media("P",LATER)));
        var batch=service.prepareMediaBatch(w,source,claim,rows,true);
        assertEquals(Set.of(27),batch.readyRows());
        assertEquals(29,batch.resumeRow());
        assertTrue(batch.uploadRetry());
        verify(drive,never()).restoreCompanyMedia(w,request(LATER),"THREADS");
        verifyNoInteractions(importer);
    }
    @Test void malformedImageSkipsOnlyItsRowAndNextRowIsReady() {
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenReturn(result("IMAGE",null));
        when(drive.convertCompanyMedia(eq(w),any(DriveMediaCenterService.Request.class),eq("THREADS")))
                .thenThrow(new DriveMediaCenterService.MediaSignatureRejected());
        when(drive.restoreCompanyMedia(w,request(LATER),"THREADS")).thenReturn(mapped("IMAGE"));
        var batch=service.prepareMediaBatch(w,source,claim,
                List.of(row(27,media("P",GOOD)),row(28,media("P",BAD)),row(29,media("P",LATER))),true);
        assertEquals(Set.of(27,29),batch.readyRows());
        assertEquals(1,batch.invalidRows());
        assertFalse(batch.uploadRetry());
    }
    @Test void typedRestoreRevisionFailurePreservesReadyRows() {
        when(drive.restoreCompanyMedia(w,request(GOOD),"THREADS")).thenReturn(mapped("IMAGE"));
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS"))
                .thenThrow(new DriveMediaCenterService.MediaReadPending(DriveMediaRetryReason.REVISION_CHANGED));
        var batch=service.prepareMediaBatch(w,source,claim,
                List.of(row(27,media("P",GOOD)),row(28,media("P",BAD)),row(29,media("P",LATER))),true);
        assertEquals(Set.of(27),batch.readyRows());
        assertEquals(29,batch.resumeRow());
        assertTrue(batch.uploadRetry());
    }
    @Test void newReadDeferralDoesNotApplyToFanpageOrManual() {
        var failure=new DriveMediaCenterService.MediaReadPending(DriveMediaRetryReason.READ_HTTP_5XX);
        when(drive.restoreCompanyMedia(w,request(BAD),"FACEBOOK_PAGE")).thenThrow(failure);
        when(drive.restoreCompanyMedia(w,request(BAD),"THREADS")).thenThrow(failure);
        var rows=List.of(row(28,media("P",BAD)));
        assertSame(failure,assertThrows(ApiException.class,()->service.prepareMediaBatch(w,source,claim,rows,true,"FACEBOOK_PAGE")));
        assertSame(failure,assertThrows(ApiException.class,()->service.prepareMediaBatch(w,source,claim,rows,false,"THREADS")));
    }
}
