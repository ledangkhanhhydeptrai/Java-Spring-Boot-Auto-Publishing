package com.socialhub.googlesheets.company;

import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompanySheetMediaOnlyTest {
    static final String IMAGE="https://res.cloudinary.com/demo/image/upload/a.jpg";
    static final String VIDEO="https://res.cloudinary.com/demo/video/upload/b.mp4";
    static List<String> row(String type) {
        var cells=new ArrayList<>(Collections.nCopies(25,""));
        cells.set(6,"Đăng");cells.set(10,type);
        return cells;
    }
    @Test void mediaOnlyIsScopedToThreadsAndKeepsEmptyCaption() {
        var cells=row("Single Photo");cells.set(15,IMAGE);
        var approved=CompanySheetRows.parse(751,cells,true);
        assertEquals(CompanySheetRows.Reason.ELIGIBLE,approved.reason());
        assertEquals("",approved.content());
        assertEquals("IMAGE",approved.mediaType());
        assertEquals(CompanySheetRows.Reason.MISSING_CONTENT,CompanySheetRows.parse(751,cells,false).reason());
        assertEquals(CompanySheetDraftRules.Decision.READY,CompanySheetDraftRules.decide(approved,Map.of(),Set.of(),new HashSet<>(),false,true,true));
        assertTrue(CompanySheetDraftRules.matchesStoredMedia(approved,List.of(IMAGE),List.of("IMAGE")));
        assertFalse(CompanySheetDraftRules.matchesStoredMedia(approved,List.of(),List.of()));
        var receipt=CompanySheetReceiptRules.plan(751,approved.fingerprint(),cells,"123",
                "https://www.threads.com/@demo/post/ABC123",OffsetDateTime.parse("2026-12-27T10:00:00Z"));
        assertEquals(CompanySheetReceiptRules.State.READY,receipt.state());
        cells.set(6,"Chờ duyệt");
        assertEquals(CompanySheetRows.Reason.NOT_APPROVED,CompanySheetRows.parse(751,cells,true).reason());
    }
    @Test void videoCarouselAndCtaArePreservedButMissingMediaCannotPublish() {
        var video=row("Video");video.set(14,VIDEO);
        assertEquals("VIDEO",CompanySheetRows.parse(802,video,true).mediaType());
        var multi=row("Multiple Photos");multi.set(15,IMAGE);multi.set(16,IMAGE.replace("a.jpg","b.jpg"));
        assertEquals("CAROUSEL",CompanySheetRows.parse(803,multi,true).mediaType());
        multi.set(3,"CTA only");
        assertEquals("CTA only",CompanySheetRows.parse(803,multi,true).content());
        assertEquals(CompanySheetRows.Reason.MISSING_CONTENT,CompanySheetRows.parse(804,row("Text"),true).reason());
        assertEquals(CompanySheetRows.Reason.MISSING_CONTENT,CompanySheetRows.parse(805,row("Single Photo"),true).reason());
        video.set(14,"invalid");
        assertEquals(CompanySheetRows.Reason.INVALID_MEDIA,CompanySheetRows.parse(802,video,true).reason());
    }
    @Test void distinctMediaKeepDistinctIdentityAndRepeatedMediaDeduplicates() {
        var cells=row("Single Photo");cells.set(15,IMAGE);
        var first=CompanySheetRows.parse(751,cells,true);
        var same=CompanySheetRows.parse(802,cells,true);
        assertEquals(first.fingerprint(),same.fingerprint());
        assertEquals(CompanySheetDraftRules.Decision.DUPLICATE_SOURCE,
                CompanySheetDraftRules.decide(same,Map.of(),Set.of(first.fingerprint()),new HashSet<>(),false,true,true));
        cells.set(15,IMAGE.replace("a.jpg","b.jpg"));
        var distinct=CompanySheetRows.parse(802,cells,true);
        assertNotEquals(first.fingerprint(),distinct.fingerprint());
        assertNotEquals(CompanySheetDraftRules.contentMediaIdentity(first),CompanySheetDraftRules.contentMediaIdentity(distinct));
    }
}
