package com.socialhub.googlesheets.company;

import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetCompletedDraftRules.Decision.*;

public final class CompanySheetCompletedDraftSmoke {
    private static int cases;
    private static List<String> changed(List<String> original,int index,String value){
        var result=new ArrayList<>(original);result.set(index,value);return result;
    }
    private static void expect(CompanySheetCompletedDraftRules.Decision expected,
                               CompanySheetRows.Row original,List<String> live,
                               boolean unsafe,boolean timeReady,boolean formula){
        var actual=CompanySheetCompletedDraftRules.check(original.rowNumber(),original.fingerprint(),original.content(),live,unsafe,timeReady,formula);
        if(actual!=expected) throw new AssertionError("Expected "+expected+", got "+actual);
        cases++;
    }
    public static void main(String[] args){
        cases=0;
        var raw=new ArrayList<>(Collections.nCopies(25,""));
        raw.set(2,"Example caption");raw.set(3,"CTA");raw.set(5,"Topic");raw.set(6,"Đăng");
        raw.set(10,"Single Photo");raw.set(15,"https://drive.google.com/file/d/ExampleFileId123/view");
        var original=CompanySheetRows.parse(156,raw);
        if(original.reason()!=CompanySheetRows.Reason.ELIGIBLE) throw new AssertionError(original.reason());
        var live=new ArrayList<>(raw);
        live.set(6,"Hoàn thành");live.set(11,"https://www.threads.com/@example.user/post/Example-1\n");live.set(12,"15/12/2026 16:33:44");
        expect(SKIP,original,live,false,false,false);
        expect(SKIP,original,changed(live,12,"2026-12-15 16:33:44"),false,false,false);
        expect(SKIP,original,changed(live,12,"15 Dec 2026"),false,true,false);
        expect(SKIP,original,live,false,true,true);
        expect(SKIP,original,changed(live,8,"another-page-id"),false,false,false);
        expect(NOT_COMPLETED,original,raw,false,false,false);
        expect(NOT_COMPLETED,original,changed(live,6,"Chờ duyệt"),false,false,false);
        expect(INVALID_LINK,original,changed(live,11,""),false,false,false);
        expect(INVALID_LINK,original,changed(live,11,"https://threads.com.example.org/@example/post/abc"),false,false,false);
        expect(INVALID_LINK,original,changed(live,11,"https://www.threads.com/@example"),false,false,false);
        expect(INVALID_LINK,original,changed(live,11,"https://evil@threads.com/@example/post/abc"),false,false,false);
        expect(INVALID_TIME,original,changed(live,12,""),false,false,false);
        expect(INVALID_TIME,original,changed(live,12,"#REF!"),false,false,false);
        expect(INVALID_TIME,original,changed(live,12,"31/02/2026 10:00:00"),false,false,false);
        expect(INVALID_TIME,original,live,false,false,true);
        expect(UNSAFE_FORMULA,original,live,true,true,true);
        expect(IDENTITY_CHANGED,original,changed(live,2,"Different caption"),false,false,false);
        expect(IDENTITY_CHANGED,original,changed(live,3,"Different CTA"),false,false,false);
        expect(IDENTITY_CHANGED,original,changed(live,5,"Different topic"),false,false,false);
        expect(IDENTITY_CHANGED,original,changed(live,15,"https://drive.google.com/file/d/AnotherFileId123/view"),false,false,false);
        expect(IDENTITY_CHANGED,original,changed(live,10,"Video"),false,false,false);
        if(!"Hoàn thành".equals(live.get(6)) || !live.get(11).endsWith("\n") || !"15/12/2026 16:33:44".equals(live.get(12)))
            throw new AssertionError("Sheet snapshot mutated");
        if(CompanySheetCompletedDraftRules.check(156,"incorrect",original.content(),live,false,false,false)!=IDENTITY_CHANGED)
            throw new AssertionError("Wrong fingerprint accepted");
        cases++;
        if(CompanySheetCompletedDraftRules.check(156,original.fingerprint(),"incorrect",live,false,false,false)!=IDENTITY_CHANGED)
            throw new AssertionError("Wrong DB content accepted");
        cases++;
        System.out.println("COMPLETED DRAFT RULES PASS: "+cases+" cases");
    }
}
