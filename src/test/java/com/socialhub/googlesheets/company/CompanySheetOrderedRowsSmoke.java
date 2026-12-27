package com.socialhub.googlesheets.company;

import java.util.*;

public final class CompanySheetOrderedRowsSmoke {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }
    private static void invalid(Runnable test) {
        try {test.run();throw new AssertionError("Invalid prefix was accepted");}
        catch(IllegalArgumentException expected) { /* fail closed */ }
    }
    public static void main(String[] args) {
        List<List<String>> prefix=List.of(
                List.of("Duyệt Đăng"),                     // header
                List.of("Hoàn thành"),                     // row 2
                List.of("Chờ duyệt"),                      // row 3
                List.of("Đăng","","","","","existing"),   // row 4 already has L
                List.of("Đăng","","","","","","time"),     // row 5 has M; never republish
                List.of("Lỗi đăng tải"),                   // row 6
                List.of("  ĐĂNG  "),                       // row 7 first unfinished approval
                List.of(),                                // row 8 sparse
                List.of("Đăng"),                           // row 9 already bound below
                List.of("Đăng"));                          // row 10 newly approved
        check(Objects.equals(7,CompanySheetOrderedRows.earlierUnboundApproval(prefix,11,Set.of(9))),"First unbound approved row");
        check(Objects.equals(10,CompanySheetOrderedRows.earlierUnboundApproval(prefix,11,Set.of(7,9))),"Skip already-known bindings only");
        check(CompanySheetOrderedRows.earlierUnboundApproval(prefix,11,Set.of(7,9,10))==null,"All earlier approved rows accounted for");
        check(CompanySheetOrderedRows.earlierUnboundApproval(List.of(List.of("Duyệt Đăng")),1000,Set.of())==null,"Trailing blank rows");
        check(Objects.equals(2,CompanySheetOrderedRows.earlierUnboundApproval(
                List.of(List.of("Duyệt Đăng"),List.of("Đăng")),3,Set.of())),"New approval above existing high-row draft");
        check(Objects.equals(2,CompanySheetOrderedRows.earlierUnboundApproval(
                List.of(List.of("Duyệt Đăng"),List.of("Đăng")),3,Set.of(3))),"Concurrent new binding not in initial selection snapshot");
        invalid(()->CompanySheetOrderedRows.earlierUnboundApproval(List.of(),3,Set.of()));
        invalid(()->CompanySheetOrderedRows.earlierUnboundApproval(List.of(List.of("Wrong header")),3,Set.of()));
        invalid(()->CompanySheetOrderedRows.earlierUnboundApproval(prefix,10,Set.of()));
        // Media retry never discards the ready prefix or advances over the failed row.
        var builder=new CompanySheetMediaBatch.Builder(List.of(2,4,6));
        builder.ready(2);
        var retry=builder.retryBefore(4);
        check(retry.readyRows().equals(Set.of(2)) && retry.resumeRow()==4 && retry.uploadRetry(),"Retry same failing row");
        var tail=new CompanySheetMediaBatch.Builder(List.of(1001)).retryBefore(1001);
        check(tail.resumeRow()==1001 && tail.readyRows().isEmpty(),"Last sheet row cannot be lost");
        var next=new CompanySheetMediaBatch.Builder(List.of(4,6));
        next.ready(4);next.ready(6);
        check(next.complete().readyRows().equals(Set.of(4,6)),"Retry recovery");
        System.out.println("ORDERED SHEET PREFIX AND MEDIA RETRY SMOKE PASS");
    }
}
