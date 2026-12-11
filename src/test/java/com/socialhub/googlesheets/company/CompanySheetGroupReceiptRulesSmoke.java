package com.socialhub.googlesheets.company;
import java.time.OffsetDateTime;
import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetReceiptRules.State.*;
public final class CompanySheetGroupReceiptRulesSmoke {
    private static final OffsetDateTime AT=OffsetDateTime.parse("2026-12-11T04:00:05Z");
    private static final String GROUP="12345",LINK="https://www.facebook.com/groups/12345/posts/45678";
    private static int checks;
    private static void check(boolean ok){if(!ok)throw new AssertionError("Check "+(checks+1));checks++;}
    private static List<String> edit(List<String> row,int i,String value){var copy=new ArrayList<>(row);copy.set(i,value);return copy;}
    public static void main(String[] args){
        var row=new ArrayList<>(Collections.nCopies(25,""));row.set(2,"Group content");row.set(6,"Đăng");row.set(10,"Single Photo");row.set(15,"https://res.cloudinary.com/demo/image/upload/sample.jpg");
        String hash=CompanySheetRows.parse(2,row).fingerprint();
        var plan=CompanySheetReceiptRules.planGroup(2,hash,row,GROUP,LINK,AT);
        check(plan.state()==READY);
        check(plan.proposedCells().equals(Map.of("G2","Hoàn thành","L2",LINK,"M2","11/12/2026 11:00:05")));
        for(String url:List.of("https://www.facebook.com/groups/999/posts/45678","https://facebook.com.evil.test/groups/12345/posts/45678","http://www.facebook.com/groups/12345/posts/45678","https://www.facebook.com/groups/12345","https://www.facebook.com/groups/12345/posts/45678?x=y","https://www.facebook.com/groups/12345/posts/45678#x","https://www.facebook.com/123_456","https://www.threads.com/@demo/post/abc"))
            check(CompanySheetReceiptRules.planGroup(2,hash,row,GROUP,url,AT).state()==REVIEW_RECEIPT);
        check(CompanySheetReceiptRules.planGroup(2,hash,row,"",LINK,AT).state()==REVIEW_RECEIPT);
        check(CompanySheetReceiptRules.planGroup(2,hash,row,GROUP,LINK,null).state()==REVIEW_RECEIPT);
        var done=edit(edit(edit(row,6,"Hoàn thành"),11,LINK),12,"11/12/2026 11:00:05");
        check(CompanySheetReceiptRules.planGroup(2,hash,done,GROUP,LINK,AT).state()==ALREADY_WRITTEN);
        check(CompanySheetReceiptRules.planGroup(2,hash,edit(row,2,"changed"),GROUP,LINK,AT).state()==REVIEW_SOURCE);
        check(CompanySheetReceiptRules.planGroup(2,hash,edit(row,6,"Chưa duyệt"),GROUP,LINK,AT).state()==REVIEW_SOURCE);
        check(CompanySheetReceiptRules.planGroup(2,hash,edit(row,11,"https://www.facebook.com/groups/12345/posts/999"),GROUP,LINK,AT).state()==REVIEW_SOURCE);
        check(CompanySheetReceiptRules.planGroup(2,hash,edit(row,12,"11/12/2026 11:00:00"),GROUP,LINK,AT).state()==REVIEW_SOURCE);
        check(CompanySheetReceiptRules.planGroup(2,hash,edit(row,11,LINK),GROUP,LINK,AT).state()==READY);
        check(CompanySheetReceiptRules.planGroup(2,hash,edit(row,6,"Hoàn thành"),GROUP,LINK,AT).state()==REVIEW_SOURCE);
        System.out.println("CompanySheetGroupReceiptRules: "+checks+" checks PASS");
    }
}
