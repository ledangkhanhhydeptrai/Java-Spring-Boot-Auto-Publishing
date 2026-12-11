package com.socialhub.googlesheets.company;
import java.time.OffsetDateTime;
import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetReceiptRules.State.*;

public final class CompanySheetReceiptRulesSmoke {
    private static int passed=0;
    private static final String URL="https://www.threads.com/@demo/post/ABC123";
    private static final OffsetDateTime AT=OffsetDateTime.parse("2026-12-10T08:00:05Z");
    private static final String TIME="10/12/2026 15:00:05";
    private static void check(boolean ok){if(!ok)throw new AssertionError("Check "+(passed+1));passed++;}
    private static List<String> row(){
        List<String> r=new ArrayList<>(Collections.nCopies(25,""));
        r.set(2,"Content");r.set(6,"Đăng");r.set(10,"Single Photo");
        r.set(15,"https://res.cloudinary.com/demo/image/upload/sample.jpg");return r;
    }
    private static List<String> edit(List<String> r,int i,String v){var c=new ArrayList<>(r);c.set(i,v);return c;}
    private static CompanySheetReceiptRules.Result plan(List<String> r,String hash){
        return CompanySheetReceiptRules.plan(2,hash,r,"123",URL,AT);
    }
    public static void main(String[] args){
        var r=row();var parsed=CompanySheetRows.parse(2,r);
        check(parsed.reason()==CompanySheetRows.Reason.ELIGIBLE);
        String hash=parsed.fingerprint();
        var p=plan(r,hash);
        check(p.state()==READY);
        check(p.proposedCells().equals(Map.of("G2","Hoàn thành","L2",URL,"M2",TIME)));
        check(r.get(6).equals("Đăng")&&r.get(11).isEmpty());
        var done=edit(edit(edit(r,6,"Hoàn thành"),11,URL),12,TIME);
        check(plan(done,hash).state()==ALREADY_WRITTEN);
        check(plan(edit(r,2,"changed"),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,3,"changed CTA"),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,15,"https://res.cloudinary.com/demo/image/upload/other.jpg"),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,6,""),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,11,"https://www.threads.com/@other/post/OTHER"),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,12,"10/12/2026 14:00:00"),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,6,"Hoàn thành"),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,12,TIME),hash).state()==REVIEW_SOURCE);
        check(plan(edit(r,11,URL),hash).proposedCells().equals(Map.of("G2","Hoàn thành","M2",TIME)));
        check(plan(edit(edit(r,6,"Hoàn thành"),11,URL),hash).proposedCells().equals(Map.of("M2",TIME)));
        check(plan(edit(r,8,"ignored"),hash).state()==READY);
        check(CompanySheetReceiptRules.plan(2,hash,r,"","https://www.threads.com/@demo/post/ABC",AT).state()==REVIEW_RECEIPT);
        check(CompanySheetReceiptRules.plan(2,hash,r,"123","https://threads.com.evil.test/@demo/post/ABC",AT).state()==REVIEW_RECEIPT);
        check(CompanySheetReceiptRules.plan(2,hash,r,"123",URL,null).state()==REVIEW_RECEIPT);
        check(CompanySheetReceiptRules.plan(1,hash,r,"123",URL,AT).state()==REVIEW_SOURCE);
        var high=CompanySheetReceiptRules.plan(25002,CompanySheetRows.parse(25002,r).fingerprint(),r,"123",URL,AT);
        check(high.state()==READY);
        check(high.proposedCells().equals(Map.of("G25002","Hoàn thành","L25002",URL,"M25002",TIME)));
        System.out.println("CompanySheetReceiptRules: "+passed+" checks PASS");
    }
}
