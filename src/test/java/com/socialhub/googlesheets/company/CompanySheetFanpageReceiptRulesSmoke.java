package com.socialhub.googlesheets.company;

import java.time.OffsetDateTime;
import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetReceiptRules.State.*;

public final class CompanySheetFanpageReceiptRulesSmoke {
    private static final OffsetDateTime AT=OffsetDateTime.parse("2026-12-11T04:00:05Z");
    private static final String ID="123_456";
    private static final String LINK="https://www.facebook.com/123_456";
    private static int checks=0;
    private static void check(boolean ok){if(!ok)throw new AssertionError("Check "+(checks+1));checks++;}
    private static List<String> row(){var r=new ArrayList<>(Collections.nCopies(25,""));r.set(2,"Fanpage content");r.set(6,"Đăng");r.set(10,"Single Photo");r.set(15,"https://res.cloudinary.com/demo/image/upload/sample.jpg");return r;}
    private static List<String> edit(List<String> r,int i,String v){var copy=new ArrayList<>(r);copy.set(i,v);return copy;}
    public static void main(String[] args){
        for(String url:List.of(LINK,"https://www.facebook.com/photo.php?fbid=456","https://www.facebook.com/reel/456","https://www.facebook.com/watch/?v=456","https://www.facebook.com/example/posts/pfbidABC","https://www.facebook.com/example/videos/456","https://www.facebook.com/permalink.php?story_fbid=456&id=123"))
            check(CompanySheetReceiptRules.validReceipt("FACEBOOK_PAGE",ID,url,AT));
        check(CompanySheetReceiptRules.validReceipt("FACEBOOK_PAGE","456","https://www.facebook.com/456",AT));
        for(String url:List.of("https://www.facebook.com/","https://www.facebook.com/example","https://www.facebook.com/999","https://facebook.com.evil.test/123_456","https://www.facebook.com@evil.test/123_456","http://www.facebook.com/123_456","https://www.facebook.com:444/123_456","https://www.facebook.com/l.php?u=123_456","https://www.threads.com/@demo/post/ABC","https://www.facebook.com/123_456#fragment"))
            check(!CompanySheetReceiptRules.validReceipt("FACEBOOK_PAGE",ID,url,AT));
        check(!CompanySheetReceiptRules.validReceipt("THREADS",ID,LINK,AT));
        check(!CompanySheetReceiptRules.validReceipt("FACEBOOK_PAGE","",LINK,AT));
        check(!CompanySheetReceiptRules.validReceipt("FACEBOOK_PAGE",ID,LINK,null));
        var row=row();String hash=CompanySheetRows.parse(2,row).fingerprint();
        var plan=CompanySheetReceiptRules.plan("FACEBOOK_PAGE",2,hash,row,ID,LINK,AT);
        check(plan.state()==READY);
        check(plan.proposedCells().equals(Map.of("G2","Hoàn thành","L2",LINK,"M2","11/12/2026 11:00:05")));
        var done=edit(edit(edit(row,6,"Hoàn thành"),11,LINK),12,"11/12/2026 11:00:05");
        check(CompanySheetReceiptRules.plan("FACEBOOK_PAGE",2,hash,done,ID,LINK,AT).state()==ALREADY_WRITTEN);
        check(CompanySheetReceiptRules.plan("FACEBOOK_PAGE",2,hash,edit(row,2,"changed"),ID,LINK,AT).state()==REVIEW_SOURCE);
        check(CompanySheetReceiptRules.plan("FACEBOOK_PAGE",2,hash,edit(row,11,"https://www.facebook.com/123_999"),ID,LINK,AT).state()==REVIEW_SOURCE);
        check(CompanySheetReceiptRules.plan("THREADS",2,hash,row,ID,LINK,AT).state()==REVIEW_RECEIPT);
        System.out.println("CompanySheetFanpageReceiptRules: "+checks+" checks PASS");
    }
}
