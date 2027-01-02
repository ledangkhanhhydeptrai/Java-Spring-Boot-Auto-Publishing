package com.socialhub.googlesheets.company;

import java.util.*;

/** Pure ordered slice result. A row is ready only after all its attachments pass. */
record CompanySheetMediaBatch(Set<Integer> readyRows, int invalidRows, Integer resumeRow, boolean uploadRetry, int localVideoDeferredRows, Integer durationBlockedRow, String imageWaitState) {
    static final class Builder {
        private final List<Integer> rows;
        private final Set<Integer> ready=new LinkedHashSet<>();
        private int visited,invalid,localDeferred;
        Builder(List<Integer> rows) {
            this.rows=List.copyOf(rows);
            for(int i=1;i<rows.size();i++) if(rows.get(i)<=rows.get(i-1))
                throw new IllegalArgumentException("Rows must be strictly ordered");
        }
        boolean hasVisited() { return visited>0; }
        private void requireNext(int row) {
            if(visited>=rows.size() || rows.get(visited)!=row) throw new IllegalStateException("Unexpected media row");
        }
        void ready(int row) {requireNext(row);ready.add(row);visited++;}
        void invalid(int row) {requireNext(row);invalid++;visited++;}
        // Keep unbound, revisit on the next full cycle. Not a publish eligibility signal.
        void deferLocalVideo(int row) {requireNext(row);localDeferred++;visited++;}
        CompanySheetMediaBatch yieldBefore(int row) {
            requireNext(row);
            return new CompanySheetMediaBatch(Set.copyOf(ready),invalid,row,false,localDeferred,null,null);
        }
        CompanySheetMediaBatch retryBefore(int row) {
            requireNext(row);
            return new CompanySheetMediaBatch(Set.copyOf(ready),invalid,row,true,localDeferred,null,null);
        }
        CompanySheetMediaBatch uploadFailed(int row) {
            requireNext(row);
            // Do not retry a failing upload immediately. Proceed to the next row/page,
            // then the ordinary full-cycle cursor returns to this unbound row.
            Integer next=visited+1<rows.size()?rows.get(visited+1):null;
            return new CompanySheetMediaBatch(Set.copyOf(ready),invalid,next,true,localDeferred,null,null);
        }
        CompanySheetMediaBatch durationBlocked(int row) {
            requireNext(row);
            // Stop before this approved row; commit only previously verified rows.
            return new CompanySheetMediaBatch(Set.copyOf(ready),invalid+1,row,false,localDeferred,row,null);
        }
        CompanySheetMediaBatch imageBlocked(int row,String state) {
            requireNext(row);
            if(!CompanySheetDiscoveryRules.imageHold(state))throw new IllegalArgumentException("Invalid image wait");
            return new CompanySheetMediaBatch(Set.copyOf(ready),invalid,row,false,localDeferred,null,state);
        }
        CompanySheetMediaBatch complete() {
            if(visited!=rows.size()) throw new IllegalStateException("Unverified rows remain");
            return new CompanySheetMediaBatch(Set.copyOf(ready),invalid,null,false,localDeferred,null,null);
        }
    }
}
