package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;

/** Optional, exact Brand name. Brand is a display filter, never an access grant. */
final class CompanySheetBrandFilter {
    private CompanySheetBrandFilter() {}

    static String normalize(String raw) {
        if (raw == null) return null; // omitted: full workspace report, as before
        try {
            return CompanySheetSourceRules.brand(raw);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }
}
