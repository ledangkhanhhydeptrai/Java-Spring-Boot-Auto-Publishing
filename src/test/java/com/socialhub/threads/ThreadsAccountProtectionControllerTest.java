package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.time.OffsetDateTime;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import com.socialhub.security.AccessService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ThreadsAccountProtectionControllerTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-20T12:00:00Z");
    private static final OffsetDateTime OLD = NOW.minusDays(2);
    private static final OffsetDateTime INCIDENT = NOW.minusDays(1);

    private static String state(String status, boolean token, OffsetDateTime expiry, String incident,
                                OffsetDateTime changed, OffsetDateTime connected) {
        return ThreadsAccountProtectionController.classify(status,token,expiry,incident,changed,connected,NOW);
    }

    @Test void issuerIsStoredProvenanceOnly() {
        var apps = new ThreadsAppRegistry("101", "test-primary-secret", "202",
                "test-secondary-secret", "101", "202");
        assertEquals(new ThreadsAccountProtectionController.Issuer(null, null),
                ThreadsAccountProtectionController.issuer(null, apps));
        assertEquals(new ThreadsAccountProtectionController.Issuer(null, null),
                ThreadsAccountProtectionController.issuer("bad", apps));
        assertEquals(new ThreadsAccountProtectionController.Issuer("101", "Primary"),
                ThreadsAccountProtectionController.issuer("101", apps));
        // A quarantined app remains visible as its original issuer.
        assertEquals(new ThreadsAccountProtectionController.Issuer("202", "Secondary"),
                ThreadsAccountProtectionController.issuer("202", apps));
        assertEquals(new ThreadsAccountProtectionController.Issuer("303", null),
                ThreadsAccountProtectionController.issuer("303", apps));
    }

    @Test void snapshotProjectsIssuerWithoutChangingActorScopeOrHold() {
        UUID actor = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        var apps = new ThreadsAppRegistry("101", "test-primary-secret", "202",
                "test-secondary-secret", "101", "202");
        AccessService access = new AccessService(null, null) {
            @Override public UUID userId() { return actor; }
        };
        JdbcTemplate db = new JdbcTemplate() {
            @Override public <T> T queryForObject(String sql, Class<T> type) {
                assertEquals("SELECT transaction_timestamp()", sql);
                return type.cast(NOW);
            }
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                assertEquals(actor, args[0]);
                assertEquals(1, args.length);
                assertEquals(true, sql.contains("a.threads_oauth_app_id"));
                assertEquals(true, sql.contains("WHERE m.user_id=? AND m.role IN ('OWNER','ADMIN')"));
                assertEquals(true, sql.contains("a.platform='THREADS'"));
                List<T> result = new ArrayList<>();
                for (String id : new String[]{null, "202", "303"}) {
                    UUID account = UUID.randomUUID();
                    ResultSet rs = (ResultSet) Proxy.newProxyInstance(
                        ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                        (proxy, method, parameters) -> switch ((String) parameters[0]) {
                            case "workspace_id" -> workspace;
                            case "workspace_name" -> "Test";
                            case "account_id" -> account;
                            case "display_name" -> "Example account";
                            case "brand_name" -> null;
                            case "connection_status" -> "CONNECTED";
                            case "incident_state" -> "ACCESS_DENIED";
                            case "provider_subcode" -> "2207051";
                            case "provider_code" -> "10";
                            case "http_status" -> 403;
                            case "last_connected_at" -> OLD;
                            case "incident_at" -> INCIDENT;
                            case "token_expires_at" -> NOW.plusDays(1);
                            case "has_token" -> true;
                            case "threads_oauth_app_id" -> id;
                            default -> throw new AssertionError("Unexpected SQL column " + parameters[0]);
                        });
                    try { result.add(mapper.mapRow(rs, result.size())); }
                    catch (SQLException e) { throw new AssertionError(e); }
                }
                return result;
            }
        };
        var snapshot = new ThreadsAccountProtectionController(db, access, apps).protection();
        assertEquals(NOW, snapshot.snapshotAt());
        assertEquals(3, snapshot.accounts().size());
        assertEquals(null, snapshot.accounts().get(0).appId());
        assertEquals("202", snapshot.accounts().get(1).appId());
        assertEquals("Secondary", snapshot.accounts().get(1).appName());
        assertEquals("303", snapshot.accounts().get(2).appId());
        assertEquals(null, snapshot.accounts().get(2).appName());
        for (var row : snapshot.accounts()) assertEquals("ACTIVITY_RESTRICTED", row.protectionState());
    }

    @Test void tokenAndConnectionGuardsHavePriority() {
        assertEquals("NOT_CONNECTED",state("DISCONNECTED",true,NOW.plusDays(1),"AUTH_INVALID",INCIDENT,OLD));
        assertEquals("TOKEN_EXPIRED",state("EXPIRED",true,NOW.plusDays(1),null,null,OLD));
        assertEquals("TOKEN_MISSING",state("CONNECTED",false,NOW.plusDays(1),"AUTH_INVALID",INCIDENT,OLD));
        assertEquals("TOKEN_EXPIRY_UNKNOWN",state("CONNECTED",true,null,null,null,OLD));
        assertEquals("TOKEN_EXPIRED",state("CONNECTED",true,NOW,"RECOVERED",INCIDENT,OLD));
    }

    @Test void activityHoldTakesPriorityOverTokenAndReconnect() {
        for (String status : new String[]{"CONNECTED","DISCONNECTED","EXPIRED"}) {
            assertEquals("ACTIVITY_RESTRICTED",ThreadsAccountProtectionController.classify(
                status,false,null,"ACCESS_DENIED","2207051",INCIDENT,NOW,NOW));
        }
        assertEquals("REAUTH_PENDING",ThreadsAccountProtectionController.classify(
            "CONNECTED",true,NOW.plusDays(1),"ACCESS_DENIED","0",INCIDENT,NOW,NOW));
    }

    @Test void newerOauthDoesNotCountAsRecoveredUntilVerified() {
        assertEquals("AUTH_INVALID",state("CONNECTED",true,NOW.plusDays(1),"AUTH_INVALID",INCIDENT,OLD));
        assertEquals("ACCESS_DENIED",state("CONNECTED",true,NOW.plusDays(1),"ACCESS_DENIED",INCIDENT,INCIDENT));
        assertEquals("REAUTH_PENDING",state("CONNECTED",true,NOW.plusDays(1),"AUTH_INVALID",INCIDENT,NOW));
        assertEquals("RECOVERED",state("CONNECTED",true,NOW.plusDays(1),"RECOVERED",NOW,INCIDENT));
        assertEquals("NO_ALERT",state("CONNECTED",true,NOW.plusDays(1),"RECOVERED",INCIDENT,NOW));
        assertEquals("NO_ALERT",state("CONNECTED",true,NOW.plusDays(1),null,null,OLD));
        assertEquals("CHECK_REQUIRED",state("CONNECTED",true,NOW.plusDays(1),"FUTURE_INCIDENT",INCIDENT,OLD));
    }
}
