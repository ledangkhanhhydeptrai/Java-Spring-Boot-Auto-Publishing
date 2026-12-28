package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.media.service.implement.ThreadsVideoNormalizer;
import com.socialhub.media.service.implement.ThreadsVideoProfile;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CompanySheetThreadsVideoDraftsTest {
    private final UUID workspace=UUID.randomUUID(), post=UUID.randomUUID(), id=UUID.randomUUID();
    private final String key="drive_v2_"+"a".repeat(64);
    private final String raw="https://res.cloudinary.com/test/video/upload/v123/socialhub/videos/"+key+".mp4";
    private final String ready=ThreadsVideoProfile.delivery("test",key,raw).url();
    private final String source="https://drive.google.com/file/d/testFile12345/view";
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final ThreadsVideoNormalizer normalizer=mock(ThreadsVideoNormalizer.class);
    private final com.socialhub.media.drive.DriveMediaCenterService drive=mock(com.socialhub.media.drive.DriveMediaCenterService.class);
    private final CompanySheetThreadsVideoDrafts service=new CompanySheetThreadsVideoDrafts(db,normalizer,drive);
    private final CompanySheetDispatchGuard.Row draft=new CompanySheetDispatchGuard.Row(workspace,UUID.randomUUID(),2,post,
            "test-sheet",1,"fingerprint",UUID.randomUUID(),"text","THREADS","","");
    private CompanySheetThreadsVideoDrafts.Media media(UUID owner,String url,String mapped) {
        return new CompanySheetThreadsVideoDrafts.Media(id,"VIDEO",url,source,owner,source,"VIDEO",key,mapped);
    }
    private void rows(CompanySheetThreadsVideoDrafts.Media... entries) {
        doReturn(List.of(entries)).when(db).query(anyString(),org.mockito.ArgumentMatchers
                .<RowMapper<CompanySheetThreadsVideoDrafts.Media>>any(),eq(post));
    }
    private String snapshot(String url){return id+":VIDEO:"+url;}

    @Test void pendingDoesNotWriteAnything() {
        rows(media(workspace,raw,raw));
        when(normalizer.ready(key,raw)).thenThrow(new ThreadsVideoNormalizer.Pending());
        assertThrows(ThreadsVideoNormalizer.Pending.class,()->service.prepare(draft,snapshot(raw)));
        verify(db,never()).update(anyString(),any(Object[].class));
    }
    @Test void foreignOrChangedReceiptNeverCallsCloudinary() {
        rows(media(UUID.randomUUID(),raw,raw));
        assertThrows(ApiException.class,()->service.prepare(draft,snapshot(raw)));
        rows(media(workspace,raw,ready));
        assertThrows(ApiException.class,()->service.prepare(draft,snapshot(raw)));
        verifyNoInteractions(normalizer);
    }
    @Test void separateVariantAndStaleDraftGuard() {
        rows(media(workspace,raw,raw));
        when(normalizer.ready(key,raw)).thenReturn(ready);
        var plan=service.prepare(draft,snapshot(raw));
        assertEquals(1,plan.changes().size());
        assertEquals(ThreadsVideoProfile.variantKey(key),plan.changes().getFirst().key());
        assertEquals(ready,plan.changes().getFirst().url());
        rows(media(workspace,ready,ready));
        assertThrows(ApiException.class,()->service.apply(draft,plan));
        verify(db,never()).update(anyString(),any(Object[].class));
    }
    @Test void previouslyNormalizedDraftKeepsItsReceipt() {
        rows(media(workspace,ready,ready));
        when(normalizer.ready(key,ready)).thenReturn(ready);
        var plan=service.prepare(draft,snapshot(ready));
        assertTrue(plan.changes().isEmpty());
        assertEquals(snapshot(ready),service.apply(draft,plan));
        verify(db,never()).update(anyString(),any(Object[].class));
    }
    @Test void localUpgradeUsesOnlyAuthorizedExactDraftReceipt(){
        rows(media(workspace,raw,raw));
        when(drive.localThreadsVideoEnabled()).thenReturn(true);
        String local=ThreadsVideoProfile.localVariantKey(key);
        String url="https://res.cloudinary.com/test/video/upload/v123/socialhub/videos/"+ThreadsVideoProfile.localPublicId(local)+".mp4";
        when(drive.prepareExistingLocalVideo(workspace,source,key)).thenReturn(
                new com.socialhub.media.drive.DriveMediaCenterService.LocalVideoReceipt(local,url));
        var plan=service.prepare(draft,snapshot(raw));
        assertEquals(1,plan.changes().size());
        assertEquals(local,plan.changes().getFirst().key());
        assertTrue(plan.changes().getFirst().local());
        verify(normalizer,never()).ready(anyString(),anyString());
        verify(db,never()).update(anyString(),any(Object[].class));
    }
}
