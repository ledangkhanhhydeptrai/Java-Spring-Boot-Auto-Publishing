package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveMediaPlan;
import java.util.*;
import java.util.stream.Collectors;

/** Shared deterministic rules. No provider calls or schedule allocation. */
public final class CompanySheetDraftRules {
    private CompanySheetDraftRules() {}
    public record Binding(int row, String fingerprint, boolean postExists) {}
    public enum Decision { READY, NOT_ELIGIBLE, ALREADY_IMPORTED, SOURCE_CHANGED, POST_REMOVED,
        DUPLICATE_SOURCE, DUPLICATE_CONTENT, NO_ACCOUNT, CELL_TOO_LARGE, UNSUPPORTED_GROUP_MEDIA, READY_HELD, IMPORTED_HELD }
    static boolean importAsHeld(boolean pool, String kind, String platform) {
        return pool && "OTHER_SOURCE_MEDIA".equals(kind) && "THREADS".equals(platform);
    }
    static Decision withHold(Decision decision, boolean crossSource, boolean previouslyHeld) {
        if(decision==Decision.READY && crossSource) return Decision.READY_HELD;
        if(decision==Decision.ALREADY_IMPORTED && previouslyHeld) return Decision.IMPORTED_HELD;
        return decision;
    }
    static boolean selected(Decision decision) {
        return decision==Decision.READY || decision==Decision.READY_HELD;
    }
    public static Decision decide(CompanySheetRows.Row row, Map<Integer, Binding> prior,
                                  Set<String> priorFingerprints, Set<String> seenContent,
                                  boolean workspaceHasContent, boolean accountAvailable) {
        return decide(row,prior,priorFingerprints,seenContent,workspaceHasContent,accountAvailable,false);
    }
    static Decision decide(CompanySheetRows.Row row, Map<Integer, Binding> prior,
                           Set<String> priorFingerprints, Set<String> seenContent,
                           boolean workspaceHasContent, boolean accountAvailable,boolean mediaAware) {
        if (row.reason() != CompanySheetRows.Reason.ELIGIBLE) return Decision.NOT_ELIGIBLE;
        Binding previous = prior.get(row.rowNumber());
        if (previous != null) {
            if (!previous.postExists()) return Decision.POST_REMOVED;
            return matchesFingerprint(row, previous.fingerprint(), mediaAware) ? Decision.ALREADY_IMPORTED : Decision.SOURCE_CHANGED;
        }
        String identity = bindingFingerprint(row, mediaAware);
        if (priorFingerprints.contains(identity)) return Decision.DUPLICATE_SOURCE;
        // A deliberately approved captionless row is a distinct publication intent.
        // Keep page-level dedup for the same row and all ordinary captioned posts.
        if (workspaceHasContent || !seenContent.add(reusableMediaOnly(row, mediaAware)
                ? identity : mediaAware ? contentMediaIdentity(row) : row.content())) return Decision.DUPLICATE_CONTENT;
        if (!accountAvailable) return Decision.NO_ACCOUNT;
        if (row.content().length() > 32767 || row.topic().length() > 255 || mediaCell(row).length() > 32767)
            return Decision.CELL_TOO_LARGE;
        return Decision.READY;
    }
    static boolean reusableMediaOnly(CompanySheetRows.Row row, boolean threads) {
        return threads && row.reason() == CompanySheetRows.Reason.ELIGIBLE
                && row.content().isBlank() && !row.media().isEmpty() && row.fingerprint() != null;
    }
    // The database has UNIQUE(source_id, fingerprint). Use row-scoped hashes for
    // new captionless Threads bindings, while leaving all historical hashes intact.
    static String bindingFingerprint(CompanySheetRows.Row row, boolean threads) {
        return reusableMediaOnly(row, threads)
                ? fingerprint(List.of("company-threads-media-row-v1", Integer.toString(row.rowNumber()), row.fingerprint()))
                : row.fingerprint();
    }
    static boolean matchesFingerprint(CompanySheetRows.Row row, String stored, boolean threads) {
        if (row.reason() != CompanySheetRows.Reason.ELIGIBLE || stored == null) return false;
        return stored.equals(row.fingerprint()) || stored.equals(bindingFingerprint(row, threads));
    }
    static boolean allowSameSourceMediaReuse(CompanySheetRows.Row row, boolean sameSource, Integer otherRow) {
        return sameSource && otherRow != null && otherRow >= 2 && otherRow != row.rowNumber()
                && reusableMediaOnly(row, true);
    }
    /** Same caption + same media identities remain duplicate except for explicitly approved captionless rows in the same Sheet. */
    static List<String> mediaIdentities(List<String> urls) {
        return urls.stream().map(url->{
            var source=DriveMediaPlan.parse(url);
            return source.id()==null?"url:"+source.url():"drive:"+source.id();
        }).distinct().sorted().toList();
    }
    static String contentMediaIdentity(CompanySheetRows.Row row) {
        var fields=new ArrayList<String>();fields.add(row.content());
        fields.addAll(mediaIdentities(row.media().stream().map(CompanySheetRows.Media::sourceUrl).toList()));
        return fingerprint(fields);
    }
    enum MediaEvidence { SAME_MEDIA, DIFFERENT_MEDIA, UNKNOWN_HISTORY }
    static MediaEvidence mediaEvidence(CompanySheetRows.Row row,boolean companyManaged,List<String> existingUrls) {
        if(!companyManaged || (existingUrls.isEmpty() && !row.media().isEmpty())) return MediaEvidence.UNKNOWN_HISTORY;
        try {
            return mediaIdentities(existingUrls).equals(mediaIdentities(row.media().stream().map(CompanySheetRows.Media::sourceUrl).toList()))
                    ? MediaEvidence.SAME_MEDIA : MediaEvidence.DIFFERENT_MEDIA;
        } catch(IllegalArgumentException unavailable) { return MediaEvidence.UNKNOWN_HISTORY; }
    }
    static boolean existingBlocks(CompanySheetRows.Row row,boolean companyManaged,List<String> existingUrls) {
        return mediaEvidence(row,companyManaged,existingUrls)!=MediaEvidence.DIFFERENT_MEDIA;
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
