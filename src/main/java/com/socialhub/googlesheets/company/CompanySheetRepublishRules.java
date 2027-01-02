package com.socialhub.googlesheets.company;

import java.util.*;

/** Preflight is a count of genuinely approved rows with cleared result cells,
 * not an authorization to bypass the existing live content/media validation. */
final class CompanySheetRepublishRules {
    private CompanySheetRepublishRules() {}
    static final int MAX_ROW = 10001;
    record Scan(int approved, int blockedResults, String fingerprint) {}

    static Scan scan(List<List<String>> approval, List<List<String>> result, List<List<String>> recheck) {
        CompanySheetDiscoveryRules.nextApprovedRow(approval, 2);
        CompanySheetDiscoveryRules.nextApprovedRow(recheck, 2);
        if (!approval.equals(recheck) || approval.size()>MAX_ROW)
            throw new IllegalArgumentException("Sheet thay đổi hoặc vượt 10.000 dòng dữ liệu; đọc lại");
        if (result.isEmpty() || !result.getFirst().equals(List.of("Duyệt Đăng","","","","","Link bài viết","Thời gian đăng")))
            throw new IllegalArgumentException("Không xác minh được cột G/L/M");
        int approved=0, blocked=0;
        List<String> fields=new ArrayList<>();
        for (int i=1;i<approval.size();i++) {
            String g=cell(approval.get(i),0);
            List<String> row=i<result.size()?result.get(i):List.of();
            if (!g.equals(cell(row,0))) throw new IllegalArgumentException("Duyệt Đăng đã thay đổi; đọc lại");
            if (CompanySheetApprovalRules.status(g)!=CompanySheetApprovalRules.Status.APPROVED) continue;
            approved++;
            String l=cell(row,5), m=cell(row,6);
            if (!l.isBlank()||!m.isBlank()) blocked++;
            fields.add(Integer.toString(i+1));fields.add(g);fields.add(l);fields.add(m);
        }
        return new Scan(approved,blocked,CompanySheetDraftRules.fingerprint(fields));
    }
    private static String cell(List<String> row,int column) {
        return column<row.size()?Objects.toString(row.get(column),""):"";
    }
}
