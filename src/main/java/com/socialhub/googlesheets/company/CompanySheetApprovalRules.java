package com.socialhub.googlesheets.company;

import java.text.Normalizer;
import java.util.*;

/** Sheet approval belongs to the employee; only confirmed outcomes may be written back. */
final class CompanySheetApprovalRules {
    private CompanySheetApprovalRules() {}
    enum Status { APPROVED, WAITING, COMPLETED, FAILED, UNKNOWN }
    enum FailurePlan { WRITE, ALREADY_WRITTEN, HOLD }
    static final String FAILURE_LABEL = "Lỗi đăng tải";
    static Status status(String value) {
        return switch (Normalizer.normalize(Objects.toString(value, "").strip(), Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")) {
            case "đăng" -> Status.APPROVED;
            case "chờ duyệt" -> Status.WAITING;
            case "hoàn thành" -> Status.COMPLETED;
            case "lỗi đăng tải" -> Status.FAILED;
            default -> Status.UNKNOWN;
        };
    }
    /** Caller must independently prove a definitive failure in the database. */
    static FailurePlan failurePlan(int row, String fingerprint, List<String> cells, boolean unsafeFormula) {
        if (row < 2 || fingerprint == null || cells == null || unsafeFormula) return FailurePlan.HOLD;
        List<String> copy = new ArrayList<>(cells);
        while (copy.size() < 25) copy.add("");
        Status current = status(copy.get(6));
        if ((current != Status.APPROVED && current != Status.FAILED)
                || !Objects.toString(copy.get(11), "").isBlank()
                || !Objects.toString(copy.get(12), "").isBlank()) return FailurePlan.HOLD;
        copy.set(6, "Đăng");
        var parsed = CompanySheetRows.parse(row, copy,true);
        if (parsed.reason() != CompanySheetRows.Reason.ELIGIBLE || !CompanySheetDraftRules.matchesFingerprint(parsed,fingerprint,true))
            return FailurePlan.HOLD;
        return current == Status.FAILED ? FailurePlan.ALREADY_WRITTEN : FailurePlan.WRITE;
    }
}
