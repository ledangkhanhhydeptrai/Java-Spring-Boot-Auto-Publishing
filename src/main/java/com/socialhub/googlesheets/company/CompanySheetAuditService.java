package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/** Bounded, exact-tab, read-only inspection. No imports, writes, or provider publishing calls. */
@Service
public class CompanySheetAuditService {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private static final int PAGE_SIZE = 200;
    private final GoogleSheetsPreviewService sheets;
    private final CompanySheetWritebackGoogle google;
    public CompanySheetAuditService(GoogleSheetsPreviewService sheets,CompanySheetWritebackGoogle google) {
        this.sheets = sheets; this.google=google;
    }
    public record Request(String spreadsheetUrl, Integer startRow) {}
    public record Page(String spreadsheetId, String gid, String tabName, int gridRows, int startRow,
                       int endRow, Integer nextRow, boolean scanLimitReached,
                       Map<CompanySheetRows.Reason, Integer> counts, List<CompanySheetRows.Row> rows) {}

    public Page audit(UUID workspace, Request request) {
        return audit(workspace,request,false);
    }
    Page audit(UUID workspace, Request request, boolean allowMixedThreads) {
        if (request == null || request.spreadsheetUrl() == null) throw bad("Thiếu URL Sheet");
        String url = request.spreadsheetUrl().strip();
        var match = URL.matcher(url);
        if (url.length() > 2048 || !match.matches()) throw bad("URL Google Sheets không hợp lệ");
        String spreadsheetId = match.group(1);
        var gidMatch = GID.matcher(url);
        if (!gidMatch.find()) throw bad("URL phải chỉ rõ gid của tab Brand");
        String gid = gidMatch.group(1);
        while (gidMatch.find()) if (!gid.equals(gidMatch.group(1))) throw bad("URL chứa nhiều gid khác nhau");
        int start = request.startRow() == null ? 2 : request.startRow();
        if (start < 2) throw bad("startRow phải từ 2 trở lên");
        var tabGrid = sheets.tabGridForGid(workspace, url, gid);
        String tab = tabGrid.tabName();
        // Current preview contract accepts quoted tab names without apostrophes/newlines.
        if (tab == null || tab.isBlank() || tab.length() > 80 || tab.contains("'") || tab.contains("\r") || tab.contains("\n"))
            throw bad("Tên tab chưa được hỗ trợ bởi Google Sheets reader hiện tại");
        var bounds = tabGrid.bounds();
        if (bounds.columnCount() < CompanySheetRows.COLUMN_COUNT) throw bad("Sheet phải có đủ A:Y");
        String prefix = "'" + tab + "'!";
        var header = sheets.preview(workspace, new GoogleSheetsDto.PreviewRequest(url, prefix + "A1:Y1"));
        if (!spreadsheetId.equals(header.spreadsheetId()) || header.rows().size() != 1 || header.rows().getFirst().rowNumber() != 1)
            throw bad("Không đọc được header đúng tab");
        try { CompanySheetRows.validateHeader(header.rows().getFirst().cells()); }
        catch (IllegalArgumentException ex) {
            if(!"HEADER_MISMATCH_M".equals(CompanySheetDiagnostics.headerCode(ex.getMessage()))) throw bad(ex.getMessage());
            // The values API cannot prove formula ownership. Re-read the exact gid
            // through a read-only grid request and validate all columns again.
            try { CompanySheetRows.validateHeader(google.readHeader(workspace,spreadsheetId,Integer.parseInt(gid))); }
            catch(IllegalArgumentException invalid){ throw bad(invalid.getMessage()); }
            catch(InterruptedException interrupted){ Thread.currentThread().interrupt();
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đọc header Google Sheets bị gián đoạn"); }
            catch(java.io.IOException unavailable){
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Không đọc được công thức header Google Sheets"); }
        }
        int last = bounds.rowCount();
        var counts = new EnumMap<CompanySheetRows.Reason, Integer>(CompanySheetRows.Reason.class);
        for (var reason : CompanySheetRows.Reason.values()) counts.put(reason, 0);
        if (start > last) return new Page(spreadsheetId, gid, tab, bounds.rowCount(), start, start - 1,
                null, false, Map.copyOf(counts), List.of());
        int end = pageEnd(start, last);
        var values = sheets.preview(workspace, new GoogleSheetsDto.PreviewRequest(url, prefix + "A" + start + ":Y" + end));
        if (!spreadsheetId.equals(values.spreadsheetId()) || values.returnedRows() != values.rows().size()
                || values.rows().size() > end - start + 1) throw bad("Phản hồi Google Sheets không đúng phạm vi");
        List<CompanySheetRows.Row> rows = new ArrayList<>();
        long i = start;
        for (var value : values.rows()) {
            if (value.rowNumber() != i++) throw bad("Số dòng phản hồi không liên tục");
            var row = CompanySheetRows.parse(value.rowNumber(), value.cells(),allowMixedThreads);
            counts.merge(row.reason(), 1, Integer::sum);
            if (row.reason() != CompanySheetRows.Reason.EMPTY) rows.add(row);
        }
        counts.merge(CompanySheetRows.Reason.EMPTY, Math.toIntExact(end - i + 1), Integer::sum);
        // Empty intermediate pages must not stop the scan. Use the current tab grid bounds.
        return new Page(spreadsheetId, gid, tab, bounds.rowCount(), start, end, end < last ? end + 1 : null,
                false, Map.copyOf(counts), List.copyOf(rows));
    }
    Integer nextApprovedRow(UUID workspace,String url,String gid,String expectedTab,int start) {
        return CompanySheetDiscoveryRules.nextApprovedRow(approvalRows(workspace,url,gid,expectedTab),start);
    }
    List<List<String>> approvalRows(UUID workspace,String url,String gid,String expectedTab) {
        String tab=sheets.tabNameForGid(workspace,url,gid);
        if(!expectedTab.equals(tab)) throw bad("Tên tab nguồn thay đổi");
        return sheets.companyApprovalColumn(workspace,url,tab);
    }
    List<List<String>> orderPrefix(UUID workspace,String url,String gid,String expectedTab,int beforeRow) {
        String tab=sheets.tabNameForGid(workspace,url,gid);
        if(!expectedTab.equals(tab)) throw bad("Tên tab nguồn thay đổi");
        return sheets.companyOrderPrefix(workspace,url,tab,beforeRow);
    }
    String documentTitle(UUID workspace, CompanySheetSourceRules.Identity identity, String expectedTab) {
        return sheets.documentTitleForTab(workspace, identity.url(), identity.gid(), expectedTab);
    }

    // Page size is a request budget, not a cap on the total number of Sheet rows.
    static int pageEnd(int start, int last) {
        if (start < 2 || last < start) throw new IllegalArgumentException("Invalid page bounds");
        return (int) Math.min((long) last, (long) start + PAGE_SIZE - 1L);
    }
    private static ApiException bad(String message) { return new ApiException(HttpStatus.BAD_REQUEST, message); }
}
