package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CompanySheetDispatchIdleStateTest {
    @Test void deferredPublishedReceiptDoesNotBlockActiveBrand() {
        assertEquals("WAIT_NEW_CONTENT",CompanySheetDispatchService.idleState(Set.of(),true,false,0,true));
        assertEquals("WAIT_NEW_CONTENT",CompanySheetDispatchService.idleState(Set.of(),true,false,250,false));
    }
    @Test void otherUnresolvedWorkRetainsItsStatus() {
        assertEquals("WAIT_ACCOUNT_OR_QUOTA",CompanySheetDispatchService.idleState(Set.of(),true,true,0,true));
        assertEquals("REVIEW_DUPLICATE_CONTENT",CompanySheetDispatchService.idleState(Set.of("CROSS_SOURCE_DUPLICATE"),true,true,0,true));
    }
    @Test void historicalPublishedHoldsDoNotReportDuplicatesOrMaskOtherWork() {
        var history=Set.of("ACCOUNT_DELETED_PUBLISHED");
        assertEquals("SHEET_ACCOUNT_DELETED_PUBLISHED",CompanySheetDispatchService.idleState(history,false,false,33,false));
        assertEquals("WAIT_ACCOUNT_OR_QUOTA",CompanySheetDispatchService.idleState(history,true,true,0,true));
        assertEquals("WAIT_NEW_CONTENT",CompanySheetDispatchService.idleState(history,true,false,0,true));
    }
    @Test void unresolvedHoldsRetainAnAccurateReviewState() {
        assertEquals("REVIEW_ACCOUNT_DELETED_PENDING",CompanySheetDispatchService.idleState(Set.of("ACCOUNT_DELETED_PENDING"),false,false,0,true));
        assertEquals("REVIEW_ACCOUNT_DELETED_PENDING",CompanySheetDispatchService.idleState(Set.of("ACCOUNT_DELETED_PENDING","ACCOUNT_DELETED_PUBLISHED"),false,false,0,true));
        assertEquals("REVIEW_DUPLICATE_CONTENT",CompanySheetDispatchService.idleState(Set.of("CROSS_SOURCE_DUPLICATE","ACCOUNT_DELETED_PUBLISHED","ACCOUNT_DELETED_PENDING"),false,false,0,true));
        assertEquals("REVIEW_HELD_CONTENT",CompanySheetDispatchService.idleState(Set.of("FUTURE_HOLD","ACCOUNT_DELETED_PUBLISHED"),false,false,0,true));
    }
    @Test void existingEmptySourceStatesAreUnchanged() {
        assertEquals("IDLE",CompanySheetDispatchService.idleState(Set.of(),false,false,0,true));
        assertEquals("SHEET_CAUGHT_UP",CompanySheetDispatchService.idleState(Set.of(),false,false,2,true));
        assertEquals("SHEET_COMPLETED_DRAFTS",CompanySheetDispatchService.idleState(Set.of(),false,false,2,false));
    }
}
