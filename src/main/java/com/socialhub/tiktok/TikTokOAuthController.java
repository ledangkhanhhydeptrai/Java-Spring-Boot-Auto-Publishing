package com.socialhub.tiktok;

import com.socialhub.security.AccessService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/tiktok/oauth")
public final class TikTokOAuthController {
    private static final String COOKIE="socialhub_tiktok_state";
    private final TikTokSettings settings;
    private final TikTokApi api;
    private final TikTokDraftService service;
    private final AccessService access;
    private final JdbcTemplate db;
    private final SecureRandom random=new SecureRandom();

    TikTokOAuthController(TikTokSettings settings,TikTokApi api,TikTokDraftService service,AccessService access,JdbcTemplate db) {
        this.settings=settings; this.api=api; this.service=service; this.access=access; this.db=db;
    }

    // Inherits existing authenticated security policy, including callback. The SocialHub
    // session must still be present when returning from TikTok in the same browser.
    @GetMapping("/start")
    public ResponseEntity<Void> start(@RequestParam UUID workspaceId,HttpServletResponse response) {
        access.admin(workspaceId);
        settings.require(false);
        byte[] bytes=new byte[32]; random.nextBytes(bytes);
        String state=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.update("DELETE FROM tiktok_oauth_states WHERE expires_at<=now()");
        db.update("""
            INSERT INTO tiktok_oauth_states(state_hash,workspace_id,user_id,client_key,expires_at)
            VALUES (?,?,?,?,now()+interval '10 minutes')
            """,hash(state),workspaceId,access.userId(),settings.clientKey);
        cookie(response,state,600);
        return redirect(api.loginUrl(state));
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(required=false) String code,
                                         @RequestParam(required=false) String state,
                                         @RequestParam(required=false) String error,
                                         HttpServletRequest request,HttpServletResponse response) {
        settings.require(false);
        String saved=null;
        Cookie[] cookies=request.getCookies();
        if(cookies!=null) for(Cookie cookie:cookies) if(COOKIE.equals(cookie.getName())) saved=cookie.getValue();
        cookie(response,"",0);
        if (!validState(state,saved)) return back(null,"invalid_state");
        // DELETE RETURNING is an atomic one-time redemption, bound to the actual signed-in user and app.
        List<UUID> matches=db.query("""
            DELETE FROM tiktok_oauth_states WHERE state_hash=? AND user_id=? AND client_key=?
                AND expires_at>now() RETURNING workspace_id
            """,(rs,n)->rs.getObject("workspace_id",UUID.class),hash(state),access.userId(),settings.clientKey);
        if(matches.size()!=1) return back(null,"invalid_state");
        UUID workspace=matches.get(0);
        access.admin(workspace);
        if(error!=null || code==null || code.isBlank() || code.length()>4096) return back(workspace,"denied");
        try {
            TikTokApi.Tokens tokens=api.exchange(code);
            TikTokApi.Profile profile=api.profile(tokens);
            access.admin(workspace);
            service.saveAccount(workspace,tokens,profile);
            return back(workspace,"connected");
        } catch (TikTokApi.ProviderError ex) {
            return back(workspace,"scope_not_authorized".equals(ex.code)?"missing_scope":"connection_failed");
        } catch (RuntimeException ex) { return back(workspace,"connection_failed"); }
    }
    static boolean validState(String state,String saved) {
        return state!=null && saved!=null && state.matches("[A-Za-z0-9_-]{43}")
            && MessageDigest.isEqual(state.getBytes(StandardCharsets.US_ASCII),saved.getBytes(StandardCharsets.US_ASCII));
    }
    private static String hash(String state) { return TikTokDraftService.sha256(state.getBytes(StandardCharsets.US_ASCII)); }
    private static void cookie(HttpServletResponse response,String value,int age) {
        response.addHeader("Set-Cookie",COOKIE+"="+value+"; Path=/api/tiktok/oauth; Max-Age="+age+"; Secure; HttpOnly; SameSite=Lax");
    }
    private ResponseEntity<Void> back(UUID ws,String result) {
        return redirect(settings.frontendReturnUrl+"?tiktok="+result+(ws==null?"":"&workspaceId="+ws));
    }
    private static ResponseEntity<Void> redirect(String url) {
        return ResponseEntity.status(HttpStatus.FOUND).header("Cache-Control","no-store")
            .header("Referrer-Policy","no-referrer").location(URI.create(url)).build();
    }
}
