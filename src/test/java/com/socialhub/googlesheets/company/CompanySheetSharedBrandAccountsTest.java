package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class CompanySheetSharedBrandAccountsTest {
    @Test void existingBrandCanShareWithoutMovingOtherJobs() {
        assertFalse(CompanySheetBrandAccountsController.pendingConflicts(true,"B",Set.of("101"),"A","101"));
        assertFalse(CompanySheetBrandAccountsController.pendingConflicts(true,"B",Set.of("101"),"B","101"));
        assertTrue(CompanySheetBrandAccountsController.pendingConflicts(true,"B",Set.of("101"),"B","102"));
    }
    @Test void firstActivationCannotStrandOtherBrands() {
        assertTrue(CompanySheetBrandAccountsController.pendingConflicts(false,"B",Set.of("101"),"A","101"));
        assertTrue(CompanySheetBrandAccountsController.pendingConflicts(false,"B",Set.of("101"),"A","102"));
    }
}
