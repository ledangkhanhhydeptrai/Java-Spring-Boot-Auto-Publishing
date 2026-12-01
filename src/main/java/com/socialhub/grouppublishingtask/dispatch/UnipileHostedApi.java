package com.socialhub.grouppublishingtask.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/** Server-only Unipile v2 calls. Scope IDs are never accepted from the frontend. */
final class UnipileHostedApi {
    private final String key, serviceKey;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json=new ObjectMapper();
    UnipileHostedApi(String key,String serviceKey) { this.key=key; this.serviceKey=serviceKey; }
    static boolean scopeId(String value) { return value!=null && value.matches("scope_[A-Za-z0-9_-]{1,120}"); }
    private JsonNode call(String path, Object data, boolean service) {
        try {
            var request=HttpRequest.newBuilder(URI.create("https://api.unipile.com/v2/"+path))
                .header("X-API-KEY",service?serviceKey:key).header("Accept","application/json").timeout(Duration.ofSeconds(15));
            if(data==null) request.GET(); else request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(data)));
            var r=http.send(request.build(),HttpResponse.BodyHandlers.ofString());
            if(r.statusCode()<200 || r.statusCode()>=300) throw new UnipileAccountDirectory.ProviderError(r.statusCode(),r.headers().firstValue("Retry-After").orElse(""));
            return json.readTree(r.body());
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new UnipileAccountDirectory.ProviderError(0); }
        catch(java.io.IOException e) { throw new UnipileAccountDirectory.ProviderError(0); }
    }
    String createScope(String reference) {
        var n=call("scopes/", Map.of("name","SocialHub "+reference,"reference",reference),true);
        String id=n.path("id").asText("");
        if(!scopeId(id)||!reference.equals(n.path("reference").asText())||!"active".equals(n.path("status").asText())) throw new UnipileAccountDirectory.ProviderError(0);
        return id;
    }
    boolean activeScope(String id) {
        if(!scopeId(id)) return false;
        var n=call("scopes/"+id,null,true);
        return id.equals(n.path("id").asText())&&"active".equals(n.path("status").asText());
    }
    String createLink(String scope,String returnUrl) {
        if(!scopeId(scope)) throw new UnipileAccountDirectory.ProviderError(0);
        var n=call("auth/link",Map.of("providers","facebook","account_scope_id",scope,"redirect_uri",returnUrl,"expires_on",Instant.now().plusSeconds(600).toString()),false);
        String link=n.path("link").asText("");
        try {
            URI u=URI.create(link);
            if(!"https".equals(u.getScheme())||!"auth.unipile.com".equalsIgnoreCase(u.getHost())||u.getUserInfo()!=null||(u.getPort()!=-1&&u.getPort()!=443)) throw new IllegalArgumentException();
        } catch(IllegalArgumentException e) { throw new UnipileAccountDirectory.ProviderError(0); }
        return link;
    }
    UnipileAccountDirectory.Account scopedAccount(String id,String expected) {
        if(!UnipileAccountDirectory.validId(id)||!scopeId(expected)) throw new UnipileAccountDirectory.ProviderError(0);
        return parseScopedAccount(call("accounts/"+id,null,false),id,expected);
    }
    static UnipileAccountDirectory.Account parseScopedAccount(JsonNode n,String id,String expected) {
        if(!"Account".equals(n.path("object").asText())||!id.equals(n.path("id").asText())||!expected.equals(n.path("account_scope_id").asText())||!"facebook".equals(n.path("provider").asText())) throw new UnipileAccountDirectory.ProviderError(403);
        return new UnipileAccountDirectory.Account(id,n.path("name").asText(id),n.path("status").asText("unknown"),!n.path("is_locked").isBoolean()||n.path("is_locked").asBoolean());
    }
}
