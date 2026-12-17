package com.socialhub.googlesheets.company;

import java.util.ArrayList;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class CompanySheetSubjectTest {
    private static CompanySheetRows.Row row(String subject, String topic) {
        var cells = new ArrayList<>(Collections.nCopies(25, ""));
        cells.set(1, subject);
        cells.set(2, "Caption");
        cells.set(5, topic);
        cells.set(6, "Đăng");
        cells.set(10, "Text");
        return CompanySheetRows.parse(2, cells);
    }

    @Test void capturesSubjectAndTopicSeparately() {
        var row = row(" Skincare ", " viral ");
        assertEquals(CompanySheetRows.Reason.ELIGIBLE, row.reason());
        assertEquals("Skincare", row.subject());
        assertEquals("viral", row.topic());
        assertEquals("Caption", row.content());
    }

    @Test void missingTopicKeepsSubjectAndExistingDedupIdentity() {
        var row = row("Skincare", "");
        assertEquals("Skincare", row.subject());
        assertEquals("", row.topic());
        assertEquals(row.fingerprint(), row("Other subject", "").fingerprint());
        assertNotEquals(row.fingerprint(), row("Skincare", "viral").fingerprint());
    }
}
