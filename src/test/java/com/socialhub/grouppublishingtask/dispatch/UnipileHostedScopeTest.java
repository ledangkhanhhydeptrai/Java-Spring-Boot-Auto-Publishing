package com.socialhub.grouppublishingtask.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UnipileHostedScopeTest {
    private final ObjectMapper json=new ObjectMapper();
    private String payload(String scope, String provider, boolean locked) {
        return "{\"object\":\"Account\",\"id\":\"acc_test\",\"name\":\"Test\",\"provider\":\""+provider+"\",\"account_scope_id\":\""+scope+"\",\"status\":\"running\",\"is_locked\":"+locked+"}";
    }
    @Test void correctScopeIsAccepted() throws Exception {
        assertTrue(UnipileHostedApi.parseScopedAccount(json.readTree(payload("scope_a","facebook",false)),"acc_test","scope_a").operational());
    }
    @Test void otherScopeIsRejected() throws Exception {
        var node=json.readTree(payload("scope_b","facebook",false));
        assertThrows(UnipileAccountDirectory.ProviderError.class,()->UnipileHostedApi.parseScopedAccount(node,"acc_test","scope_a"));
    }
    @Test void differentProviderRejected() throws Exception {
        var node=json.readTree(payload("scope_a","linkedin",false));
        assertThrows(UnipileAccountDirectory.ProviderError.class,()->UnipileHostedApi.parseScopedAccount(node,"acc_test","scope_a"));
    }
    @Test void lockedAccountIsNotOperational() throws Exception {
        assertFalse(UnipileHostedApi.parseScopedAccount(json.readTree(payload("scope_a","facebook",true)),"acc_test","scope_a").operational());
    }
}
