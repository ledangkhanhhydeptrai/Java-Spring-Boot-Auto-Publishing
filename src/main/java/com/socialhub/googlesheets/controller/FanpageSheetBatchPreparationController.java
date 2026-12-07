package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.interfaces.ExcelImportService;
import com.socialhub.excelimport.service.implement.ExcelAutoPublishService;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.FanpageSheetConnectionService;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.googlesheets.service.GoogleSheetsWritebackService;
import com.socialhub.googlesheets.service.GoogleSheetsImportLinkService;
import jakarta.persistence.EntityManager;
import com.socialhub.security.AccessService;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Full-sheet preparation using the installed importer and allocator. No jobs or LIVE runs are created here.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/fanpage/sheet-preparation")
public class FanpageSheetBatchPreparationController {
    @org.springframework.beans.factory.annotation.Value("${app.facebook.sheet-run.source-target:}")
    private String sourceTarget;
    @org.springframework.beans.factory.annotation.Value("${app.facebook.sheet-run.multi-media-live-enabled:false}") private boolean multiMediaLive;
    private final AccessService access;
    private final JdbcTemplate db;
    private final GoogleSheetsPreviewService sheets;
    private final FanpageSheetConnectionService connection;
    private final ExcelImportService importer;
    private final ExcelAutoPublishService planner;
    private final GoogleSheetsSyncService sync;
    private final GoogleSheetsWritebackService writeback;
    private final GoogleSheetsImportLinkService links;
    private final EntityManager em;

    public FanpageSheetBatchPreparationController(AccessService access, JdbcTemplate db, GoogleSheetsPreviewService sheets,
                                                  FanpageSheetConnectionService connection, ExcelImportService importer, ExcelAutoPublishService planner,
                                                  GoogleSheetsSyncService sync, GoogleSheetsWritebackService writeback, GoogleSheetsImportLinkService links, EntityManager em) {
        this.access = access;
        this.db = db;
        this.sheets = sheets;
        this.connection = connection;
        this.importer = importer;
        this.planner = planner;
        this.sync = sync;
        this.writeback = writeback;
        this.links = links;
        this.em = em;
    }

    public record Request(String spreadsheetUrl, LocalDate startDate, LocalTime startTime, Integer intervalMinutes,
                          Integer maxPostsPerDay, Boolean importNewRows) {
    }

    public record Imported(UUID pageAccountId, UUID importId, int importedRows, int skippedRows) {
    }

    public record Result(UUID connectionId, int totalRows, int eligibleRows,
                         List<FanpageSheetBatchRows.Rejected> rejected, List<Imported> imports, String state) {
    }

    public record ScheduleRequest(UUID importId, LocalDate startDate, LocalTime startTime, Integer intervalMinutes,
                                  Integer maxPostsPerDay, Integer maxRows) {
    }

    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");

    private static ApiException bad(String text) {
        return new ApiException(HttpStatus.BAD_REQUEST, text);
    }

    private static ApiException conflict(String text) {
        return new ApiException(HttpStatus.CONFLICT, text);
    }

    public record Progress(String phase, int scannedRows, Integer totalRows, Integer eligibleRows, int preparedRows) {
    }

