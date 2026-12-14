package com.socialhub.googlesheets.company;

import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetDraftRules.MediaEvidence.*;

public final class CompanySheetDuplicateEvidenceSmoke {
    public static void main(String[] args) {
        var cells=new ArrayList<>(Collections.nCopies(25,""));
        cells.set(2,"Authorized test caption"); cells.set(6,"Đăng"); cells.set(10,"Single Photo");
        String a="https://drive.google.com/file/d/testImageId001/view";
        String alias="https://drive.google.com/open?id=testImageId001";
        String b="https://drive.google.com/file/d/testImageId002/view";
        cells.set(15,a);
        var row=CompanySheetRows.parse(2,cells);
        if(row.reason()!=CompanySheetRows.Reason.ELIGIBLE) throw new AssertionError("row invalid");
        check(row,true,List.of(a),SAME_MEDIA);
        check(row,true,List.of(alias),SAME_MEDIA);
        check(row,true,List.of(b),DIFFERENT_MEDIA);
        check(row,false,List.of(a),UNKNOWN_HISTORY);
        check(row,false,List.of(b),UNKNOWN_HISTORY);
        check(row,true,List.of(),UNKNOWN_HISTORY);
        check(row,true,Arrays.asList((String)null),UNKNOWN_HISTORY);
        check(row,true,List.of("https://example.org/unknown.jpg"),UNKNOWN_HISTORY);
        System.out.println("DUPLICATE EVIDENCE PASS: 8 cases; original blocking behavior preserved");
    }
    private static void check(CompanySheetRows.Row row,boolean managed,List<String> urls,CompanySheetDraftRules.MediaEvidence expected) {
        if(CompanySheetDraftRules.mediaEvidence(row,managed,urls)!=expected) throw new AssertionError(expected);
        if(CompanySheetDraftRules.existingBlocks(row,managed,urls)!=(expected!=DIFFERENT_MEDIA)) throw new AssertionError("guard changed");
    }
}
