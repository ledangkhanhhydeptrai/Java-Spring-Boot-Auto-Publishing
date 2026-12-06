package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.ConfirmedLinkSyncService;
import com.socialhub.security.AccessService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@ConditionalOnProperty(prefix = "app.runtime", name = "role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/confirmed-link-sync")
public class ConfirmedLinkSyncController {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private final AccessService access;
    private final ConfirmedLinkSyncService sync;
    private final JdbcTemplate db;

    public ConfirmedLinkSyncController(AccessService access, ConfirmedLinkSyncService sync, JdbcTemplate db) {
        this.access = access;
        this.sync = sync;
        this.db = db;
    }

    public record Request(String spreadsheetUrl) {
    }

    private UUID resolve(UUID w, Request request) {
        access.admin(w);
        if (request == null || request.spreadsheetUrl() == null || request.spreadsheetUrl().length() > 2048)
            throw invalid();
        String url = request.spreadsheetUrl().trim();
        var m = URL.matcher(url);
        var g = GID.matcher(url);
        if (!m.matches() || !g.find()) throw invalid();
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw invalid();
        // Resolve even when not SYNCED: the admin must still be able to pause a previously enabled connection.
        var rows = db.query("SELECT id FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=? AND NOT threads_isolated",
                (r, n) -> r.getObject(1, UUID.class), w, m.group(1), gid);
        if (rows.size() != 1)
            throw new ApiException(HttpStatus.CONFLICT, "Không tìm thấy một kết nối Sheet duy nhất trong workspace.");
        return rows.getFirst();
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "Dán link Google Sheets có gid của tab.");
    }

    @PostMapping("/status")
    public ConfirmedLinkSyncService.Status status(@PathVariable UUID workspaceId, @RequestBody Request request) {
        return sync.status(workspaceId, resolve(workspaceId, request));
    }

    @PostMapping("/start")
    public ConfirmedLinkSyncService.Status start(@PathVariable UUID workspaceId, @RequestBody Request request) {
        return sync.set(workspaceId, resolve(workspaceId, request), true);
    }

    @PostMapping("/pause")
    public ConfirmedLinkSyncService.Status pause(@PathVariable UUID workspaceId, @RequestBody Request request) {
        return sync.set(workspaceId, resolve(workspaceId, request), false);
    }
}
