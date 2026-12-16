package com.socialhub.googlesheets.company;

import java.util.*;
import java.time.Duration;

/** Last observed Sheet data for reporting only. Never consulted to permit or prevent publishing. */
final class SheetCompletionView {
    private SheetCompletionView() {}
    private record Key(UUID workspace, UUID source, int row) {}
    private record Observation(String identity, boolean needsTime, long seen) {}
    private static final long TTL = Duration.ofMinutes(10).toNanos();
    private static final Map<Key,Observation> observations = new LinkedHashMap<>();

    static synchronized void observe(UUID workspace, UUID source, int row, UUID post, String fingerprint,
                                    CompanySheetCompletedDraftRules.Decision result) {
        var key = new Key(workspace,source,row);
        observations.remove(key);
        if (result != CompanySheetCompletedDraftRules.Decision.SKIP &&
            result != CompanySheetCompletedDraftRules.Decision.INVALID_TIME) return;
        observations.put(key,new Observation(post+":"+fingerprint,
                result == CompanySheetCompletedDraftRules.Decision.INVALID_TIME,System.nanoTime()));
        if (observations.size()>50000) observations.remove(observations.keySet().iterator().next());
    }

    record Summary(int completed,List<Integer> timeReviewRows) {}
    static synchronized Summary summarize(UUID workspace,UUID source,String candidates) {
        if (candidates==null || candidates.isBlank()) return new Summary(0,List.of());
        int completed=0;
        var review=new ArrayList<Integer>();
        long now=System.nanoTime();
        for (String candidate:candidates.split(",")) {
            int at=candidate.indexOf(':');
            int row=Integer.parseInt(candidate.substring(0,at));
            var value=observations.get(new Key(workspace,source,row));
            if(value==null || now-value.seen()>=TTL || !value.identity().equals(candidate.substring(at+1))) continue;
            completed++;
            if(value.needsTime()) review.add(row);
        }
        return new Summary(completed,List.copyOf(review));
    }
}
