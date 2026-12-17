package com.socialhub.googlesheets.company;

import java.util.*;

public final class CompanySheetApprovalSnapshotSmoke {
    private static void check(boolean ok) { if(!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        UUID w=UUID.randomUUID(),s=UUID.randomUUID();
        check(CompanySheetApprovalSnapshot.summarize(w,s,new Object[0])==null);
        check(CompanySheetApprovalSnapshot.reserveRefresh(w,s));
        check(!CompanySheetApprovalSnapshot.reserveRefresh(w,s));
        var rows=new ArrayList<List<String>>();
        rows.add(List.of("Duyệt Đăng"));
        rows.add(List.of("Đăng"));             // 2
        rows.add(List.of("Hoàn thành"));       // 3
        rows.add(List.of("Chờ duyệt"));       // 4
        rows.add(List.of());                    // 5
        rows.add(List.of("Đăng"));             // 6
        while(rows.size()<20000) rows.add(List.of());
        rows.add(List.of("Đăng"));             // 20001
        CompanySheetApprovalSnapshot.observe(w,s,rows);
        var a=CompanySheetApprovalSnapshot.summarize(w,s,new Object[]{2,3,999,2});
        check(a.approved()==3 && a.completed()==1 && a.notImported()==2 && !a.stale());
        check(!CompanySheetApprovalSnapshot.reserveRefresh(w,s));
        check(CompanySheetApprovalSnapshot.summarize(UUID.randomUUID(),s,new Object[0])==null);
        check(CompanySheetApprovalSnapshot.summarize(w,UUID.randomUUID(),new Object[0])==null);
        try{
            CompanySheetApprovalSnapshot.observe(w,s,List.of(List.of("wrong")));
            throw new AssertionError("wrong header accepted");
        }catch(IllegalArgumentException expected){}
        check(CompanySheetApprovalSnapshot.summarize(w,s,new Object[]{6,20001}).notImported()==1);
        CompanySheetApprovalSnapshot.observe(w,s,List.of(List.of("Duyệt Đăng")));
        check(CompanySheetApprovalSnapshot.summarize(w,s,new Object[0]).approved()==0);
        System.out.println("COMPANY SHEET APPROVAL SNAPSHOT PASS");
    }
}
