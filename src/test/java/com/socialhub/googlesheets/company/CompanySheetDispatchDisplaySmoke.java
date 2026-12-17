package com.socialhub.googlesheets.company;

import java.time.OffsetDateTime;

public final class CompanySheetDispatchDisplaySmoke {
    public static void main(String[] args) {
        var old = OffsetDateTime.parse("2026-12-17T15:14:53Z");
        var scan = old.plusMinutes(6);
        var due = scan.plusMinutes(2);
        for (String state : new String[]{"PAUSED","WAIT_BRAND_COOLDOWN","REVIEW_MISSING_LINK","WAIT_NEW_CONTENT","WAIT_DISCOVERY_ERROR","AUTH_REQUIRED"}) {
            var result = CompanySheetDispatchDisplay.resolve(state,old,old,"WAIT_NEXT_PAGE",true,due,scan);
            if (!result.equals(new CompanySheetDispatchDisplay.View(state,old,old))) throw new AssertionError(state);
        }
        var result = CompanySheetDispatchDisplay.resolve("DISCOVERY_IDLE",old,old,"WAIT_NEXT_CYCLE",true,due,scan);
        if (!result.equals(new CompanySheetDispatchDisplay.View("SCANNING",null,scan))) throw new AssertionError(result);
        result = CompanySheetDispatchDisplay.resolve("DISCOVERY_IDLE",old,old,"WAIT_NEXT_CYCLE",false,due,scan);
        if (!result.equals(new CompanySheetDispatchDisplay.View("WAIT_NEW_CONTENT",due,scan))) throw new AssertionError(result);
        for (String state : new String[]{"WAIT_SCAN","WAIT_MEDIA","WAIT_MEDIA_INVALID","WAIT_NEXT_PAGE","WAIT_ACCOUNT"}) {
            result = CompanySheetDispatchDisplay.resolve("DISCOVERY_IDLE",old,old,state,false,due,scan);
            if (!result.equals(new CompanySheetDispatchDisplay.View(state,due,scan))) throw new AssertionError(result);
        }
        System.out.println("DISPATCH DISPLAY SMOKE PASS");
    }
}
