package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.dto.ExcelImportDto;
import com.socialhub.excelimport.service.implement.ExcelMediaList;
import com.socialhub.excelimport.service.interfaces.ExcelImportService;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.googlesheets.service.SheetPlatformStatus;
import com.socialhub.googlesheets.service.ThreadsIndependentSource;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.media.drive.DriveMediaCenterService;
import com.socialhub.security.AccessService;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/** Bounded Threads draft-only adapter. Reuses the normal Excel transaction and V62 mapping checks. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/direct-import")
public class GoogleSheetsDirectImportController {
    private static final int MAX_ROW = DriveMediaCenterService.MAX_DIRECT_SHEET_ROWS + 1, MAX_CELL = 32767;
    private static final int MAX_CHARS = 4_000_000;
    private static final long APPROVAL_REUSE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(GoogleSheetsDirectImportController.class);
    private static long elapsedMs(long started) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,200})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private final AccessService access;
    private final GoogleSheetsPreviewService sheets;
    private final ExcelImportService importer;
    private final DriveMediaCenterService drive;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    // Bound the number of synchronous Sheet reads/workbooks, not the publishing workers.
    private final Semaphore slots = new Semaphore(2);

    public GoogleSheetsDirectImportController(AccessService access, GoogleSheetsPreviewService sheets,
            ExcelImportService importer, DriveMediaCenterService drive,
            JdbcTemplate db, PlatformTransactionManager manager) {
        this.access = access; this.sheets = sheets;
        this.importer = importer; this.drive = drive; this.db = db;
        this.transaction = new TransactionTemplate(manager);
    }

    public record Request(String spreadsheetUrl, String tabName, UUID socialAccountId,
                          String publishTime, String fingerprint,
                          boolean confirmImport) {}
    public record Finding(int rowNumber, String status, String detail, String contentPreview) {}
    public record Preview(String spreadsheetId, String tabName, int fromRow, int toRow,
                          int eligible, int skipped, int blocked, int driveRows,
                          String fingerprint, List<Finding> findings, List<UUID> accountIds, boolean threadsIsolated) {}
    private record Input(String sheetId, String tab, UUID account, List<UUID> accountIds, LocalTime time, int from, int to, String url, boolean threadsIsolated) {}
    private record Snapshot(List<String> header, List<GoogleSheetsDto.SheetRow> rows) {}
    private record Plan(Preview preview, List<GoogleSheetsDto.SheetRow> selected) {}

    @PostMapping("/preview")
    public Preview preview(@PathVariable UUID workspaceId, @RequestBody Request request) {
        access.admin(workspaceId);
        Input input = validate(workspaceId, request);
        if (request.confirmImport()) throw bad("Preview cannot confirm import");
        if (!slots.tryAcquire()) throw busy();
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) throw maintenance();
            return plan(workspaceId, input, read(workspaceId, input)).preview();
        } finally { slots.release(); }
    }

    @PostMapping("/confirm")
    public ExcelImportDto.View confirm(@PathVariable UUID workspaceId, @RequestBody Request request) {
        access.admin(workspaceId);
        Input input = validate(workspaceId, request);
        if (!request.confirmImport() || request.fingerprint() == null || !request.fingerprint().matches("[a-f0-9]{64}"))
            throw bad("Explicit preview confirmation is required");
        if (!slots.tryAcquire()) throw busy();
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) throw maintenance();
            long started = System.nanoTime();
            Snapshot snapshot = read(workspaceId, input); // re-read the real Sheet; never trust client-submitted cells
            log.info("[SHEET IMPORT PERF] stage=read workspace={} rows={} ms={}",
                    workspaceId, snapshot.rows().size(), elapsedMs(started));
            long transactionStarted = System.nanoTime();
            ExcelImportDto.View imported = transaction.execute(status -> {
                access.admin(workspaceId);
                Boolean lock = db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))",
                        Boolean.class, "sheet-draft:" + workspaceId);
                if (!Boolean.TRUE.equals(lock)) throw busy();
                // Recheck the complete account set after obtaining the workspace-wide import lock.
                if (!connectedAccounts(workspaceId).equals(input.accountIds()))
                    throw conflict("Connected Threads accounts changed; preview again");
                if (independent(workspaceId,input.sheetId(),input.tab(),input.url()) != input.threadsIsolated())
                    throw conflict("Sheet mode changed; preview again");
                long planStarted = System.nanoTime();
                Plan plan = plan(workspaceId, input, snapshot);
                Preview preview = plan.preview();
                log.info("[SHEET IMPORT PERF] stage=plan workspace={} eligible={} driveRows={} ms={}",
                        workspaceId, preview.eligible(), preview.driveRows(), elapsedMs(planStarted));
                if (!preview.fingerprint().equals(request.fingerprint()))
                    throw conflict("Sheet or import eligibility changed; preview again");
                if (preview.blocked() > 0 || preview.eligible() == 0)
                    throw conflict("No eligible draft import; review blocked rows");
                if (preview.driveRows() > 0 && drive.beginThreadsImport(workspaceId) == null)
                    throw conflict("Persistent Drive mapping is required");
                long workbookStarted = System.nanoTime();
                MultipartFile file = workbook(input, snapshot.header(), plan.selected());
                log.info("[SHEET IMPORT PERF] stage=workbook workspace={} ms={}",
                        workspaceId, elapsedMs(workbookStarted));
                // No controller auto-plan or mock-start: only the transactional draft service.
                long importStarted = System.nanoTime();
                ExcelImportDto.View result;
                try {
                    result = importer.importDirectSheet(workspaceId, file, input.account(), input.time(), preview.eligible());
                } catch (ApiException ex) {
                    // Never log source URLs, credentials, or row contents here.
                    log.warn("[SHEET IMPORT PERF] stage=import-rejected workspace={} eligible={} status={} ms={}",
                            workspaceId,preview.eligible(),ex.status.value(),elapsedMs(importStarted));
                    throw ex;
                }
                log.info("[SHEET IMPORT PERF] stage=import workspace={} imported={} ms={}",
                        workspaceId, result.importedRows(), elapsedMs(importStarted));
                if (!Objects.equals(result.importedRows(), preview.eligible()) || !Objects.equals(result.skippedRows(), 0))
                    throw conflict("Import eligibility changed; transaction rolled back");
                // Fail closed if a binding disappeared and legacy import tried to retain an unconverted Drive URL.
                long bindingStarted = System.nanoTime();
                for (var row : plan.selected()) {
                    String first = row.cells().get(3), second = row.cells().get(4);
                    if (!DriveMediaCenterService.containsDrive(first,second)) continue;
                    String sources = Arrays.stream((first + "\n" + second).split("\\R"))
                            .map(String::strip).filter(v -> !v.isEmpty()).collect(java.util.stream.Collectors.joining("\n"));
                    Boolean mapped = db.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM excel_import_rows r
                            JOIN posts p ON p.id=r.post_id AND p.workspace_id=?
                            WHERE r.import_id=? AND r.source_row_number=?
                              AND public.drive_media_sheet_matches(p.id,string_to_array(?,chr(10)))
                              AND EXISTS (SELECT 1 FROM post_media m JOIN drive_import_media_bindings b
                                  ON b.post_media_id=m.id AND b.workspace_id=p.workspace_id
                                  WHERE m.post_id=p.id AND b.asset_key IS NOT NULL))
                            """, Boolean.class, workspaceId, result.id(), row.rowNumber(), sources);
                    if (!Boolean.TRUE.equals(mapped))
                        throw conflict("Persistent media binding missing; transaction rolled back");
                }
                log.info("[SHEET IMPORT PERF] stage=binding-audit workspace={} ms={}",
                        workspaceId, elapsedMs(bindingStarted));
                return result;
            });
            log.info("[SHEET IMPORT PERF] stage=complete workspace={} transactionMs={} totalMs={}",
                    workspaceId, elapsedMs(transactionStarted), elapsedMs(started));
            return imported;
        } finally { slots.release(); }
    }

    private Input validate(UUID workspace, Request r) {
        if (r == null || r.spreadsheetUrl() == null || r.spreadsheetUrl().length() > 2048)
            throw bad("Sheet URL is required");
        var match = URL.matcher(r.spreadsheetUrl().trim());
        if (!match.matches()) throw bad("Invalid Google Sheets URL");
        String tab = Objects.toString(r.tabName(), "");
        // Preserve exact source tab name. XLSX has a 31-character tab-name limit.
        if (tab.isBlank() || tab.length() > 31 || !tab.equals(tab.trim()) || tab.matches(".*[\\\\/?:*\\[\\]'\\r\\n].*") || tab.chars().anyMatch(c -> c < 32))
            throw bad("Specify an exact Sheet tab compatible with Excel (1–31 characters)");
        LocalTime time;
        try { time = LocalTime.parse(Objects.toString(r.publishTime(), "09:00")); }
        catch (RuntimeException ex) { throw bad("Invalid publish time"); }
        List<UUID> accountIds = connectedAccounts(workspace);
        if (accountIds.isEmpty()) throw bad("Connect a Threads account in this Workspace");
        // ExcelImport requires a single account for metadata. This does not assign a publishing job.
        // Preserve compatibility with the older UI if it explicitly sends a connected account.
        UUID anchor = r.socialAccountId() == null ? accountIds.get(0) : r.socialAccountId();
        if (!accountIds.contains(anchor)) throw bad("Connected Threads account must belong to this Workspace");
        String url=r.spreadsheetUrl().trim();
        return new Input(match.group(1), tab, anchor, accountIds, time, 2, MAX_ROW, url, independent(workspace,match.group(1),tab,url));
    }
    private boolean independent(UUID workspace,String sheetId,String tab,String url) {
        var matcher=GID.matcher(url);
        String gid=matcher.find()?matcher.group(1):"0";
        while(matcher.find()) if(!gid.equals(matcher.group(1))) throw bad("Conflicting Sheet gid");
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=?
                    AND tab_gid=? AND tab_name=? AND threads_isolated)
                """,Boolean.class,workspace,sheetId,gid,tab));
    }
    private List<UUID> connectedAccounts(UUID workspace) {
        return List.copyOf(db.query("""
                SELECT id FROM social_accounts
                WHERE workspace_id=? AND platform='THREADS' AND status='CONNECTED'
                ORDER BY id
                """, (rs, n) -> rs.getObject(1, UUID.class), workspace));
    }
    private Snapshot read(UUID workspace, Input input) {
        var gid = GID.matcher(input.url());
        var bounds = sheets.gridBounds(workspace, input.url(), input.tab(), gid.find() ? gid.group(1) : null);
        String prefix = "'" + input.tab() + "'!";
        String lastColumn = String.valueOf((char) ('A' + Math.min(13, bounds.columnCount()) - 1));
        var h = sheets.preview(workspace, new GoogleSheetsDto.PreviewRequest(input.url(), prefix + "A1:" + lastColumn + "1"));
        if (!input.sheetId().equals(h.spreadsheetId()) || h.rows().size() != 1 || h.rows().get(0).rowNumber() != 1)
            throw bad("Unexpected Sheet response or missing header");
        List<String> header = padded(h.rows().get(0).cells());
        if (header.stream().anyMatch(v -> v.length() > MAX_CELL)) throw bad("Sheet header exceeds Excel limit");
        List<String> required = List.of("nội dung", "topic", "ảnh 1", "ảnh 2", "ngày đăng", "trạng thái", "link bài đã đăng");
        for (int i = 0; i < required.size(); i++) if (!required.get(i).equals(norm(header.get(i + 1))))
            throw bad("Sheet header must match the company template in columns B–H");
        if (!header.get(8).isBlank() && !"link facebook".equals(norm(header.get(8))))
            throw bad("Column I must be Link Facebook or empty");
        if (!header.get(12).isBlank() && !"loại media".equals(norm(header.get(12))))
            throw bad("Column M must be Loại media or empty");
        // Preserve only recognized import columns; other Sheet metadata is fingerprinted, not interpreted.
        var result = new ArrayList<GoogleSheetsDto.SheetRow>();
        Set<Integer> seen = new HashSet<>(); int chars = 0;
        int last = Math.min(input.to(), bounds.rowCount());
        // Scan every bounded block, including empty gaps; do not mistake a short block for EOF.
        int block = GoogleSheetsPreviewService.DIRECT_IMPORT_SCAN_ROWS;
        for (int first = input.from(); first <= last; first += block) {
            int end = Math.min(last, first + block - 1);
            var rows = sheets.directImportScan(workspace, new GoogleSheetsDto.PreviewRequest(input.url(), prefix + "A" + first + ":" + lastColumn + end));
            if (!input.sheetId().equals(rows.spreadsheetId()) || rows.returnedRows() != rows.rows().size())
                throw bad("Unexpected Sheet response");
            for (var row : rows.rows()) {
                if (row.rowNumber() < first || row.rowNumber() > end || !seen.add(row.rowNumber()))
                    throw bad("Unexpected source row numbers");
                List<String> cells = padded(row.cells());
                for (String cell : cells) {
                    if (cell.length() > MAX_CELL) throw bad("Source cell exceeds Excel limit");
                    chars += cell.length();
                    if (chars > MAX_CHARS) throw bad("Source exceeds direct import size limit");
                }
                result.add(new GoogleSheetsDto.SheetRow(row.rowNumber(), cells));
            }
        }
        result.sort(Comparator.comparingInt(GoogleSheetsDto.SheetRow::rowNumber));
        return new Snapshot(header, List.copyOf(result));
    }
    private Plan plan(UUID workspace, Input input, Snapshot snapshot) {
        var selected = new ArrayList<GoogleSheetsDto.SheetRow>();
        var findings = new ArrayList<Finding>();
        Set<String> contentSeen = new HashSet<>();
        // Successful approvals only, confined to this planning call (preview or confirm).
        Map<List<String>,Long> approvedSources = new HashMap<>();
        int skipped = 0, blocked = 0, driveRows = 0;
        for (var row : snapshot.rows()) {
            var c = row.cells(); int n = row.rowNumber();
            if (c.stream().allMatch(String::isBlank)) continue;
            String body = c.get(1).trim(), g = norm(c.get(6)), h = c.get(7).trim(), i = c.get(8).trim();
            if (!input.threadsIsolated() && ((!h.isEmpty() && !SheetPlatformStatus.threadsLink(h)) || (!i.isEmpty() && !SheetPlatformStatus.facebookLink(i)) ||
                    !Set.of("chưa đăng", "đã đăng").contains(g) || (snapshot.header().get(8).isBlank() && !i.isEmpty()) ||
                    (snapshot.header().get(12).isBlank() && !c.get(12).isBlank()))) {
                blocked++; findings.add(finding(n,body,"BLOCKED","Trạng thái hoặc link H/I hoặc loại media M không rõ ràng")); continue;
            }
            if (!input.threadsIsolated() && !SheetPlatformStatus.threadsEligible(c.get(6),h,i)) {
                skipped++; findings.add(finding(n,body,"SKIPPED","Đã đăng Threads hoặc chưa xác minh được nền tảng đã đăng")); continue;
            }
            if (body.isBlank() || !validDate(c.get(5)) || (snapshot.header().get(12).isBlank() && !c.get(12).isBlank())) {
                blocked++; findings.add(finding(n,body,"BLOCKED","Thiếu nội dung hoặc ngày đăng sai định dạng")); continue;
            }
            if (!contentSeen.add(body.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT))) {
                blocked++; findings.add(finding(n,body,"BLOCKED","Trùng nội dung trong phạm vi tự quét")); continue;
            }
            // Multi Threads allocation requires unique content across the workspace. Never
            // create another Post just because the import metadata account changed.
            Boolean previous = db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM posts p
                    WHERE p.workspace_id=? AND p.content=?
                      AND NOT (? AND public.sheet_post_exclusive_platform(p.id,p.workspace_id,'FACEBOOK_PAGE')))
                    """, Boolean.class, workspace, body, input.threadsIsolated());
            if (Boolean.TRUE.equals(previous)) {
                skipped++; findings.add(finding(n,body,"SKIPPED","Workspace đã có bài cùng nội dung; không tạo bản sao")); continue;
            }
            boolean hasDrive = DriveMediaCenterService.containsDrive(c.get(3),c.get(4));
            try {
                checkMedia(c.get(3),c.get(4),c.get(12),hasDrive);
                if (hasDrive) {
                    if (drive.beginThreadsImport(workspace) == null)
                        throw new IllegalArgumentException("Chưa bật Persistent Mapping");
                    List<String> sources = List.of(c.get(3), c.get(4));
                    long now = System.nanoTime();
                    Long checkedAt = approvedSources.get(sources);
                    if (checkedAt == null || now - checkedAt >= APPROVAL_REUSE_NANOS) {
                        drive.requireApprovedSources(workspace,c.get(3),c.get(4));
                        approvedSources.put(sources, now);
                    }
                }
            } catch (IllegalArgumentException ex) {
                blocked++; findings.add(finding(n,body,"BLOCKED","Media không hợp lệ, nguồn Drive chưa được duyệt hoặc Mapping chưa bật")); continue;
            }
            if (hasDrive) driveRows++;
            selected.add(row);
            findings.add(finding(n,body,"ELIGIBLE",hasDrive ? "Ứng viên DRAFT; sẽ xác minh Mapping khi nhập" : "Ứng viên DRAFT"));
        }
        String fingerprint = fingerprint(workspace, access.userId(), input, snapshot, findings);
        return new Plan(new Preview(input.sheetId(),input.tab(),input.from(),input.to(),selected.size(),skipped,blocked,driveRows,fingerprint,List.copyOf(findings),input.accountIds(),input.threadsIsolated()),List.copyOf(selected));
    }
    private static Finding finding(int row,String body,String status,String detail) {
        int[] snippet=body.codePoints().limit(160).toArray();
        String content=new String(snippet,0,snippet.length);
        return new Finding(row,status,detail,content.length()<body.length()?content+"…":content);
    }
    static void checkMedia(String first, String second, String type, boolean hasDrive) {
        String explicit = type.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("", "IMAGE", "VIDEO", "REEL", "TEXT").contains(explicit)) throw new IllegalArgumentException("Unsupported Threads media type");
        var media = ExcelMediaList.parse(first,second,"");
        if (media.stream().map(ExcelMediaList.Item::sourceUrl).distinct().count() != media.size()) throw new IllegalArgumentException("Duplicate media URL");
        if (media.size() > 20 || (media.isEmpty() && !Set.of("","TEXT").contains(explicit)) || (!media.isEmpty() && "TEXT".equals(explicit)))
            throw new IllegalArgumentException("Invalid Threads media count");
        if (!hasDrive) {
            long videos = media.stream().filter(m -> "VIDEO".equals(m.mediaType())).count();
            if ((videos > 0 && media.size() != 1) || ("IMAGE".equals(explicit) && videos > 0) || (Set.of("VIDEO","REEL").contains(explicit) && videos != 1))
                throw new IllegalArgumentException("Mixed or conflicting media");
        }
    }
    static boolean validDate(String raw) {
        if (raw.isBlank()) return true;
        for (String pattern : List.of("d/M/uuuu","d-M-uuuu","uuuu-MM-dd")) {
            try { LocalDate.parse(raw.trim(),DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT)); return true; }
            catch (RuntimeException ignored) { }
        }
        return false;
    }
    private static List<String> padded(List<String> cells) {
        if (cells.size() > 13) throw bad("Unexpected Sheet columns");
        var result = new ArrayList<String>(13);
        for (int i=0;i<13;i++) result.add(i<cells.size()?Objects.toString(cells.get(i),""):"");
        return List.copyOf(result);
    }
    private static String norm(String value) { return Normalizer.normalize(value.trim().toLowerCase(Locale.ROOT),Normalizer.Form.NFC).replaceAll("\\s+"," "); }
    private static String fingerprint(UUID workspace, UUID user, Input in, Snapshot snapshot, List<Finding> findings) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(workspace.toString(),user.toString(),in.sheetId(),in.tab(),in.account().toString(),in.time().toString(),String.valueOf(in.from()),String.valueOf(in.to()))) hash(digest,value);
            hash(digest,"multi-threads-direct-import-all-rows-v2");
            hash(digest,Boolean.toString(in.threadsIsolated()));
            in.accountIds().forEach(id -> hash(digest,id.toString()));
            snapshot.header().forEach(v -> hash(digest,v));
            for (var row : snapshot.rows()) { hash(digest,String.valueOf(row.rowNumber())); (in.threadsIsolated()?ThreadsIndependentSource.importCells(row.cells()):row.cells()).forEach(v -> hash(digest,v)); }
            for (var f : findings) { hash(digest,String.valueOf(f.rowNumber())); hash(digest,f.status()); hash(digest,f.detail()); }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private static void hash(MessageDigest digest,String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
    }
    private static MultipartFile workbook(Input in,List<String> header,List<GoogleSheetsDto.SheetRow> rows) {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet(in.tab()); var h = sheet.createRow(0);
            int[] columns = {1,2,3,4,5,6,7,8,12};
            for (int col : columns) if (!header.get(col).isBlank()) h.createCell(col).setCellValue(header.get(col));
            for (var source : rows) {
                var target = sheet.createRow(source.rowNumber()-1); // preserve physical Sheet row number
                var cells=in.threadsIsolated()?ThreadsIndependentSource.importCells(source.cells()):source.cells();
                for (int col : columns) if (!header.get(col).isBlank()) target.createCell(col).setCellValue(cells.get(col));
            }
            wb.write(out);
            String fileName = "Google Sheets - " + in.tab() + " - " + in.sheetId().substring(0,8) + " - " + rows.get(0).rowNumber() + "-" + rows.get(rows.size()-1).rowNumber() + ".xlsx";
            return new MemoryFile(fileName,out.toByteArray());
        } catch (IOException ex) { throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,"Cannot prepare Sheet workbook"); }
    }
    private record MemoryFile(String name, byte[] bytes) implements MultipartFile {
        public String getName(){return "file";} public String getOriginalFilename(){return name;}
        public String getContentType(){return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";}
        public boolean isEmpty(){return bytes.length==0;} public long getSize(){return bytes.length;}
        public byte[] getBytes(){return bytes.clone();} public InputStream getInputStream(){return new ByteArrayInputStream(bytes);}
        public void transferTo(File dest) throws IOException { Files.write(dest.toPath(),bytes); }
    }
    private static ApiException bad(String message){return new ApiException(HttpStatus.BAD_REQUEST,message);}
    private static ApiException conflict(String message){return new ApiException(HttpStatus.CONFLICT,message);}
    private static ApiException busy(){return new ApiException(HttpStatus.TOO_MANY_REQUESTS,"Sheet draft import busy");}
    private static ApiException maintenance(){return new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");}
}
