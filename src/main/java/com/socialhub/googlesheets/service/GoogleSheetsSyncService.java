package com.socialhub.googlesheets.service;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.dto.GoogleSheetsSyncDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Periodically mirrors Google Sheet data into staging tables, NOT into publishing tables.
 * Schedule/approval/publish must remain a separate explicitly authorized workflow.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GoogleSheetsSyncService {
    private static final Pattern SHEET_URL = Pattern.compile(
            "^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$"
    );
    private static final Pattern GID = Pattern.compile("(?:[?#&])gid=([0-9]+)");
    private static final int PAGE_SIZE = 200;
    private static final int MAX_DATA_ROWS = 10_000;

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final GoogleSheetsPreviewService sheets;

    @Value("${app.google-sheets.auto-sync-worker-enabled:false}")
    private boolean workerEnabled;

    private record Config(UUID id, UUID workspaceId, String url, String spreadsheetId,
                          String tabGid, String tabName, boolean threadsIsolated) {
    }

    private record Entry(int number, String content, String topic, String image1, String image2,
                         String date, String status, String publishedUrl, String hash, boolean eligible) {
    }

    public GoogleSheetsSyncDto.Connection connect(UUID workspaceId, GoogleSheetsSyncDto.ConnectRequest req) {
        String url = req.spreadsheetUrl().trim();
        if (url.length() > 2048) throw bad("Google Sheet URL too long");
        Matcher m = SHEET_URL.matcher(url);
        if (!m.matches()) throw bad("Invalid Google Sheets URL");
        String id = m.group(1);
        Matcher gm = GID.matcher(url);
        String gid = gm.find() ? gm.group(1) : "0";
        while (gm.find()) if (!gid.equals(gm.group(1))) throw bad("Conflicting Sheet gid");
        String tab = req.tabName() == null || req.tabName().isBlank() ? null : req.tabName().trim();
        if (tab != null && (tab.length() > 80 || tab.contains("'") || tab.contains("\\n") || tab.contains("\\r"))) {
            throw bad("tabName must be a valid tab label without apostrophes; max 80 characters");
        }
        // Validate credentials, access and the tab before persisting the connection.
        sheets.preview(workspaceId, new GoogleSheetsDto.PreviewRequest(url, range(tab, 1, 2)));
        boolean independent = Boolean.TRUE.equals(req.threadsIsolated());
        if (independent && (tab == null || tab.isBlank())) throw bad("Specify an exact Sheet tab first");
        if (tab != null) sheets.gridBounds(workspaceId, url, tab, gid);
        // New connection mode never changes an existing connection or enables writing.
        return Objects.requireNonNull(transaction.execute(tx -> {
            Boolean acquired = db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))", Boolean.class, "sheet-draft:" + workspaceId);
            if (!Boolean.TRUE.equals(acquired)) throw new ApiException(HttpStatus.CONFLICT, "Sheet import in progress");
            if (independent) {
                Boolean legacyThreads = db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM google_sheet_connections c
                      JOIN google_sheet_import_links l ON l.connection_id=c.id
                      JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=c.workspace_id
                      LEFT JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=c.workspace_id
                      WHERE c.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=? AND NOT c.threads_isolated
                        AND a.platform IS DISTINCT FROM 'FACEBOOK_PAGE')
                    """, Boolean.class, workspaceId, id, gid);
                if (Boolean.TRUE.equals(legacyThreads)) throw new ApiException(HttpStatus.CONFLICT,
                        "Existing legacy Threads or unknown import requires review before creating independent mode");
            }
            db.update("""
                    INSERT INTO google_sheet_connections(id,workspace_id,spreadsheet_id,tab_gid,tab_name,spreadsheet_url,auto_sync,threads_isolated)
                    VALUES (?,?,?,?,?,?,false,?)
                    ON CONFLICT (workspace_id,spreadsheet_id,tab_gid,threads_isolated) DO NOTHING
                    """, UUID.randomUUID(), workspaceId, id, gid, tab, url, independent);
            UUID existing = db.queryForObject("""
                    SELECT id FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=? AND threads_isolated=?
                    """, UUID.class, workspaceId, id, gid, independent);
            var connection = getConnection(workspaceId, Objects.requireNonNull(existing));
            if (tab != null && !tab.equals(connection.tabName())) throw new ApiException(HttpStatus.CONFLICT,"Saved tab name differs from requested tab");
            return connection;
        }));
    }

    /** Explicit opt-in; cannot convert an already used connection. No remote writes. */
    public GoogleSheetsSyncDto.Connection activateIndependentThreads(UUID workspaceId, UUID connectionId) {
        Config before = config(workspaceId, connectionId);
        if (before.threadsIsolated()) return getConnection(workspaceId, connectionId);
        if (before.tabName() == null || before.tabName().isBlank()) throw bad("Specify an exact Sheet tab first");
        sheets.gridBounds(before.workspaceId(), before.url(), before.tabName(), before.tabGid());
        return Objects.requireNonNull(transaction.execute(tx -> {
            Boolean acquired = db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))", Boolean.class, "sheet-draft:" + workspaceId);
            if (!Boolean.TRUE.equals(acquired)) throw new ApiException(HttpStatus.CONFLICT, "Sheet import in progress");
            var locked = db.query("SELECT threads_isolated FROM google_sheet_connections WHERE workspace_id=? AND id=? FOR UPDATE",
                    (rs,n) -> rs.getBoolean(1), workspaceId, connectionId);
            if (locked.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Sheet connection not found");
            if (locked.getFirst()) return getConnection(workspaceId, connectionId);
            Boolean sibling = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections c
                  JOIN google_sheet_connections s ON s.workspace_id=c.workspace_id AND s.spreadsheet_id=c.spreadsheet_id AND s.tab_gid=c.tab_gid
                  WHERE c.id=? AND c.workspace_id=? AND s.threads_isolated)
                """, Boolean.class, connectionId, workspaceId);
            if (Boolean.TRUE.equals(sibling)) throw new ApiException(HttpStatus.CONFLICT,
                    "Independent Threads connection already exists; select it without converting the Facebook connection");
            Boolean used = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_import_links WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM threads_sheet_auto_runs WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM confirmed_link_sync WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM fanpage_pilot_control WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM fanpage_auto_start WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM fanpage_media_preparations WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM group_sheet_auto_runs WHERE connection_id=?)
                    OR EXISTS(SELECT 1 FROM group_sheet_writeback_targets WHERE connection_id=?)
                """, Boolean.class, connectionId,connectionId,connectionId,connectionId,connectionId,connectionId,connectionId,connectionId);
            if (!Boolean.FALSE.equals(used)) throw new ApiException(HttpStatus.CONFLICT,
                    "Cannot change mode of an existing linked or running Sheet connection");
            db.update("""
                UPDATE google_sheet_connections SET threads_isolated=true,writeback_enabled=false,
                  auto_sync=false,sync_status='NEW',last_synced_at=null,last_error=null,updated_at=now()
                WHERE workspace_id=? AND id=?
                """, workspaceId, connectionId);
            return getConnection(workspaceId, connectionId);
        }));
    }

    public List<GoogleSheetsSyncDto.Connection> list(UUID workspaceId) {
        return db.query("""
                SELECT * FROM google_sheet_connections WHERE workspace_id=? ORDER BY created_at DESC
                """, (rs, i) -> view(rs), workspaceId);
    }

    public GoogleSheetsSyncDto.Connection setAutoSync(UUID workspaceId, UUID connectionId, boolean enabled) {
        Config cfg = config(workspaceId, connectionId);
        if (enabled) {
            String state = db.queryForObject("SELECT sync_status FROM google_sheet_connections WHERE id=?", String.class, cfg.id());
            if (!"SYNCED".equals(state)) throw bad("Run a successful manual sync before enabling automatic sync");
        }
        db.update("UPDATE google_sheet_connections SET auto_sync=?,updated_at=now() WHERE id=? AND workspace_id=?",
                enabled, connectionId, workspaceId);
        return getConnection(workspaceId, connectionId);
    }

    public List<GoogleSheetsSyncDto.StagedRow> rows(UUID workspaceId, UUID connectionId, int limit, int offset) {
        Config cfg = config(workspaceId, connectionId);
        if (limit < 1 || limit > 200 || offset < 0) throw bad("limit must be 1..200 and offset >= 0");
        if (cfg.threadsIsolated()) return db.query("""
                SELECT s.source_row_number,s.content,s.topic,s.image_1,s.image_2,s.source_publish_date,
                       CASE WHEN own_result.status='PUBLISHED' THEN 'Đã đăng'
                            WHEN own_result.status IN ('PENDING','PROCESSING') THEN 'Đã có lịch'
                            WHEN own_result.status IS NOT NULL THEN 'Cần kiểm tra'
                            WHEN own_result.post_id IS NOT NULL THEN 'Đã nhập'
                            ELSE 'Chưa đăng' END,
                       CASE WHEN own_result.status='PUBLISHED' THEN own_result.published_url ELSE NULL END,
                       own_result.post_id IS NULL AND btrim(s.content)<>'' AND s.present_in_sheet, s.present_in_sheet
                FROM google_sheet_staged_rows s
                JOIN google_sheet_connections gc ON gc.id=s.connection_id AND gc.workspace_id=? AND gc.threads_isolated AND gc.sync_status='SYNCED'
                LEFT JOIN LATERAL (
                    SELECT p.id AS post_id,j.status,j.published_url
                    FROM posts p LEFT JOIN LATERAL (
                        SELECT job.status,job.published_url,job.id FROM publishing_jobs job
                        JOIN social_accounts a ON a.id=job.social_account_id AND a.workspace_id=p.workspace_id AND a.platform='THREADS'
                        WHERE job.post_id=p.id
                        ORDER BY (job.status='PUBLISHED') DESC,job.id LIMIT 1
                    ) j ON true
                    WHERE p.workspace_id=gc.workspace_id AND p.content=s.content
                      AND NOT public.sheet_post_exclusive_platform(p.id,p.workspace_id,'FACEBOOK_PAGE')
                    ORDER BY (j.status='PUBLISHED') DESC NULLS LAST,p.id LIMIT 1
                ) own_result ON true
                WHERE s.connection_id=? ORDER BY s.source_row_number LIMIT ? OFFSET ?
                """, (rs,i) -> new GoogleSheetsSyncDto.StagedRow(rs.getInt(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getBoolean(9),rs.getBoolean(10)),workspaceId,connectionId,limit,offset);
        return db.query("""
                SELECT source_row_number,content,topic,image_1,image_2,source_publish_date,
                       source_status,source_published_url,publish_eligible,present_in_sheet
                FROM google_sheet_staged_rows WHERE connection_id=? ORDER BY source_row_number LIMIT ? OFFSET ?
                """, (rs, i) -> new GoogleSheetsSyncDto.StagedRow(
                rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getBoolean(10)
        ), connectionId, limit, offset);
    }

    public GoogleSheetsSyncDto.SyncResult syncNow(UUID workspaceId, UUID connectionId) {
        return sync(config(workspaceId, connectionId));
    }

    @Scheduled(fixedDelayString = "${app.google-sheets.sync-delay-ms:300000}",
            initialDelayString = "${app.google-sheets.sync-initial-delay-ms:30000}")
    public void scheduledSync() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if (!workerEnabled) return;
            // One local process: serialize manual / scheduled invocations with a JVM lock.
            // For multi-instance deployments, keep only one worker and use a DB advisory lock.
            List<Config> configs = db.query("""
                    SELECT id,workspace_id,spreadsheet_url,spreadsheet_id,tab_gid,tab_name,threads_isolated
                    FROM google_sheet_connections WHERE auto_sync=true ORDER BY created_at
                    """, (rs, i) -> new Config(
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                    rs.getString(4), rs.getString(5), rs.getString(6), rs.getBoolean(7)
            ));
            for (Config cfg : configs) {
                try {
                    sync(cfg);
                } catch (RuntimeException ex) {
                    log.warn("[SHEETS SYNC] connection={} failed: {}", cfg.id(), ex.getMessage());
                }
            }
        }
    }

    private synchronized GoogleSheetsSyncDto.SyncResult sync(Config cfg) {
        final List<Entry> staged = fetch(cfg);
        return Objects.requireNonNull(transaction.execute(tx -> {
            // Prevent a stale legacy fetch from overwriting the new mode's staged snapshot.
            var modes = db.query("SELECT threads_isolated FROM google_sheet_connections WHERE id=? AND workspace_id=? FOR UPDATE",
                    (rs,n)->rs.getBoolean(1),cfg.id(),cfg.workspaceId());
            if (modes.size()!=1 || modes.getFirst()!=cfg.threadsIsolated())
                throw new ApiException(HttpStatus.CONFLICT,"Sheet mode changed; sync again");
            // All DB mutations are atomic; failed reads never invalidate existing staged data.
            int inserted = 0, updated = 0, unchanged = 0, excluded = 0;
            for (Entry r : staged) {
                if (cfg.threadsIsolated() ? r.content().isBlank() : !r.eligible()) excluded++;
                int changed = db.update("""
                                INSERT INTO google_sheet_staged_rows(
                                  connection_id,source_row_number,content,topic,image_1,image_2,
                                  source_publish_date,source_status,source_published_url,row_hash,publish_eligible,
                                  present_in_sheet,first_seen_at,last_seen_at,updated_at)
                                VALUES(?,?,?,?,?,?,?,?,?,?,?,true,now(),now(),now())
                                ON CONFLICT(connection_id,source_row_number) DO NOTHING
                                """, cfg.id(), r.number(), r.content(), r.topic(), r.image1(), r.image2(),
                        r.date(), r.status(), r.publishedUrl(), r.hash(), r.eligible());
                if (changed == 1) {
                    inserted++;
                    continue;
                }
                changed = db.update("""
                                UPDATE google_sheet_staged_rows
                                SET content=?,topic=?,image_1=?,image_2=?,source_publish_date=?,
                                    source_status=?,source_published_url=?,row_hash=?,publish_eligible=?,
                                    present_in_sheet=true,last_seen_at=now(),updated_at=now()
                                WHERE connection_id=? AND source_row_number=?
                                  AND (row_hash IS DISTINCT FROM ? OR source_status IS DISTINCT FROM ?
                                       OR publish_eligible IS DISTINCT FROM ? OR source_published_url IS DISTINCT FROM ? OR present_in_sheet=false)
                                """, r.content(), r.topic(), r.image1(), r.image2(), r.date(), r.status(), r.publishedUrl(),
                        r.hash(), r.eligible(), cfg.id(), r.number(), r.hash(), r.status(), r.eligible(), r.publishedUrl());
                if (changed == 1) updated++;
                else unchanged++;
            }
            // A completely read sheet is authoritative about presence; no hard deletion.
            int missing;
            if (staged.isEmpty()) {
                missing = db.update("""
                        UPDATE google_sheet_staged_rows SET present_in_sheet=false,updated_at=now()
                        WHERE connection_id=? AND present_in_sheet=true
                        """, cfg.id());
            } else {
                int[] numbers = staged.stream().mapToInt(Entry::number).toArray();
                // Explicitly mark absence only for rows missing from the complete snapshot.
                missing = db.update("""
                        UPDATE google_sheet_staged_rows SET present_in_sheet=false,updated_at=now()
                        WHERE connection_id=? AND present_in_sheet=true
                          AND NOT (source_row_number = ANY (?))
                        """, ps -> {
                    ps.setObject(1, cfg.id());
                    java.sql.Array array = ps.getConnection().createArrayOf("integer", Arrays.stream(numbers).boxed().toArray());
                    ps.setArray(2, array);
                });
            }
            db.update("""
                    UPDATE google_sheet_connections SET sync_status='SYNCED',last_error=null,
                      last_synced_at=now(),updated_at=now() WHERE id=?
                    """, cfg.id());
            return new GoogleSheetsSyncDto.SyncResult(cfg.id(), staged.size(), inserted,
                    updated, unchanged, excluded, missing, "SYNCED");
        }));
    }

    private List<Entry> fetch(Config cfg) {
        List<Entry> data = new ArrayList<>();
        int last = MAX_DATA_ROWS + 1;
        String lastColumn="I";
        boolean headerSeen=false;
        if (cfg.threadsIsolated()) {
            var bounds = sheets.gridBounds(cfg.workspaceId(), cfg.url(),cfg.tabName(),cfg.tabGid());
            last = Math.min(2000,bounds.rowCount());
            if (bounds.columnCount()<8) throw bad("Sheet must contain columns A:H");
            if (bounds.columnCount()==8) lastColumn="H";
        }
        for (int start = 1; start <= last; start += PAGE_SIZE) {
            int end = Math.min(last, start + PAGE_SIZE - 1);
            String requested=range(cfg.tabName(),start,end);
            if (cfg.threadsIsolated() && "H".equals(lastColumn)) requested=requested.replace(":I",":H");
            var resp = sheets.preview(cfg.workspaceId(), new GoogleSheetsDto.PreviewRequest(cfg.url(), requested));
            if (cfg.threadsIsolated() && (!cfg.spreadsheetId().equals(resp.spreadsheetId()) || resp.returnedRows()!=resp.rows().size())) throw bad("Unexpected Sheet response");
            for (var row : resp.rows()) {
                if (row.rowNumber() == 1) {
                    assertHeaders(row.cells());
                    headerSeen=true;
                    continue;
                }
                if (row.rowNumber() > MAX_DATA_ROWS + 1) throw bad("Google Sheet exceeds 10000 data rows");
                List<String> c = row.cells();
                if (c.stream().allMatch(String::isBlank)) continue;
                String content = cell(c, 1), topic = cell(c, 2), im1 = cell(c, 3), im2 = cell(c, 4);
                String date = cell(c, 5), state = cell(c, 6), published = cell(c, 7);
                String facebook = cell(c, 8);
                boolean eligible = SheetPlatformStatus.threadsEligible(state, published, facebook) && !content.isBlank();
                String hash = sha(cfg.threadsIsolated()
                        ? ThreadsIndependentSource.hashInput(content,topic,im1,im2,date)
                        : String.join("\u001F", content, topic, im1, im2, date,
                        SheetPlatformStatus.threadsHashStatus(state, published, facebook), published));
                data.add(new Entry(row.rowNumber(), content, topic, im1, im2, date, state, published, hash, eligible));
            }
            // The values API may trim trailing blank rows but preserves leading positions within the range.
            if (!cfg.threadsIsolated() && resp.returnedRows() < end - start + 1) break;
        }
        if (cfg.threadsIsolated() && !headerSeen) throw bad("Missing Sheet header");
        return data;
    }

    private static void assertHeaders(List<String> cells) {
        String facebook = normalize(cell(cells, 8));
        if (!facebook.isBlank() && !"link facebook".equals(facebook))
            throw bad("Unexpected Google Sheets column I; verify header");
        String[] needed = {"noi dung", "topic", "anh 1", "anh 2", "ngay dang", "trang thai", "link bai da dang"};
        for (int i = 0; i < needed.length; i++) {
            if (!normalize(cell(cells, i + 1)).equals(needed[i])) {
                throw bad("Unexpected Google Sheets columns at " + (char) ('B' + i) + "; verify B1:H1");
            }
        }
    }

    private Config config(UUID workspaceId, UUID id) {
        var found = db.query("""
                SELECT id,workspace_id,spreadsheet_url,spreadsheet_id,tab_gid,tab_name,threads_isolated
                FROM google_sheet_connections WHERE workspace_id=? AND id=?
                """, (rs, i) -> new Config(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getBoolean(7)), workspaceId, id);
        if (found.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Google Sheet connection not found");
        return found.getFirst();
    }

    private GoogleSheetsSyncDto.Connection getConnection(UUID workspaceId, UUID id) {
        var found = db.query("SELECT * FROM google_sheet_connections WHERE workspace_id=? AND id=?",
                (rs, i) -> view(rs), workspaceId, id);
        if (found.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Google Sheet connection not found");
        return found.getFirst();
    }

    private static GoogleSheetsSyncDto.Connection view(java.sql.ResultSet rs) throws java.sql.SQLException {
        var last = rs.getTimestamp("last_synced_at");
        return new GoogleSheetsSyncDto.Connection(rs.getObject("id", UUID.class),
                rs.getObject("workspace_id", UUID.class), rs.getString("spreadsheet_id"),
                rs.getString("tab_gid"), rs.getString("tab_name"), rs.getBoolean("auto_sync"),
                rs.getString("sync_status"), last == null ? null : last.toInstant().toString(), rs.getString("last_error"), rs.getBoolean("threads_isolated"));
    }

    private static String range(String tab, int start, int end) {
        return (tab == null ? "" : "'" + tab + "'!") + "A" + start + ":I" + end;
    }

    private static String cell(List<String> c, int idx) {
        return idx < c.size() ? c.get(idx).trim() : "";
    }

    private static String normalize(String value) {
        String n = Normalizer.normalize(value == null ? "" : value.trim(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replace('đ', 'd').replaceAll("\\s+", " ");
        return n;
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException bad(String s) {
        return new ApiException(HttpStatus.BAD_REQUEST, s);
    }
}
