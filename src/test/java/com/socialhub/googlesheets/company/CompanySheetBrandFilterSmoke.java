package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;

public final class CompanySheetBrandFilterSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Check " + (checks+1));
        checks++;
    }
    private static void rejected(String name) {
        try {
            CompanySheetBrandFilter.normalize(name);
            throw new AssertionError("Expected validation rejection");
        } catch (ApiException ex) { check(ex.status == HttpStatus.BAD_REQUEST); }
    }
    public static void main(String[] args) {
        checks=0;
        check(CompanySheetBrandFilter.normalize(null)==null);
        check("FS x Agency Threads".equals(CompanySheetBrandFilter.normalize(" FS x Agency Threads ")));
        check("Tiếng Việt".equals(CompanySheetBrandFilter.normalize("Tiếng Việt")));
        check("Brand A".equals(CompanySheetBrandFilter.normalize("Brand A")));
        check("brand a".equals(CompanySheetBrandFilter.normalize("brand a")));
        check("A%_B".equals(CompanySheetBrandFilter.normalize("A%_B")));
        check("O'Reilly".equals(CompanySheetBrandFilter.normalize("O'Reilly")));
        check("x".repeat(120).equals(CompanySheetBrandFilter.normalize("x".repeat(120))));
        rejected(""); rejected("  "); rejected("x".repeat(121)); rejected("a\u0000b");
        System.out.println("BRAND FILTER SMOKE PASS: "+checks);
    }
}
