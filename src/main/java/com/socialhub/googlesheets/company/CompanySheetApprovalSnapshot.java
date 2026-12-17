package com.socialhub.googlesheets.company;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;

/** Bounded, process-local read-only statistics. Never consulted for publishing decisions. */
public final class CompanySheetApprovalSnapshot {
    private CompanySheetApprovalSnapshot() {}
    private static final long REFRESH_NANOS=Duration.ofMinutes(5).toNanos();
    private static final long STALE_NANOS=Duration.ofMinutes(10).toNanos();
    private static final int MAX_SOURCES=256;
    private record Key(UUID workspace,UUID source) {}
    private record Observation(BitSet approved,int completed,OffsetDateTime observedAt,long seen) {}
    private record Entry(long attempted,Observation observation) {}
    private static final Map<Key,Entry> cache=new LinkedHashMap<>(16,0.75f,true);
    public record Summary(int approved,int completed,int notImported,OffsetDateTime observedAt,boolean stale) {}

    private static void put(Key key,Entry entry) {
        cache.put(key,entry);
        while(cache.size()>MAX_SOURCES) cache.remove(cache.keySet().iterator().next());
    }
    /** Throttle extra reads, including failures. Ordinary discovery's own read is unchanged. */
    static synchronized boolean reserveRefresh(UUID workspace,UUID source) {
        Key key=new Key(workspace,source);
        long now=System.nanoTime();
        Entry previous=cache.get(key);
        if(previous!=null && now-previous.attempted()<REFRESH_NANOS) return false;
        put(key,new Entry(now,previous==null?null:previous.observation()));
        return true;
    }
    static void observe(UUID workspace,UUID source,List<List<String>> rows) {
        // Validate the exact G header via the existing discovery rules.
        CompanySheetDiscoveryRules.nextApprovedRow(rows,2);
        BitSet approved=new BitSet();
        int completed=0;
        for(int i=1;i<rows.size();i++){
            var cells=rows.get(i);
            if(cells.isEmpty()) continue;
            var state=CompanySheetApprovalRules.status(cells.getFirst());
            if(state==CompanySheetApprovalRules.Status.APPROVED) approved.set(i+1);
            else if(state==CompanySheetApprovalRules.Status.COMPLETED) completed++;
        }
        long now=System.nanoTime();
        Observation observed=new Observation(approved,completed,OffsetDateTime.now(),now);
        synchronized(CompanySheetApprovalSnapshot.class) {
            put(new Key(workspace,source),new Entry(now,observed));
        }
    }
    /** Count exact row intersections, not approved minus total historical imports. */
    static synchronized Summary summarize(UUID workspace,UUID source,Object[] importedRows) {
        Entry entry=cache.get(new Key(workspace,source));
        if(entry==null || entry.observation()==null) return null;
        Observation snapshot=entry.observation();
        BitSet missing=(BitSet)snapshot.approved().clone();
        for(Object row:importedRows) {
            if(row instanceof Number n && n.intValue()>=2) missing.clear(n.intValue());
        }
        return new Summary(snapshot.approved().cardinality(),snapshot.completed(),missing.cardinality(),
                snapshot.observedAt(),System.nanoTime()-snapshot.seen()>=STALE_NANOS);
    }
}
