package com.socialhub.grouppublishingtask.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** Read-only discovery; only explicitly assigned workspace accounts may be exposed. */
final class UnipileAccountDirectory {
    record Account(String id,String name,String status,boolean locked) {
        boolean operational() { return "running".equals(status) && !locked; }
    }
    record GroupAccess(String id,String membershipStatus,boolean admin) {
        boolean member() { return "member".equals(membershipStatus); }
    }
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json=new ObjectMapper();
    private final String key;
    UnipileAccountDirectory(String key) { if(key==null || key.isBlank()) throw new IllegalStateException("Unipile API key not configured"); this.key=key; }
    static boolean validId(String id) { return id!=null && id.matches("[A-Za-z0-9_-]{1,128}"); }
    private JsonNode get(String path) {
        try {
            var response=http.send(HttpRequest.newBuilder(URI.create("https://api.unipile.com/v2/"+path))
                .header("X-API-KEY",key).header("Accept","application/json").timeout(Duration.ofSeconds(15)).GET().build(),HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200) throw new ProviderError(response.statusCode(),response.headers().firstValue("Retry-After").orElse(""));
            return json.readTree(response.body());
        } catch(InterruptedException ex) { Thread.currentThread().interrupt(); throw new ProviderError(0); }
        catch(java.io.IOException ex) { throw new ProviderError(0); }
    }
    static final class ProviderError extends RuntimeException {
        final int status; final String retryAfter;
        ProviderError(int status) { this(status,""); }
        ProviderError(int status,String retryAfter) { super("Unipile read failed: "+status); this.status=status; this.retryAfter=retryAfter; }
    }
    static List<Account> parseAccounts(JsonNode root, Set<String> allowed) {
        var data=root.path("data");
        if(!data.isArray()) throw new ProviderError(0);
        List<Account> result=new ArrayList<>(); Set<String> seen=new HashSet<>();
        for(var a:data) {
            String id=a.path("id").asText("");
            if(!validId(id) || !allowed.contains(id) || !"facebook".equals(a.path("provider").asText())) continue;
            if(!seen.add(id)) throw new ProviderError(0);
            result.add(new Account(id,a.path("name").asText(id),a.path("status").asText("unknown"),!a.path("is_locked").isBoolean() || a.path("is_locked").asBoolean()));
        }
        return List.copyOf(result);
    }
    List<Account> accounts(Set<String> allowed) { return parseAccounts(get("accounts/?provider=facebook"),allowed); }
    GroupAccess group(String account,String group) {
        if(!validId(account) || group==null || !group.matches("[0-9]+")) throw new IllegalArgumentException("Invalid account/group");
        return parseGroup(get(account+"/groups/"+group),group);
    }
    static GroupAccess parseGroup(JsonNode n,String group) {
        if(!"Group".equals(n.path("object").asText()) || !group.equals(n.path("id").asText())) throw new ProviderError(0);
        return new GroupAccess(group,n.path("membership_status").asText("unknown"),n.path("is_admin").asBoolean(false));
    }
}
