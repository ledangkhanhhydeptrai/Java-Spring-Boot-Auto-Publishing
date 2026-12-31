package com.socialhub.threads;

import com.socialhub.security.AccessService;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThreadsAccountHealthAlertControllerTest {
    @Test void mapsExactIssuerAndPreservesStateAndAuthorizationScope() {
        UUID actor = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        OffsetDateTime changed = OffsetDateTime.parse("2026-12-31T03:00:00Z");
        var apps = new ThreadsAppRegistry("101", "test-primary", "202", "test-secondary", "101", "202");
        AccessService access = new AccessService(null, null) {
            @Override public UUID userId() { return actor; }
        };
        String[] issuers = {"101", "202", null, "303", "invalid"};
        String[] states = {"AUTH_INVALID", "ACTIVITY_RESTRICTED", "TOKEN_MISSING", "RECOVERED", "TOKEN_EXPIRED"};
        JdbcTemplate db = new JdbcTemplate() {
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                assertEquals(1, args.length);
                assertEquals(actor, args[0]);
                assertTrue(sql.contains("a.threads_oauth_app_id"));
                assertTrue(sql.contains("m.user_id=? AND m.role IN ('OWNER','ADMIN')"));
                assertTrue(sql.contains("a.platform='THREADS' AND a.status='CONNECTED'"));
                assertTrue(sql.contains("state='RECOVERED' AND changed_at>=now()-interval '24 hours'"));
                assertTrue(sql.contains("h.state='ACCESS_DENIED' AND h.provider_subcode='2207051'"));
                List<T> out = new ArrayList<>();
                for (int i = 0; i < issuers.length; i++) {
                    final int index = i;
                    UUID account = UUID.randomUUID();
                    ResultSet rs = (ResultSet) Proxy.newProxyInstance(
                        ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                        (proxy, method, parameters) -> switch ((String) parameters[0]) {
                            case "workspace_id" -> workspace;
                            case "workspace_name" -> "Test workspace";
                            case "account_id" -> account;
                            case "display_name" -> "Example";
                            case "state" -> states[index];
                            case "http_status" -> index == 1 ? 403 : null;
                            case "provider_code" -> index == 1 ? "10" : null;
                            case "provider_subcode" -> index == 1 ? "2207051" : null;
                            case "changed_at" -> changed;
                            case "threads_oauth_app_id" -> issuers[index];
                            default -> throw new AssertionError("Unexpected SQL column " + parameters[0]);
                        });
                    try { out.add(mapper.mapRow(rs, index)); }
                    catch (SQLException e) { throw new AssertionError(e); }
                }
                return out;
            }
        };
        var alerts = new ThreadsAccountHealthAlertController(db, access, null, apps).alerts();
        assertEquals(5, alerts.size());
        assertEquals("101", alerts.get(0).appId());
        assertEquals("Primary", alerts.get(0).appName());
        // A quarantined app remains attached to its original issuer, with no change to the hold.
        assertEquals("202", alerts.get(1).appId());
        assertEquals("Secondary", alerts.get(1).appName());
        assertEquals("2207051", alerts.get(1).providerSubcode());
        assertEquals(null, alerts.get(2).appId());
        assertEquals(null, alerts.get(2).appName());
        assertEquals("303", alerts.get(3).appId());
        assertEquals(null, alerts.get(3).appName());
        assertEquals(null, alerts.get(4).appId());
        for (int i = 0; i < states.length; i++) {
            assertEquals(states[i], alerts.get(i).state());
            assertEquals(workspace, alerts.get(i).workspaceId());
            assertEquals(changed, alerts.get(i).changedAt());
        }
        assertEquals(4L, alerts.stream().filter(a -> !"RECOVERED".equals(a.state())).count());
    }
}
