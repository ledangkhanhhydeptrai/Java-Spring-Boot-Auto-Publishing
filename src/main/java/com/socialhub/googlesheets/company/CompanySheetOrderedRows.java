package com.socialhub.googlesheets.company;

import java.util.List;
import java.util.Set;

/** Live approval prefix: never let an unbound, still-approved earlier row be overtaken.
 * An invalid or duplicate approved row without a result must be corrected/reviewed,
 * not silently overlooked. Bound rows follow the existing guarded dispatch rules. */
final class CompanySheetOrderedRows {
    private CompanySheetOrderedRows() {}

    static Integer earlierUnboundApproval(List<List<String>> prefix,int beforeRow,Set<Integer> bound) {
        if(beforeRow<3 || prefix.size()>=beforeRow
                || prefix.stream().anyMatch(row -> row.size()>7))
            throw new IllegalArgumentException("Invalid company order prefix");
        // Reuse the approval header contract; it rejects a missing or changed G header.
        CompanySheetDiscoveryRules.nextApprovedRow(prefix,2);
        for(int i=1;i<prefix.size();i++) {
            int row=i+1;
            var cells=prefix.get(i);
            if(!bound.contains(row) && CompanySheetApprovalRules.status(cell(cells,0))==CompanySheetApprovalRules.Status.APPROVED
                    && cell(cells,5).isBlank() && cell(cells,6).isBlank()) return row;
        }
        return null;
    }

    private static String cell(List<String> cells,int index) {
        return index<cells.size()?java.util.Objects.toString(cells.get(index),""):"";
    }
}
