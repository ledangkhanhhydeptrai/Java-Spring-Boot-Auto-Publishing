package com.socialhub.googlesheets.company;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.*;

/** Sheet completion is a reason NOT to publish a draft, not a provider receipt. */
final class CompanySheetCompletedDraftRules {
    private CompanySheetCompletedDraftRules() {}
    private static final Set<String> THREADS_HOSTS = Set.of("threads.com", "www.threads.com", "threads.net", "www.threads.net");
    private static final List<DateTimeFormatter> TIMES = List.of(
            DateTimeFormatter.ofPattern("d/M/uuuu H:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu-M-d H:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));

    enum Decision { SKIP, INVALID_INPUT, UNSAFE_FORMULA, NOT_COMPLETED, INVALID_LINK, INVALID_TIME, IDENTITY_CHANGED }

    /**
     * Eligibility to publish and proof of a receipt are distinct. This is only
     * a read-only selection rule for an unclaimed Threads DRAFT. A non-eligible
     * row can be revisited next cycle, but must not block the next eligible row.
     * Never use this to mark a receipt written or to resume an existing job.
     */
    static boolean skipWithoutPublishing(CompanySheetRows.Reason reason) {
        return switch (reason) {
            case COMPLETED, EXISTING_LINK, NOT_APPROVED, EXISTING_PUBLISH_TIME -> true;
            default -> false;
        };
    }

    static Decision check(int row, String fingerprint, String content, List<String> cells,
                        boolean unsafeFormula, boolean numericTimeReady, boolean formulaTime) {
        if (row < 2 || fingerprint == null || content == null || cells == null || cells.size() < 13)
            return Decision.INVALID_INPUT;
        if (unsafeFormula) return Decision.UNSAFE_FORMULA;
        if (CompanySheetApprovalRules.status(cells.get(6)) != CompanySheetApprovalRules.Status.COMPLETED)
            return Decision.NOT_COMPLETED;
        if (!threadsPermalink(Objects.toString(cells.get(11), "").strip())) return Decision.INVALID_LINK;
        String time = Objects.toString(cells.get(12), "").strip();
        boolean badTime = time.isBlank() || (!numericTimeReady && (formulaTime || !literalTime(time)));
        // Reconstruct only the original content identity in memory. Never write G/L/M.
        var copy = new ArrayList<>(cells);
        copy.set(6, "Đăng"); copy.set(11, ""); copy.set(12, "");
        var parsed = CompanySheetRows.parse(row, copy,true);
        return parsed.reason() == CompanySheetRows.Reason.ELIGIBLE
                && CompanySheetDraftRules.matchesFingerprint(parsed,fingerprint,true) && content.equals(parsed.content())
                ? (badTime ? Decision.INVALID_TIME : Decision.SKIP) : Decision.IDENTITY_CHANGED;
    }

    static boolean threadsPermalink(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && THREADS_HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT))
                    && uri.getUserInfo() == null && uri.getPort() == -1 && uri.getRawFragment() == null
                    && uri.getRawPath() != null
                    && uri.getRawPath().matches("/@[A-Za-z0-9._]+/post/[A-Za-z0-9_-]+/?");
        } catch (IllegalArgumentException ex) { return false; }
    }

    private static boolean literalTime(String value) {
        for (var format : TIMES) {
            try { LocalDateTime.parse(value, format); return true; }
            catch (DateTimeParseException ignored) { /* try the next exact format */ }
        }
        return false;
    }
}
