package com.socialhub.googlesheets.company;
import java.time.OffsetDateTime;
import java.util.*;
public final class CompanySheetFormulaSmoke {
    private static final String URL="https://www.threads.com/@example/post/AbCdEf";
    private static final OffsetDateTime AT=OffsetDateTime.parse("2026-12-11T22:06:10+07:00");
    private static int checks;
    private static void eq(Object a,Object b){ checks++; if(!Objects.equals(a,b))throw new AssertionError("check "+checks+": "+a+" != "+b); }
    public static void main(String[] args){
        checks=0;
        var row=new ArrayList<>(Collections.nCopies(25,""));
        row.set(2,"Approved");row.set(6,"Đăng");row.set(10,"VIDEO");
        row.set(14,"https://res.cloudinary.com/demo/video/upload/test.mp4");
        var parsed=CompanySheetRows.parse(6,row);
        eq(CompanySheetRows.Reason.ELIGIBLE,parsed.reason());
        String fp=parsed.fingerprint();
        var plan=plan(fp,row,false);
        eq(CompanySheetReceiptRules.State.READY,plan.state());
        eq(Map.of("G6","Hoàn thành","L6",URL),plan.proposedCells());
        row.set(6,"Hoàn thành");row.set(11,URL);
        eq(CompanySheetReceiptRules.State.WAIT_FORMULA_TIME,plan(fp,row,false).state());
        eq(CompanySheetReceiptRules.State.WAIT_FORMULA_TIME,plan(fp,row,true).state());
        row.set(12,"11/12/2026 8:13:22");
        eq(CompanySheetReceiptRules.State.ALREADY_WRITTEN,plan(fp,row,true).state());
        eq(Map.of(),plan(fp,row,true).proposedCells());
        eq(CompanySheetReceiptRules.State.REVIEW_SOURCE,CompanySheetReceiptRules.plan(6,fp,row,"123",URL,AT).state());
        row.set(11,"https://www.threads.com/@example/post/Other");
        eq(CompanySheetReceiptRules.State.REVIEW_SOURCE,plan(fp,row,true).state());
        row.set(11,URL);row.set(2,"Changed");
        eq(CompanySheetReceiptRules.State.REVIEW_SOURCE,plan(fp,row,true).state());
        row.set(2,"Approved");row.set(11,"");
        eq(CompanySheetReceiptRules.State.REVIEW_SOURCE,plan(fp,row,true).state());
        row.set(6,"Đăng");row.set(12,"");
        eq("11/12/2026 22:06:10",CompanySheetReceiptRules.plan(6,fp,row,"123",URL,AT).proposedCells().get("M6"));
        eq(CompanySheetReceiptRules.State.REVIEW_RECEIPT,CompanySheetReceiptRules.planFormulaTime("THREADS",6,fp,row,"123","https://example.org",AT,null,false).state());
        System.out.println("FORMULA RECEIPT SMOKE PASS: "+checks);
    }
    private static CompanySheetReceiptRules.Result plan(String fp,List<String> row,boolean ready){
        return CompanySheetReceiptRules.planFormulaTime("THREADS",6,fp,row,"123",URL,AT,null,ready);
    }
}