    @PostMapping
    @Transactional(rollbackFor = Exception.class)
    public Result prepare(@PathVariable UUID workspaceId, @RequestBody Request req) {
        return prepareWithProgress(workspaceId, req, ignored -> {
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public Result prepareWithProgress(UUID workspaceId, Request req, java.util.function.Consumer<Progress> progress) {
        access.admin(workspaceId);
        if (req == null || req.spreadsheetUrl() == null || req.spreadsheetUrl().length() > 2048)
            throw bad("Thiếu link Sheet");
        String url = req.spreadsheetUrl().trim();
        var m = URL.matcher(url);
        var g = GID.matcher(url);
        if (!m.matches() || !g.find()) throw bad("Link phải chứa gid tab");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw bad("gid không nhất quán");
        UUID cid = connection.connect(workspaceId, m.group(1), gid);
        // Serialize preparation in this workspace. Existing import and account checks remain active.
        db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs, n) -> 1, "fanpage-sheet-preparation:" + workspaceId);
        String tab = db.queryForObject("SELECT tab_name FROM google_sheet_connections WHERE id=? AND workspace_id=?", String.class, cid, workspaceId);
        if (tab == null || tab.isBlank() || tab.contains("'") || tab.contains("\n") || tab.contains("\r"))
            throw bad("Tên tab không hợp lệ");
        List<FanpageSheetBatchRows.Row> all = new ArrayList<>();
        progress.accept(new Progress("SCANNING", 0, null, null, 0));
        boolean header = false;
        int typeColumn=-1;
        for (int first = 1; first <= 10002; first += 200) {
            int last = Math.min(10002, first + 199);
            var response = sheets.preview(workspaceId, new GoogleSheetsDto.PreviewRequest(url, "'" + tab + "'!A" + first + ":M" + last));
            for (var row : response.rows()) {
                if (row.rowNumber() == 1) {
                    header = FanpageSheetBatchRows.header(row.cells());
                    typeColumn=FanpageSheetBatchRows.mediaColumn(row.cells());
                    continue;
                }
                if (row.cells().stream().allMatch(c -> c == null || c.isBlank())) continue;
                if (row.rowNumber() > 10001) throw bad("Sheet vượt giới hạn 10000 dòng của importer hiện tại");
                all.add(new FanpageSheetBatchRows.Row(row.rowNumber(), row.cells()));
            }
            progress.accept(new Progress("SCANNING", all.size(), null, null, 0));
            if (response.returnedRows() < last - first + 1) break;
        }
        if (!header) throw bad("Header Sheet A:I không đúng mẫu hiện tại");
        var pages = db.query("SELECT id,display_name FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE' AND status='CONNECTED' ORDER BY id", (rs, n) -> new FanpageSheetBatchRows.Page(rs.getObject(1, UUID.class), rs.getString(2)), workspaceId);
        var existing = new HashSet<>(db.queryForList("""
                SELECT p.content FROM posts p WHERE p.workspace_id=? AND p.content IS NOT NULL
                  AND NOT (public.sheet_post_exclusive_platform(p.id,p.workspace_id,'THREADS')
                    AND EXISTS(SELECT 1 FROM google_sheet_connections c JOIN google_sheet_connections sibling
                      ON sibling.workspace_id=c.workspace_id AND sibling.spreadsheet_id=c.spreadsheet_id
                       AND sibling.tab_gid=c.tab_gid AND sibling.threads_isolated
                      WHERE c.id=? AND c.workspace_id=p.workspace_id AND NOT c.threads_isolated))
                """, String.class, workspaceId, cid));
        var selected = FanpageSheetBatchRows.select(all, pages, existing,typeColumn,multiMediaLive,
                FanpageSheetBatchRows.configuredTarget(sourceTarget,workspaceId,cid));
        int eligible = selected.groups().values().stream().mapToInt(List::size).sum();
        List<Imported> results = new ArrayList<>();
        int preparedRows = 0;
        progress.accept(new Progress("IMPORTING", all.size(), selected.total(), eligible, preparedRows));
        if (Boolean.TRUE.equals(req.importNewRows())) {
            if (req.startTime() == null) throw bad("Cần giờ đăng từ cấu hình phân lịch hiện có");
            if (!selected.groups().isEmpty()) {
                var staged = sync.syncNow(workspaceId, cid);
                if (!"SYNCED".equals(staged.status())) throw conflict("Chưa đồng bộ được tab nguồn");
                // Compare the exact source row before importing; do not link a changed Sheet.
                for (var group : selected.groups().values())
                    for (var row : group) {
                        var cells = row.cells();
                        Boolean same = db.queryForObject("""
                                        SELECT EXISTS(SELECT 1 FROM google_sheet_staged_rows
                                        WHERE connection_id=? AND source_row_number=? AND present_in_sheet
                                        AND content=? AND topic=? AND image_1=? AND image_2=?
                                        AND source_publish_date=? AND source_status=? AND source_published_url=?)
                                        """, Boolean.class, cid, row.number(), FanpageSheetBatchRows.cell(cells, 1), FanpageSheetBatchRows.cell(cells, 2),
                                FanpageSheetBatchRows.cell(cells, 3), FanpageSheetBatchRows.cell(cells, 4),
                                FanpageSheetBatchRows.cell(cells, 5), FanpageSheetBatchRows.cell(cells, 6), FanpageSheetBatchRows.cell(cells, 7));
                        if (!Boolean.TRUE.equals(same)) throw conflict("Sheet đã thay đổi tại dòng " + row.number());
                    }
            }
            for (var item : selected.groups().entrySet()) {
                var out = importer.importExcel(workspaceId, new Xlsx(workbook(item.getValue(),typeColumn)), item.getKey(), req.startTime());
                if (!Objects.equals(out.importedRows(), item.getValue().size()) || !Objects.equals(out.skippedRows(), 0)) {
                    var details = db.query("""
                            SELECT source_row_number, processing_status, reason
                            FROM excel_import_rows
                            WHERE import_id = ? AND post_id IS NULL
                            ORDER BY source_row_number LIMIT 10
                            """, (rs, index) -> "Dòng " + rs.getInt(1) + ": " + rs.getString(2)
                            + " - " + Objects.toString(rs.getString(3), "Không rõ nguyên nhân"), out.id());
                    throw conflict("Importer rollback: dự kiến " + item.getValue().size()
                            + ", import " + out.importedRows() + ", bỏ qua " + out.skippedRows()
                            + (details.isEmpty() ? "" : ". " + String.join("; ", details)));
                }
                results.add(new Imported(item.getKey(), out.id(), out.importedRows(), out.skippedRows()));
                preparedRows += out.importedRows();
                progress.accept(new Progress("IMPORTING", all.size(), selected.total(), eligible, preparedRows));
            }
            if (!results.isEmpty()) {
                em.flush();
                writeback.setEnabled(workspaceId, cid, true);
                links.linkImported(workspaceId, cid, results.stream().map(Imported::importId).toList());
            }
        }
        return new Result(cid, selected.total(), eligible, selected.rejected(), List.copyOf(results), Boolean.TRUE.equals(req.importNewRows()) ? "IMPORTED_ONLY" : "PREVIEW_ONLY");
    }

    @PostMapping("/schedule-preview")
    public ExcelAutoPublishService.BatchPlanResult schedule(@PathVariable UUID workspaceId, @RequestBody ScheduleRequest req) {
        access.admin(workspaceId);
        if (req == null || req.importId() == null) throw bad("Thiếu import");
        // Reuse the existing allocator in read-only mode. No approval, Job, Bulk Run or provider calls.
        return planner.planBatch(workspaceId, req.importId(), new ExcelAutoPublishService.BatchPlanRequest(
                "KEEP_FUTURE_RESCHEDULE_EXPIRED", req.startDate(), req.startTime(), req.intervalMinutes(), req.maxPostsPerDay(), "Asia/Ho_Chi_Minh", req.maxRows(), true, false, null));
    }

    static byte[] workbook(List<FanpageSheetBatchRows.Row> rows) { return workbook(rows,-1); }
    static byte[] workbook(List<FanpageSheetBatchRows.Row> rows,int typeColumn) {
        String[] headers = {"STT", "Nội dung", "Topic", "Ảnh 1", "Ảnh 2", "Ngày đăng", "Trạng thái", "Link bài đã đăng", "Link Facebook", "Loại media"};
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("FanpageSource");
            var h = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) h.createCell(i).setCellValue(headers[i]);
            // Preserve physical source row indices, including holes belonging to other Pages.
            for (var source : rows) {
                var r = sheet.createRow(source.number() - 1);
                for (int i = 0; i < headers.length; i++) {
                    String value = i==9 ? FanpageSheetBatchRows.explicitType(source.cells(),typeColumn) : FanpageSheetBatchRows.cell(source.cells(), i);
                    if (i==9 && "TEXT".equals(value)) value="";
                    // Canonicalize only the temporary XLSX status after selection.
                    if (i == 6 && "chua dang".equals(FanpageSheetBatchRows.norm(value))) value = "Chưa đăng";
                    r.createCell(i).setCellValue(value);
                }
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Không tạo được Excel trong bộ nhớ", ex);
        }
    }

    private record Xlsx(byte[] content) implements MultipartFile {
        public String getName() {
            return "file";
        }

        public String getOriginalFilename() {
            return "fanpage-source.xlsx";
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

        public void transferTo(File f) throws IOException {
            try (var stream = new FileOutputStream(f)) {
                stream.write(content);
            }
        }
    }
}
