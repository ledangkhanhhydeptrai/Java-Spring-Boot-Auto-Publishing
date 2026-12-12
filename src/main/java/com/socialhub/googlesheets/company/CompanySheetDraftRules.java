package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveMediaPlan;
import java.util.*;
import java.util.stream.Collectors;

/** Shared deterministic rules. No provider calls or schedule allocation. */
public final class CompanySheetDraftRules {
    private CompanySheetDraftRules() {}
    public record Binding(int row, String fingerprint, boolean postExists) {}
    public enum Decision { READY, NOT_ELIGIBLE, ALREADY_IMPORTED, SOURCE_CHANGED, POST_REMOVED,
        DUPLICATE_SOURCE, DUPLICATE_CONTENT, NO_ACCOUNT, CELL_TOO_LARGE, UNSUPPORTED_GROUP_MEDIA }
    public static Decision decide(CompanySheetRows.Row row, Map<Integer, Binding> prior,
                                  Set<String> priorFingerprints, Set<String> seenContent,
                                  boolean workspaceHasContent, boolean accountAvailable) {
        if (row.reason() != CompanySheetRows.Reason.ELIGIBLE) return Decision.NOT_ELIGIBLE;
        Binding previous = prior.get(row.rowNumber());
        if (previous != null) {
            if (!previous.postExists()) return Decision.POST_REMOVED;
            return previous.fingerprint().equals(row.fingerprint()) ? Decision.ALREADY_IMPORTED : Decision.SOURCE_CHANGED;
        }
        if (priorFingerprints.contains(row.fingerprint())) return Decision.DUPLICATE_SOURCE;
        if (workspaceHasContent || !seenContent.add(row.content())) return Decision.DUPLICATE_CONTENT;
        if (!accountAvailable) return Decision.NO_ACCOUNT;
        if (row.content().length() > 32767 || row.topic().length() > 255 || mediaCell(row).length() > 32767)
            return Decision.CELL_TOO_LARGE;
        return Decision.READY;
    }
    /** Group transport supports text, ordinary video and images, not a distinct Reel operation. */
    static boolean supportedGroupMedia(CompanySheetRows.Row row) {
        return row.reason()==CompanySheetRows.Reason.ELIGIBLE &&
                Set.of("TEXT","IMAGE","CAROUSEL","VIDEO").contains(row.mediaType());
    }
    static String mediaCell(CompanySheetRows.Row row) {
        return row.media().stream().map(CompanySheetRows.Media::sourceUrl).collect(Collectors.joining("\n"));
    }
    static String explicitType(CompanySheetRows.Row row) {
        return "CAROUSEL".equals(row.mediaType()) ? "IMAGE" : row.mediaType();
    }
    static List<String> expectedTypes(CompanySheetRows.Row row) {
        return row.media().stream().map(m -> "REEL".equals(row.mediaType()) ? "REEL" : m.expectedType()).toList();
    }
    /** The only permitted empty media snapshot is an explicitly approved Text row. */
    static boolean matchesStoredMedia(CompanySheetRows.Row row, List<String> sources, List<String> types) {
        return row.reason() == CompanySheetRows.Reason.ELIGIBLE
                && sources.isEmpty() == "TEXT".equals(row.mediaType())
                && sources.equals(row.media().stream().map(CompanySheetRows.Media::sourceUrl).toList())
                && types.equals(expectedTypes(row));
    }
    static String fingerprint(List<String> fields) {
        StringBuilder b = new StringBuilder();
        for (String f : fields) b.append(f.length()).append(':').append(f);
        return DriveMediaPlan.sha256(b.toString());
    }
    static String workbookTab(UUID source) { return "CS_" + source.toString().replace("-", "").substring(0,28); }
}
