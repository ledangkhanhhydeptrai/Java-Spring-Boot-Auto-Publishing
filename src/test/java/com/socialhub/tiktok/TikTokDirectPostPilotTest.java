package com.socialhub.tiktok;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import org.junit.jupiter.api.Test;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class TikTokDirectPostPilotTest {
    @Test void privatePilotRequiresAllSendGates() {
        TikTokSettings s=new TikTokSettings();
        s.enabled=true;s.clientKey="sandbox";s.clientSecret="test";
        s.redirectUri="https://example.test/api/tiktok/oauth/callback";
        s.frontendReturnUrl="https://example.test/tiktok";
        s.tokenKey=Base64.getEncoder().encodeToString(new byte[32]);
        s.requestPublishScope=true;s.directPostEnabled=true;s.uploadEnabled=false;
        assertFalse(s.directPostAvailable());
        assertThrows(ApiException.class,s::requireDirectPost);
        s.uploadEnabled=true;
        assertTrue(s.directPostAvailable());
        s.requestPublishScope=false;
        assertFalse(s.directPostAvailable());
    }

    @Test void validateFreshCreatorOptionsBeforeReservation() throws Exception {
        var json=new ObjectMapper();
        var creator=TikTokApi.parseCreatorInfo(json.readTree("""
            {"creator_nickname":"Test creator","privacy_level_options":["PUBLIC_TO_EVERYONE","SELF_ONLY"],
            "comment_disabled":true,"duet_disabled":true,"stitch_disabled":false,"max_video_post_duration_sec":60}
            """));
        assertEquals(60,creator.maxVideoDurationSeconds());
        assertDoesNotThrow(()->TikTokDraftService.validateDirectOptions(creator,options("SELF_ONLY",true,true,false,false)));
        assertThrows(ApiException.class,()->TikTokDraftService.validateDirectOptions(creator,options("PUBLIC_TO_EVERYONE",true,true,true,false)));
        assertThrows(ApiException.class,()->TikTokDraftService.validateDirectOptions(creator,options("",true,true,true,false)));
        assertThrows(ApiException.class,()->TikTokDraftService.validateDirectOptions(creator,options("SELF_ONLY",false,true,true,false)));
        assertThrows(ApiException.class,()->TikTokDraftService.validateDirectOptions(creator,options("SELF_ONLY",true,false,true,false)));
        assertThrows(ApiException.class,()->TikTokDraftService.validateDirectOptions(creator,options("SELF_ONLY",true,true,true,true)));
        var unavailable=new TikTokApi.CreatorInfo("Test",List.of("PUBLIC_TO_EVERYONE"),false,false,false,60);
        assertThrows(ApiException.class,()->TikTokDraftService.validateDirectOptions(unavailable,options("SELF_ONLY",true,true,true,false)));
    }

    @Test void neverTreatDirectInboxAsPublished() {
        var job=new TikTokDraftService.Job(UUID.randomUUID(),UUID.randomUUID(),"test","test.mp4",32,"PROCESSING",true,null,null,"DIRECT_POST");
        assertEquals("NEEDS_REVIEW",TikTokDraftService.checkedState(job,new TikTokApi.Status("SEND_TO_USER_INBOX","",null)));
        assertEquals("PUBLISHED",TikTokDraftService.checkedState(job,new TikTokApi.Status("PUBLISH_COMPLETE","",null)));
    }

    private static TikTokApi.DirectPostOptions options(String privacy,boolean disableComment,boolean disableDuet,
                                                       boolean disableStitch,boolean branded) {
        return new TikTokApi.DirectPostOptions("test",privacy,disableComment,disableDuet,disableStitch,branded,false,false);
    }
}
