package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.time.OffsetDateTime;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ThreadsAccountProtectionControllerTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-20T12:00:00Z");
    private static final OffsetDateTime OLD = NOW.minusDays(2);
    private static final OffsetDateTime INCIDENT = NOW.minusDays(1);

    private static String state(String status, boolean token, OffsetDateTime expiry, String incident,
                                OffsetDateTime changed, OffsetDateTime connected) {
        return ThreadsAccountProtectionController.classify(status,token,expiry,incident,changed,connected,NOW);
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
