package com.socialhub.googlesheets.company;
import java.time.Instant;
import java.util.*;
public final class CompanySheetScheduleRulesSmoke {
    static int checks;
    static void check(boolean ok){if(!ok)throw new AssertionError("check "+(checks+1));checks++;}
    public static void main(String[] args){
        Instant now=Instant.parse("2026-12-10T09:00:00Z");
        var a=UUID.fromString("00000000-0000-0000-0000-000000000001");
        var b=UUID.fromString("00000000-0000-0000-0000-000000000002");
        var c=UUID.fromString("00000000-0000-0000-0000-000000000003");
        var p=UUID.randomUUID(); var q=UUID.randomUUID();
        var empty=List.<Instant>of();
        check(CompanySheetScheduleRules.nextSlot(now,empty,100).equals(now.plusSeconds(360)));
        check(CompanySheetScheduleRules.nextSlot(now,List.of(now.minusSeconds(10)),100).equals(now.plusSeconds(360)));
        check(CompanySheetScheduleRules.nextSlot(now,List.of(now.minusSeconds(60)),1).equals(now.plusSeconds(86341)));
        check(CompanySheetScheduleRules.nextSlot(now,List.of(now.minusSeconds(100),now.minusSeconds(50)),2).equals(now.plusSeconds(86301)));
        check(CompanySheetScheduleRules.nextSlot(now,List.of(now.minusSeconds(100),now.minusSeconds(50)),1).equals(now.plusSeconds(86351)));
        check(CompanySheetScheduleRules.nextSlot(now,List.of(now.minusSeconds(86400)),1).equals(now.plusSeconds(360)));
        var rows=List.of(new CompanySheetScheduleRules.Candidate(7,q),new CompanySheetScheduleRules.Candidate(2,p));
        var aa=new CompanySheetScheduleRules.Account(a,"x",empty,false);
        var bb=new CompanySheetScheduleRules.Account(b,"x",empty,false);
        var cc=new CompanySheetScheduleRules.Account(c,"y",empty,false);
        var assignments=CompanySheetScheduleRules.nextWave(now,100,rows,List.of(bb,cc,aa));
        check(assignments.size()==2);
        check(assignments.get(0).row()==2 && assignments.get(0).accountId().equals(a));
        check(assignments.get(1).row()==7 && assignments.get(1).accountId().equals(c));
        check(CompanySheetScheduleRules.nextWave(now,100,rows,List.of(aa,bb)).size()==1);
        check(CompanySheetScheduleRules.nextWave(now,100,rows,List.of(aa,new CompanySheetScheduleRules.Account(b,"x",empty,true))).isEmpty());
        check(CompanySheetScheduleRules.nextWave(now,100,rows,List.of(aa,new CompanySheetScheduleRules.Account(b,"x",List.of(now),false))).isEmpty());
        check(CompanySheetScheduleRules.nextWave(now,100,rows,List.of(new CompanySheetScheduleRules.Account(a,"",empty,false))).isEmpty());
        check(CompanySheetScheduleRules.nextWave(now,100,List.of(new CompanySheetScheduleRules.Candidate(2,p),new CompanySheetScheduleRules.Candidate(3,p)),List.of(aa,cc)).size()==1);
        check(CompanySheetScheduleRules.nextWave(now,100,rows,List.of(new CompanySheetScheduleRules.Account(a,"x",List.of(now),false),cc)).size()==2);
        check(CompanySheetScheduleRules.nextWave(now,1,rows,List.of(new CompanySheetScheduleRules.Account(a,"x",List.of(now),false),cc)).get(0).accountId().equals(c));
        try { CompanySheetScheduleRules.nextSlot(now,empty,101); throw new AssertionError("cap"); } catch(IllegalArgumentException expected){checks++;}
        System.out.println(checks+" schedule checks PASS");
    }
}
