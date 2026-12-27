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
    @Test void approvedRowsCanReuseMediaWithoutDuplicateBindings() {
        var cells=row("Single Photo");cells.set(15,IMAGE);
        var first=CompanySheetRows.parse(802,cells,true);
        var same=CompanySheetRows.parse(853,cells,true);
        var firstHash=CompanySheetDraftRules.bindingFingerprint(first,true);
        var sameHash=CompanySheetDraftRules.bindingFingerprint(same,true);
        assertEquals(first.fingerprint(),same.fingerprint());
        assertNotEquals(firstHash,sameHash);
        // V1 media-only bindings used the original unscoped hash; no migration.
        var prior=Map.of(802,new CompanySheetDraftRules.Binding(802,first.fingerprint(),true));
        assertEquals(CompanySheetDraftRules.Decision.READY,
                CompanySheetDraftRules.decide(same,prior,Set.of(first.fingerprint()),new HashSet<>(),false,true,true));
        var seen=new HashSet<String>();
        assertEquals(CompanySheetDraftRules.Decision.READY,
                CompanySheetDraftRules.decide(first,Map.of(),Set.of(),seen,false,true,true));
        assertEquals(CompanySheetDraftRules.Decision.READY,
                CompanySheetDraftRules.decide(same,Map.of(),Set.of(),seen,false,true,true));
        assertEquals(CompanySheetDraftRules.Decision.DUPLICATE_CONTENT,
                CompanySheetDraftRules.decide(same,Map.of(),Set.of(),seen,false,true,true));
        assertTrue(CompanySheetDraftRules.allowSameSourceMediaReuse(same,true,802));
        assertFalse(CompanySheetDraftRules.allowSameSourceMediaReuse(same,true,853));
        assertFalse(CompanySheetDraftRules.allowSameSourceMediaReuse(same,true,null));
        assertFalse(CompanySheetDraftRules.allowSameSourceMediaReuse(same,false,802));
        assertEquals(CompanySheetDraftRules.Decision.DUPLICATE_CONTENT,
                CompanySheetDraftRules.decide(same,Map.of(),Set.of(),new HashSet<>(),true,true,true));
    }
    @Test void existingRowRetryAndChangedMediaRemainGuarded() {
        var cells=row("Single Photo");cells.set(15,IMAGE);
        var first=CompanySheetRows.parse(802,cells,true);
        var scoped=CompanySheetDraftRules.bindingFingerprint(first,true);
        for(String stored:List.of(scoped,first.fingerprint())) {
            var prior=Map.of(802,new CompanySheetDraftRules.Binding(802,stored,true));
            assertEquals(CompanySheetDraftRules.Decision.ALREADY_IMPORTED,
                    CompanySheetDraftRules.decide(first,prior,Set.of(stored),new HashSet<>(),false,true,true));
            assertEquals(CompanySheetDraftRules.Decision.POST_REMOVED,
                    CompanySheetDraftRules.decide(first,Map.of(802,new CompanySheetDraftRules.Binding(802,stored,false)),
                            Set.of(stored),new HashSet<>(),false,true,true));
            var changed=new ArrayList<>(cells);changed.set(15,IMAGE.replace("a.jpg","b.jpg"));
            var distinct=CompanySheetRows.parse(802,changed,true);
            assertEquals(CompanySheetDraftRules.Decision.SOURCE_CHANGED,
                    CompanySheetDraftRules.decide(distinct,prior,Set.of(stored),new HashSet<>(),false,true,true));
        }
        cells.set(2,"Real caption");
        var captioned=CompanySheetRows.parse(802,cells,true);
        var repeated=CompanySheetRows.parse(853,cells,true);
        assertEquals(captioned.fingerprint(),CompanySheetDraftRules.bindingFingerprint(captioned,true));
        assertFalse(CompanySheetDraftRules.allowSameSourceMediaReuse(repeated,true,802));
        assertEquals(CompanySheetDraftRules.Decision.DUPLICATE_SOURCE,
                CompanySheetDraftRules.decide(repeated,Map.of(),Set.of(captioned.fingerprint()),new HashSet<>(),false,true,true));
    }
    @Test void scopedAndLegacyReceiptsAreCompatibleButWrongRowCannotReceiveScopedReceipt() {
        var cells=row("Single Photo");cells.set(15,IMAGE);
        var parsed=CompanySheetRows.parse(853,cells,true);
        var scoped=CompanySheetDraftRules.bindingFingerprint(parsed,true);
        var at=OffsetDateTime.parse("2026-12-27T10:00:00Z");
        var url="https://www.threads.com/@demo/post/ABC123";
        assertFalse(CompanySheetDraftRules.matchesFingerprint(parsed,scoped,false));
        for(String stored:List.of(scoped,parsed.fingerprint())) {
            assertTrue(CompanySheetDraftRules.matchesFingerprint(parsed,stored,true));
            var receipt=CompanySheetReceiptRules.plan(853,stored,cells,"123",url,at);
            assertEquals(CompanySheetReceiptRules.State.READY,receipt.state());
            assertEquals("Hoàn thành",receipt.proposedCells().get("G853"));
            assertEquals(CompanySheetApprovalRules.FailurePlan.WRITE,
                    CompanySheetApprovalRules.failurePlan(853,stored,cells,false));
            var complete=new ArrayList<>(cells);
            complete.set(6,"Hoàn thành");complete.set(11,url);complete.set(12,"27/12/2026 17:00:00");
            assertEquals(CompanySheetCompletedDraftRules.Decision.SKIP,
                    CompanySheetCompletedDraftRules.check(853,stored,"",complete,false,false,false));
        }
        assertEquals(CompanySheetReceiptRules.State.REVIEW_SOURCE,
                CompanySheetReceiptRules.plan(802,scoped,cells,"123",url,at).state());
        assertEquals(CompanySheetApprovalRules.FailurePlan.HOLD,
                CompanySheetApprovalRules.failurePlan(802,scoped,cells,false));
        var changed=new ArrayList<>(cells);changed.set(15,IMAGE.replace("a.jpg","b.jpg"));
        assertEquals(CompanySheetReceiptRules.State.REVIEW_SOURCE,
                CompanySheetReceiptRules.plan(853,scoped,changed,"123",url,at).state());
    }
}
