package com.socialhub.publishingjob.bulk.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;
import java.util.Set;
import java.util.HashSet;

/**
 * Opt-in single authorized Page scope. A persisted approved run is required.
 */
public final class FanpageSheetRunScope {
    private FanpageSheetRunScope() {
    }

    public record Scope(UUID workspace, Set<String> pages) {
        public Scope {
            pages = Set.copyOf(pages);
        }

        public Scope(UUID workspace, String page) {
            this(workspace, Set.of(page));
        }

        public String page() {
            return pages.size() == 1 ? pages.iterator().next() : null;
        }

        public boolean allows(String page) {
            return page != null && pages.contains(page);
        }

        String csv() {
            return String.join(",", pages);
        }
    }

    /**
     * The tab's explicitly linked imports, not every Page in the deployment.
     */
    public static Scope forConnection(JdbcTemplate db, String workspace, String page, UUID w, UUID c) {
        if (!automatic(workspace, page)) {
            Scope fixed = parse(workspace, page);
            return fixed != null && fixed.workspace().equals(w) ? fixed : null;
        }
        var mapped = db.query("""
                SELECT DISTINCT a.external_account_id, a.status, a.platform
                FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                LEFT JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                """, (r, n) -> {
            String id = r.getString(1);
            return id != null && id.matches("[0-9]{1,32}") && "CONNECTED".equals(r.getString(2))
                    && "FACEBOOK_PAGE".equals(r.getString(3)) ? id : "";
        }, w, c);
        if (!mapped.isEmpty()) return mapped.contains("") ? null : new Scope(w, new HashSet<>(mapped));
        // Backwards compatibility for a fresh one-Page acceptance tab only.
        var single = db.query("SELECT external_account_id FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE' AND status='CONNECTED' ORDER BY id LIMIT 2", (r, n) -> r.getString(1), w);
        return single.size() == 1 ? parse(w.toString(), single.getFirst()) : null;
    }

    public static Scope forActiveRun(JdbcTemplate db, String workspace, String page) {
        if (!automatic(workspace, page)) return parse(workspace, page);
        record Target(UUID w, UUID c) {
        }
        var targets = db.query("SELECT workspace_id,connection_id FROM fanpage_pilot_control WHERE enabled LIMIT 2",
                (r, n) -> new Target(r.getObject(1, UUID.class), r.getObject(2, UUID.class)));
        return targets.size() == 1 ? forConnection(db, workspace, page, targets.getFirst().w(), targets.getFirst().c()) : null;
    }

    public static Scope parse(String workspace, String page) {
        try {
            if (page == null || !page.trim().matches("[0-9]{1,32}")) return null;
            return new Scope(UUID.fromString(workspace.trim()), page.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Optional manual scope is retained. With both settings blank, only an unambiguous
     * single CONNECTED Page in the deployment is eligible. Never guess between Pages.
     */
    public static boolean automatic(String workspace, String page) {
        return (workspace == null || workspace.isBlank()) && (page == null || page.isBlank());
    }

    public static Scope resolve(JdbcTemplate db, String workspace, String page) {
        if (!automatic(workspace, page)) return parse(workspace, page);
        var rows = db.query("""
                SELECT workspace_id, external_account_id FROM social_accounts
                WHERE platform='FACEBOOK_PAGE' AND status='CONNECTED'
                ORDER BY id LIMIT 2
                """, (r, n) -> {
            UUID w = r.getObject(1, UUID.class);
            return w == null ? null : parse(w.toString(), r.getString(2));
        });
        return rows.size() == 1 ? rows.getFirst() : null;
    }

    public static void lock(JdbcTemplate db) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Sheet run transaction required");
        db.query("SELECT pg_advisory_xact_lock(830154371)", (r, n) -> 1);
    }

    public static boolean jobInScope(JdbcTemplate db, Scope scope, UUID job) {
        return scope != null && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
                JOIN social_accounts a ON a.id=j.social_account_id
                WHERE j.id=? AND p.workspace_id=? AND a.workspace_id=p.workspace_id
                  AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND a.external_account_id=ANY(string_to_array(?, ','))
                  AND NOT EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=p.id AND m.media_type IS DISTINCT FROM 'IMAGE'))
                """, Boolean.class, job, scope.workspace(), scope.csv()));
    }

    public static boolean runInScope(JdbcTemplate db, Scope scope, UUID run) {
        if (scope == null || run == null) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM facebook_bulk_runs br WHERE br.id=? AND br.workspace_id=?
                  AND (SELECT COUNT(*) FROM facebook_bulk_run_jobs b WHERE b.bulk_run_id=br.id) BETWEEN 1 AND 100
                  AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b
                    LEFT JOIN publishing_jobs j ON j.id=b.publishing_job_id LEFT JOIN posts p ON p.id=j.post_id
                    LEFT JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE b.bulk_run_id=br.id AND (p.workspace_id IS DISTINCT FROM br.workspace_id
                      OR a.workspace_id IS DISTINCT FROM br.workspace_id OR a.platform IS DISTINCT FROM 'FACEBOOK_PAGE' OR a.status IS DISTINCT FROM 'CONNECTED'
                      OR a.external_account_id IS NULL OR NOT (a.external_account_id=ANY(string_to_array(?, ','))) OR EXISTS(SELECT 1 FROM post_media m
                         WHERE m.post_id=p.id AND m.media_type IS DISTINCT FROM 'IMAGE'))))
                """, Boolean.class, run, scope.workspace(), scope.csv()));
    }

    public static UUID active(JdbcTemplate db, Scope scope) {
        if (scope == null) return null;
        var rows = db.query("SELECT run_id FROM fanpage_pilot_control WHERE enabled ORDER BY run_id LIMIT 2",
                (r, n) -> r.getObject(1, UUID.class));
        return rows.size() == 1 && runInScope(db, scope, rows.getFirst()) ? rows.getFirst() : null;
    }

    public static boolean otherEnabled(JdbcTemplate db, UUID run) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM fanpage_pilot_control WHERE enabled AND (CAST(? AS uuid) IS NULL OR run_id<>?))
                """, Boolean.class, run, run));
    }
}
