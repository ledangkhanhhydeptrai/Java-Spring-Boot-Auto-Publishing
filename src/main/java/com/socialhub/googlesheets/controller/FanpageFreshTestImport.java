package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.interfaces.ExcelImportService;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.googlesheets.service.GoogleSheetsWritebackService;
import com.socialhub.googlesheets.service.GoogleSheetsImportLinkService;
import com.socialhub.postapproval.service.interfaces.PostApprovalService;
import com.socialhub.security.AccessService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.time.*;
import java.time.format.*;
import java.util.*;

/**
 * Opt-in acceptance test only: one new source row on the existing scoped Page.
 * Start is the admin's explicit confirmation. Normal approval service and audit remain in use.
 * No direct provider sends. Existing import, planner and worker keep their own checks.
 */
@Service
public class FanpageFreshTestImport {
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsPreviewService sheets;
    private final GoogleSheetsSyncService sync;
    private final GoogleSheetsWritebackService writeback;
    private final GoogleSheetsImportLinkService links;
    private final ExcelImportService imports;
    private final PostApprovalService approvals;
    private final String configuredTime;
    @PersistenceContext
    private EntityManager em;

    public FanpageFreshTestImport(JdbcTemplate db, AccessService access, GoogleSheetsPreviewService sheets,
                                  GoogleSheetsSyncService sync, GoogleSheetsWritebackService writeback, GoogleSheetsImportLinkService links,
                                  ExcelImportService imports, PostApprovalService approvals,
                                  @Value("${app.facebook.sheet-run.test-publish-time:09:00}") String configuredTime) {
        this.db = db;
        this.access = access;
        this.sheets = sheets;
        this.sync = sync;
        this.writeback = writeback;
        this.links = links;
        this.imports = imports;
        this.approvals = approvals;
        this.configuredTime = configuredTime;
    }

    private static ApiException blocked(String msg) {
        return new ApiException(HttpStatus.CONFLICT, msg);
    }

    private static String cell(List<String> row, int i) {
        return i < row.size() && row.get(i) != null ? row.get(i).trim() : "";
    }

    static LocalDate date(String text) {
        for (String p : List.of("d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd")) {
            try {
                return LocalDate.parse(text, DateTimeFormatter.ofPattern(p).withResolverStyle(ResolverStyle.STRICT));
            } catch (DateTimeException ignored) {
            }
        }
        throw blocked("Bài nghiệm thu cần ngày F hợp lệ (ngày, không kèm giờ).");
    }

