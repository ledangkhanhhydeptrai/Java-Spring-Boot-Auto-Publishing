package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;

class CompanySheetMultiplePhotosVideoTest {
    @Test void validatesNewLayoutAcrossImportAndPublish() {
        CompanySheetMultiplePhotosVideoSmoke.main(new String[0]);
    }
    @Test void preservesLegacyMixedCarousel() {
        CompanySheetMixedCarouselSmoke.main(new String[0]);
    }
}
