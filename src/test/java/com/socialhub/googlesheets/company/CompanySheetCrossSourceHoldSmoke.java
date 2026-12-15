package com.socialhub.googlesheets.company;

import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetDraftRules.*;
import static com.socialhub.googlesheets.company.CompanySheetDraftRules.Decision.*;

public final class CompanySheetCrossSourceHoldSmoke {
    private static int checks;
    private static void check(boolean ok) { if(!ok) throw new AssertionError("Case "+(checks+1)); checks++; }
    public static void main(String[] args) {
        checks=0;
        check(importAsHeld(true,"OTHER_SOURCE_MEDIA","THREADS"));
        check(!importAsHeld(false,"OTHER_SOURCE_MEDIA","THREADS"));
        check(!importAsHeld(true,"SAME_SOURCE_MEDIA","THREADS"));
        check(!importAsHeld(true,"UNKNOWN_HISTORY","THREADS"));
        check(!importAsHeld(true,"OTHER_SOURCE_MEDIA","FACEBOOK_PAGE"));
        check(!importAsHeld(true,"OTHER_SOURCE_MEDIA",null));
        check(!importAsHeld(true,null,"THREADS"));
        check(withHold(READY,true,false)==READY_HELD);
        check(withHold(READY,false,false)==READY);
        check(withHold(ALREADY_IMPORTED,false,true)==IMPORTED_HELD);
        check(withHold(ALREADY_IMPORTED,false,false)==ALREADY_IMPORTED);
        check(withHold(DUPLICATE_SOURCE,true,false)==DUPLICATE_SOURCE);
        check(withHold(DUPLICATE_CONTENT,true,false)==DUPLICATE_CONTENT);
        check(withHold(SOURCE_CHANGED,true,true)==SOURCE_CHANGED);
        check(withHold(POST_REMOVED,true,true)==POST_REMOVED);
        check(withHold(NOT_ELIGIBLE,true,false)==NOT_ELIGIBLE);
        check(withHold(NO_ACCOUNT,true,false)==NO_ACCOUNT);
        check(withHold(CELL_TOO_LARGE,true,false)==CELL_TOO_LARGE);
        check(selected(READY)); check(selected(READY_HELD)); check(!selected(IMPORTED_HELD));
        var cells=new ArrayList<>(Collections.nCopies(25,""));
        cells.set(2,"Authorized test caption");cells.set(6,"Đăng");cells.set(10,"Single Photo");
        cells.set(15,"https://drive.google.com/file/d/testImageId001/view");
        var row=CompanySheetRows.parse(2,cells);
        var seen=new HashSet<String>();
        check(withHold(decide(row,Map.of(),Set.of(),seen,false,true,true),true,false)==READY_HELD);
        check(withHold(decide(row,Map.of(),Set.of(),seen,false,true,true),true,false)==DUPLICATE_CONTENT);
        var binding=new Binding(2,row.fingerprint(),true);
        check(withHold(decide(row,Map.of(2,binding),Set.of(),new HashSet<>(),false,true,true),false,true)==IMPORTED_HELD);
        check(withHold(decide(row,Map.of(2,new Binding(2,row.fingerprint(),false)),Set.of(),new HashSet<>(),false,true,true),false,true)==POST_REMOVED);
        System.out.println("Cross-source held import: "+checks+" PASS");
    }
}