    static List<String> validate(List<GoogleSheetsDto.SheetRow> source) {
        var rows = source.stream().filter(r -> r.cells() != null && r.cells().stream().anyMatch(c -> c != null && !c.isBlank())).toList();
        if (rows.size() != 2 || rows.getFirst().rowNumber() != 1 || rows.getLast().rowNumber() != 2 || !FanpageStartCheck.header(rows.getFirst().cells()))
            throw blocked("Chỉ dùng tab nghiệm thu mới gồm header và một bài ở dòng 2.");
        List<String> r = rows.getLast().cells();
        if (cell(r, 1).isEmpty() || !"Chưa đăng".equals(cell(r, 6)) || !cell(r, 7).isEmpty() || !cell(r, 8).isEmpty() || !cell(r, 11).isEmpty())
            throw blocked("Cần bài mới chưa đăng và H/I/L trống; không tái sử dụng nội dung đã đăng.");
        date(cell(r, 5));
        for (String raw : List.of(cell(r, 3), cell(r, 4)))
            for (String line : raw.split("\\R")) {
                String u = line.trim();
                if (u.isEmpty()) continue;
                if (!u.startsWith("https://res.cloudinary.com/") || !u.contains("/image/upload/"))
                    throw blocked("Nghiệm thu này chỉ hỗ trợ TEXT/IMAGE với ảnh Cloudinary đã có.");
            }
        return r;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void prepare(UUID workspace, UUID connection, String page, String url) {
        access.admin(workspace);
        String tab = db.queryForObject("SELECT tab_name FROM google_sheet_connections WHERE id=? AND workspace_id=? FOR UPDATE", String.class, connection, workspace);
        if (tab == null || tab.isBlank() || tab.length() > 80 || tab.contains("'") || tab.contains("\n") || tab.contains("\r"))
            throw blocked("Tên tab chưa hợp lệ.");
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM google_sheet_import_links WHERE connection_id=?)", Boolean.class, connection)))
            throw blocked("Tab đã có lịch sử liên kết; không tự nhập lại.");
        var accounts = db.query("""
                SELECT id FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE'
                    AND status='CONNECTED' AND external_account_id=? FOR UPDATE
                """, (rs, n) -> rs.getObject(1, UUID.class), workspace, page);
        if (accounts.size() != 1) throw blocked("Không tìm được đúng một Fanpage đã kết nối trong phạm vi nghiệm thu.");
        UUID account = accounts.getFirst();
        // Full existing sync prevents accidentally taking row 2 from a large populated tab.
        var synced = sync.syncNow(workspace, connection);
        if (!"SYNCED".equals(synced.status()) || synced.readRows() != 1 || synced.notPublishable() != 0)
            throw blocked("Chỉ nghiệm thu trên tab mới có đúng một bài chưa đăng.");
        var rows = sheets.preview(workspace, new GoogleSheetsDto.PreviewRequest(url, "'" + tab + "'!A1:L3")).rows();
        List<String> row = validate(rows);
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM posts WHERE workspace_id=? AND content=?)", Boolean.class, workspace, cell(row, 1))))
            throw blocked("Nội dung đã tồn tại trong DB; không tự nhập lại.");
        LocalTime publishTime;
        try {
            publishTime = LocalTime.parse(configuredTime);
        } catch (DateTimeException ex) {
            throw blocked("Giờ nghiệm thu không hợp lệ.");
        }
        var result = imports.importExcel(workspace, new Xlsx(workbook(row)), account, publishTime);
        if (!Objects.equals(result.importedRows(), 1) || !Objects.equals(result.skippedRows(), 0))
            throw blocked("Import không tạo đúng một bài mới.");
        em.flush();
        var posts = db.query("""
                SELECT p.id FROM posts p JOIN excel_import_rows r ON r.post_id=p.id
                WHERE p.workspace_id=? AND r.import_id=? AND r.source_row_number=2 AND r.processing_status='IMPORTED'
                    AND p.approval_status='NOT_SUBMITTED' AND p.status='DRAFT' AND p.content=?
                """, (rs, n) -> rs.getObject(1, UUID.class), workspace, result.id(), cell(row, 1));
        if (posts.size() != 1) throw blocked("Import chưa khớp dòng nguồn.");
        UUID post = posts.getFirst();
        var media = db.query("SELECT media_type,source_url,public_url FROM post_media WHERE post_id=? ORDER BY display_order,id", (rs, n) -> new FanpageTestAllocation.Media(rs.getString(1), rs.getString(2), rs.getString(3)), post);
        var source = new FanpageTestAllocation.Source(result.id(), post, cell(row, 1), date(cell(row, 5)), publishTime, tab);
        if (!FanpageTestAllocation.matches(source, rows, media))
            throw blocked("Media import chưa khớp hoặc chưa sẵn sàng.");
        // Existing service records actual admin approval, validates media and role; never raw SQL to APPROVED.
        approvals.submit(post);
        approvals.approve(post);
        em.flush();
        writeback.setEnabled(workspace, connection, true);
        links.linkImported(workspace, connection, List.of(result.id()));
        // Allocation and admission continue in the same outer transaction.
    }

    static byte[] workbook(List<String> data) {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("OneClickTest");
            String[] headers = {"STT", "Nội dung", "Topic", "Ảnh 1", "Ảnh 2", "Ngày đăng", "Trạng thái", "Link bài đã đăng", "Link Facebook"};
            var h = sheet.createRow(0);
            var r = sheet.createRow(1);
            for (int i = 0; i < headers.length; i++) {
                h.createCell(i).setCellValue(headers[i]);
                r.createCell(i).setCellValue(cell(data, i));
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw blocked("Không tạo được dữ liệu import nghiệm thu.");
        }
    }

    private record Xlsx(byte[] content) implements MultipartFile {
        public String getName() {
            return "file";
        }

        public String getOriginalFilename() {
            return "one-click-test.xlsx";
        }

        public String getContentType() {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }

        public boolean isEmpty() {
            return content.length == 0;
        }

        public long getSize() {
            return content.length;
        }

        public byte[] getBytes() {
            return content.clone();
        }

        public InputStream getInputStream() {
            return new ByteArrayInputStream(content);
        }

        public void transferTo(File file) throws IOException {
            try (var out = new FileOutputStream(file)) {
                out.write(content);
            }
        }
    }
}
