package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CompanySheetDispatchIdleStateTest {
    @Test void deferredPublishedReceiptDoesNotBlockActiveBrand() {
        assertEquals("WAIT_NEW_CONTENT",CompanySheetDispatchService.idleState(false,true,false,0,true));
        assertEquals("WAIT_NEW_CONTENT",CompanySheetDispatchService.idleState(false,true,false,250,false));
    }
    @Test void otherUnresolvedWorkRetainsItsStatus() {
        assertEquals("WAIT_ACCOUNT_OR_QUOTA",CompanySheetDispatchService.idleState(false,true,true,0,true));
        assertEquals("REVIEW_DUPLICATE_CONTENT",CompanySheetDispatchService.idleState(true,true,true,0,true));
    }
    @Test void existingEmptySourceStatesAreUnchanged() {
        assertEquals("IDLE",CompanySheetDispatchService.idleState(false,false,false,0,true));
        assertEquals("SHEET_CAUGHT_UP",CompanySheetDispatchService.idleState(false,false,false,2,true));
        assertEquals("SHEET_COMPLETED_DRAFTS",CompanySheetDispatchService.idleState(false,false,false,2,false));
    }
}
