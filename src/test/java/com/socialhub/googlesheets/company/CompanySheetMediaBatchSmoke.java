package com.socialhub.googlesheets.company;

import java.util.*;

public final class CompanySheetMediaBatchSmoke {
    private static void check(boolean ok) {if(!ok) throw new AssertionError();}
    public static void main(String[] args) {
        var b=new CompanySheetMediaBatch.Builder(List.of(2,4,6,8));
        b.ready(2); b.invalid(4);
        var budget=b.yieldBefore(6);
        check(budget.readyRows().equals(Set.of(2)) && budget.invalidRows()==1 && budget.resumeRow()==6 && !budget.uploadRetry());
        var failure=b.uploadFailed(6);
        check(failure.readyRows().equals(Set.of(2)) && failure.resumeRow()==8 && failure.uploadRetry());
        var tail=new CompanySheetMediaBatch.Builder(List.of(8));
        check(tail.uploadFailed(8).resumeRow()==null);
        var next=new CompanySheetMediaBatch.Builder(List.of(6,8));
        next.ready(6);next.ready(8);
        check(next.complete().readyRows().equals(Set.of(6,8)));
        var first=new CompanySheetMediaBatch.Builder(List.of(28,29));
        check(first.uploadFailed(28).readyRows().isEmpty() && first.uploadFailed(28).resumeRow()==29);
        var many=new CompanySheetMediaBatch.Builder(java.util.stream.IntStream.range(2,1002).boxed().toList());
        for(int i=2;i<1002;i++) many.ready(i);
        check(many.complete().readyRows().size()==1000);
        // Simulate the cursor over 1,000 rows with five-row slices and one failed
        // upload; no completed row is lost and the unbound failed row is revisited.
        var imported=new HashSet<Integer>();
        int cursor=2;
        while(cursor<1002) {
            var rows=java.util.stream.IntStream.range(cursor,1002).boxed().toList();
            var slice=new CompanySheetMediaBatch.Builder(rows);
            int row=cursor;
            while(row<1002 && row<cursor+5 && row!=28) {slice.ready(row);row++;}
            var view=row==28?slice.uploadFailed(row):row<1002?slice.yieldBefore(row):slice.complete();
            for(int id:view.readyRows()) check(imported.add(id));
            cursor=view.resumeRow()==null?1002:view.resumeRow();
        }
        check(imported.size()==999 && !imported.contains(28));
        var retry=new CompanySheetMediaBatch.Builder(List.of(28));retry.ready(28);
        check(imported.addAll(retry.complete().readyRows()) && imported.size()==1000);
        try {new CompanySheetMediaBatch.Builder(List.of(1,1));throw new AssertionError();} catch(IllegalArgumentException expected){}
        try {new CompanySheetMediaBatch.Builder(List.of(2)).complete();throw new AssertionError();} catch(IllegalStateException expected){}
        System.out.println("INCREMENTAL MEDIA BATCH SMOKE PASS");
    }
}
