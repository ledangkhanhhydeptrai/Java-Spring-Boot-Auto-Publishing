package com.socialhub.googlesheets.company;
import org.junit.jupiter.api.Test;
class CompanySheetCrossSourceHoldTest {
    @Test void isolatedHeldImportPreservesDeduplication() { CompanySheetCrossSourceHoldSmoke.main(new String[0]); }
}
