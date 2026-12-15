package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;

class CompanySheetNonPublishableDraftTest {
    @Test void nonPublishableDraftsDoNotBlockNextEligibleRow() {
        CompanySheetNonPublishableDraftSmoke.run();
    }
}
