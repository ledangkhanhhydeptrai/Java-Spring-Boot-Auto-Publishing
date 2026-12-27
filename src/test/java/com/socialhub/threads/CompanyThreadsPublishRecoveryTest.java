package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.time.OffsetDateTime;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsPublishRecoveryTest {
    private final OffsetDateTime submitted=OffsetDateTime.parse("2026-12-27T22:01:46.712+07:00");
    private final OffsetDateTime now=submitted.plusMinutes(2);
    private final CompanyThreadsPublishRecovery.Proof proof=
            CompanyThreadsPublishRecovery.proof("17993996927898623","29873298322293910",submitted,"caption","media");
    private CompanyThreadsPublishRecovery.Listed entry(String id, String text, OffsetDateTime at){
        return new CompanyThreadsPublishRecovery.Listed(id,text,"https://www.threads.com/@account/post/abc","CAROUSEL_ALBUM",at);
    }

    @Test void proofRoundTripsAndRejectsChangedPayloadOrAccount(){
        assertEquals(proof,CompanyThreadsPublishRecovery.parse(proof.encode()));
        assertTrue(CompanyThreadsPublishRecovery.eligible(proof,now,proof.account(),"caption","media"));
        assertFalse(CompanyThreadsPublishRecovery.eligible(proof,now,proof.account(),"edited","media"));
        assertFalse(CompanyThreadsPublishRecovery.eligible(proof,now,proof.account(),"caption","edited"));
        assertFalse(CompanyThreadsPublishRecovery.eligible(proof,now,"123","caption","media"));
        assertFalse(CompanyThreadsPublishRecovery.eligible(proof,submitted.plusMinutes(15),proof.account(),"caption","media"));
    }

    @Test void malformedOrCaptionlessProofIsNotAuthorization(){
        assertTrue(CompanyThreadsPublishRecovery.parse("Threads result uncertain") == null);
        assertTrue(CompanyThreadsPublishRecovery.parse(proof.encode()+"|x") == null);
        assertTrue(CompanyThreadsPublishRecovery.proof("x","123",submitted,"caption","media") == null);
        assertTrue(CompanyThreadsPublishRecovery.proof("456","123",submitted," ","media") == null);
    }

    @Test void exactObservedTimeIsAcceptedButOldFutureAndLatePostsAreNot(){
        var at=CompanyThreadsPublishRecovery.timestamp("2026-12-27T15:01:47+0000");
        assertTrue(CompanyThreadsPublishRecovery.within(proof,at,now));
        assertFalse(CompanyThreadsPublishRecovery.within(proof,submitted.minusSeconds(3),now));
        assertFalse(CompanyThreadsPublishRecovery.within(proof,submitted.plusSeconds(121),now.plusMinutes(1)));
        assertFalse(CompanyThreadsPublishRecovery.within(proof,submitted.plusSeconds(3),submitted.plusSeconds(2)));
        assertTrue(CompanyThreadsPublishRecovery.timestamp("invalid") == null);
    }

    @Test void uniqueMatchNeedsCompleteWindowAndRejectsDuplicates(){
        var matched=entry("18126881162318900","caption",submitted.plusSeconds(1));
        var old=entry("12","caption",submitted.minusMinutes(1));
        assertEquals(matched,CompanyThreadsPublishRecovery.unique(proof,"caption",List.of(matched,old),true,now));
        assertTrue(CompanyThreadsPublishRecovery.unique(proof,"caption",List.of(matched),true,now) == null);
        assertTrue(CompanyThreadsPublishRecovery.unique(proof,"caption",List.of(matched,entry("13","caption",submitted)),false,now) == null);
        assertTrue(CompanyThreadsPublishRecovery.unique(proof,"caption",List.of(old,matched),false,now) == null);
        assertTrue(CompanyThreadsPublishRecovery.unique(proof,"caption",List.of(old),false,now) == null);
    }

    @Test void mediaShapesAreDistinct(){
        assertEquals("TEXT",CompanyThreadsPublishRecovery.mediaType(List.of()));
        assertEquals("IMAGE",CompanyThreadsPublishRecovery.mediaType(List.of("IMAGE")));
        assertEquals("VIDEO",CompanyThreadsPublishRecovery.mediaType(List.of("VIDEO")));
        assertEquals("CAROUSEL_ALBUM",CompanyThreadsPublishRecovery.mediaType(List.of("IMAGE","IMAGE","IMAGE","IMAGE")));
    }
}
