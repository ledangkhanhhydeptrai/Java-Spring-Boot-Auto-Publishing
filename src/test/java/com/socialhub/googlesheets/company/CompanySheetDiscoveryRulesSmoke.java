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
        invalid(()->CompanySheetDiscoveryRules.afterPage(10002));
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
