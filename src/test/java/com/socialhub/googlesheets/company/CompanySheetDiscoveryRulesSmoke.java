package com.socialhub.googlesheets.company;

public final class CompanySheetDiscoveryRulesSmoke {
    private static int passed;
    private static void check(boolean ok) {
        if(!ok) throw new AssertionError("Check "+(passed+1)+" failed");
        passed++;
    }
    private static void invalid(Runnable r) {
        try {r.run(); throw new AssertionError("Expected rejection");}
        catch(IllegalArgumentException expected){passed++;}
    }
    public static void main(String[] args) {
        var first=CompanySheetDiscoveryRules.afterPage(202);
        check(first.nextRow()==202);
        check(!first.cycleComplete());
        check(first.delaySeconds()==10);
        var last=CompanySheetDiscoveryRules.afterPage(null);
        check(last.nextRow()==2);
        check(last.cycleComplete());
        check(last.delaySeconds()==120);
        check(CompanySheetDiscoveryRules.afterPage(10001).nextRow()==10001);
        invalid(()->CompanySheetDiscoveryRules.afterPage(1));
        check(CompanySheetDiscoveryRules.afterPage(10002).nextRow()==10002);
        check(CompanySheetDiscoveryRules.afterPage(250002).nextRow()==250002);
        check(CompanySheetAuditService.pageEnd(2,1_000)==201);
        check(CompanySheetAuditService.pageEnd(10_000,10_055)==10_055);
        check(CompanySheetAuditService.pageEnd(10_002,25_000)==10_201);
        check(CompanySheetAuditService.pageEnd(25_000,25_000)==25_000);
        check(CompanySheetAuditService.pageEnd(Integer.MAX_VALUE-2,Integer.MAX_VALUE)==Integer.MAX_VALUE);
        invalid(()->CompanySheetAuditService.pageEnd(1,100));
        invalid(()->CompanySheetAuditService.pageEnd(201,200));
        // Walk the entire dynamic grid including pages after the former cap.
        int cursor=2, total=0;
        while(true){
            int end=CompanySheetAuditService.pageEnd(cursor,25_123);
            total+=end-cursor+1;
            var decision=CompanySheetDiscoveryRules.afterPage(end<25_123?end+1:null);
            if(decision.cycleComplete()){check(total==25_122);check(decision.nextRow()==2);break;}
            cursor=decision.nextRow();
        }
        invalid(()->CompanySheetDiscoveryRules.errorDelay(0));
        check(CompanySheetDiscoveryRules.errorDelay(1)==30);
        check(CompanySheetDiscoveryRules.errorDelay(2)==60);
        check(CompanySheetDiscoveryRules.errorDelay(3)==120);
        check(CompanySheetDiscoveryRules.errorDelay(4)==240);
        check(CompanySheetDiscoveryRules.errorDelay(5)==480);
        check(CompanySheetDiscoveryRules.errorDelay(6)==900);
        check(CompanySheetDiscoveryRules.errorDelay(Integer.MAX_VALUE)==900);
        System.out.println("Company Sheet Discovery Rules: "+passed+" PASS");
    }
}
