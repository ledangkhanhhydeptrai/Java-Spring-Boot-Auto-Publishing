package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;

class CompanySheetAutomaticSourceTest {
    @Test void validatesAutomaticSourceDefaultsAndExistingRules() {
        CompanySheetAutomaticSourceSmoke.run();
    }
}
