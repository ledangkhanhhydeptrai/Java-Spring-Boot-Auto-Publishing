package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static com.socialhub.googlesheets.company.CompanySheetDraftRules.Decision.*;
import static com.socialhub.googlesheets.company.CompanySheetRows.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class CompanySheetReceiptDriftTest {
    @Test void onlyAnExactPreviouslyImportedEligibleRowIsACandidate() {
        assertEquals(List.of(22,23),CompanySheetReceiptDrift.observedRows(List.of(
                finding(23,ALREADY_IMPORTED,ELIGIBLE),
                finding(22,ALREADY_IMPORTED,ELIGIBLE),
                finding(22,ALREADY_IMPORTED,ELIGIBLE),
                finding(1,ALREADY_IMPORTED,ELIGIBLE),
                finding(24,SOURCE_CHANGED,ELIGIBLE),
                finding(25,IMPORTED_HELD,ELIGIBLE),
                finding(26,READY,ELIGIBLE),
                finding(27,POST_REMOVED,ELIGIBLE),
                finding(28,NOT_ELIGIBLE,COMPLETED),
                finding(29,NOT_ELIGIBLE,EXISTING_LINK),
                finding(30,NOT_ELIGIBLE,EXISTING_PUBLISH_TIME),
                finding(31,NOT_ELIGIBLE,NOT_APPROVED)
        )));
    }

    @Test void candidatesAreBoundedToOnePageAndNeverDuplicated() {
        var input=new ArrayList<>(IntStream.rangeClosed(2,250)
                .mapToObj(row->finding(row,ALREADY_IMPORTED,ELIGIBLE)).toList());
        input.add(finding(2,ALREADY_IMPORTED,ELIGIBLE));
        assertEquals(IntStream.rangeClosed(2,201).boxed().toList(),CompanySheetReceiptDrift.observedRows(input));
    }

    static CompanySheetDraftService.Finding finding(int row,CompanySheetDraftRules.Decision decision,CompanySheetRows.Reason reason) {
        return new CompanySheetDraftService.Finding(row,decision,reason,"IMAGE",null);
    }
}
