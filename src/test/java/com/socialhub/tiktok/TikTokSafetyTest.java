package com.socialhub.tiktok;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import com.socialhub.media.drive.DriveTokenCipher;
import java.util.Base64;
import java.util.UUID;

public final class TikTokSafetyTest {
    private static int checks;
    private static void check(boolean valid,String message) {
        if(!valid) throw new AssertionError(message);
        checks++;
    }
    private static void rejects(Runnable action,String message) {
        try { action.run(); } catch(RuntimeException ex) { checks++; return; }
        throw new AssertionError(message);
    }
    @Test
    void safetyChecks() throws Exception {
        ObjectMapper json=new ObjectMapper();
        TikTokSettings config=new TikTokSettings();
        config.enabled=false; config.uploadEnabled=false;
        config.clientKey="sandbox_demo"; config.clientSecret="test-only";
        config.tokenKey=Base64.getEncoder().encodeToString(new byte[32]); // synthetic test key only
        config.redirectUri="https://example.test/api/tiktok/oauth/callback";
        config.frontendReturnUrl="https://example.test/tiktok";
        check(!config.configured(),"Must default disabled");
        config.enabled=true;
        check(config.configured(),"Valid configuration");
        rejects(()->config.require(true),"Must gate uploads independently");
        config.frontendReturnUrl="https://evil.test/tiktok";
        check(!config.configured(),"Reject cross-origin return URL");
        config.frontendReturnUrl="https://example.test/tiktok";
        TikTokApi api=new TikTokApi(config,json);
        String state="x".repeat(43);
        check(TikTokOAuthController.validState(state,state),"Valid state");
        check(!TikTokOAuthController.validState(state,"y".repeat(43)),"Reject mismatched state");
        check(!TikTokOAuthController.validState(null,state),"Reject missing state");
        String auth=api.loginUrl(state);
        check(auth.startsWith("https://www.tiktok.com/v2/auth/authorize/?"),"Correct OAuth URL");
        check(auth.contains("user.info.basic%2Cvideo.upload") && !auth.contains("video.publish"),"Draft scopes only");
        var document=json.readTree("""
            {"open_id":"demo","access_token":"secret-access","refresh_token":"secret-refresh",
              "scope":"user.info.basic,video.upload","expires_in":7200,"refresh_expires_in":86400}
            """);
        var tokens=TikTokApi.tokens(document);
        check("demo".equals(tokens.openId()),"Identity parsed");
        check(!tokens.toString().contains("secret-"),"Credentials redacted");
        var partial=json.readTree("""
            {"open_id":"demo","access_token":"a","refresh_token":"b","scope":"user.info.basic",
              "expires_in":7200,"refresh_expires_in":86400}
            """);
        rejects(()->TikTokApi.tokens(partial),"Reject missing upload grant");
        var invalid=json.readTree("{\"expires_in\":-1}");
        rejects(()->TikTokApi.lifetime(invalid,"expires_in"),"Reject invalid expiry");
        check("open-upload.tiktokapis.com".equals(TikTokApi.uploadUri("https://open-upload.tiktokapis.com/video/?x=y").getHost()),"Allow provider upload host");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com.evil.test/v"),"Reject impostor upload host");
        rejects(()->TikTokApi.uploadUri("http://open-upload.tiktokapis.com/v"),"Reject insecure upload");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com@evil.test/v"),"Reject URL credentials");
        check(TikTokApi.approvedUploadUri(java.net.URI.create("https://upload.us.tiktokapis.com/video/?x=y")),"Allow regional provider subdomain");
        check(TikTokApi.approvedUploadUri(java.net.URI.create("https://open-upload.tiktokapis.com:443/video/?x=y")),"Allow explicit standard HTTPS port");
        check(TikTokApi.approvedUploadUri(java.net.URI.create("https://OPEN-UPLOAD.TIKTOKAPIS.COM/video/")),"Case-insensitive DNS");
        rejects(()->TikTokApi.uploadUri("https://eviltiktokapis.com/video/"),"Reject suffix lookalike");
        rejects(()->TikTokApi.uploadUri("https://tiktokapis.com/video/"),"Reject bare apex");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com:444/video/"),"Reject nonstandard port");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com:/video/"),"Reject ambiguous authority");
        rejects(()->TikTokApi.uploadUri("https://user:password@open-upload.tiktokapis.com/video/"),"Reject userinfo on valid host");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com/video/#fragment"),"Reject fragment");
        rejects(()->TikTokApi.uploadUri("https://127.0.0.1/video/"),"Reject IP");
        rejects(()->TikTokApi.uploadUri("https://localhost/video/"),"Reject localhost");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com./video/"),"Reject noncanonical trailing dot");
        rejects(()->TikTokApi.uploadUri("https://open-upload.tiktokapis.com%40evil.test/video/"),"Reject encoded authority");
        check("invalid".equals(TikTokApi.safeUploadHost("bad\nhost")),"Unsafe log host replaced");
        check("upload_id=x%2Fy&upload_token=a%2Bb%3D".equals(TikTokApi.uploadRequest(
            java.net.URI.create("https://upload.us.tiktokapis.com:443/video/?upload_id=x%2Fy&upload_token=a%2Bb%3D"),
            new byte[32]).uri().getRawQuery()),"Signed raw query preserved");
        var request=TikTokApi.uploadRequest(java.net.URI.create("https://open-upload.tiktokapis.com/video/?x=y"),new byte[32]);
        check(request.version().orElseThrow()==java.net.http.HttpClient.Version.HTTP_1_1,"Upload uses HTTP/1.1");
        check("PUT".equals(request.method()),"Upload uses PUT");
        check(request.bodyPublisher().orElseThrow().contentLength()==32,"Known content length");
        check("bytes 0-31/32".equals(request.headers().firstValue("Content-Range").orElseThrow()),"Correct byte range");
        check(request.headers().firstValue("Authorization").isEmpty(),"No access token in signed upload request");
        check(TikTokApi.uploadedBytes(json.readTree("{\"uploaded_bytes\":0}"))==0L,"Zero received bytes remains zero");
        check(TikTokApi.uploadedBytes(json.readTree("{}"))==null,"Missing byte count is unknown");
        check(TikTokApi.uploadedBytes(json.readTree("{\"uploaded_bytes\":-1}"))==null,"Negative byte count rejected");
        check("upload_tls_failure".equals(TikTokApi.uploadTransportCode(new javax.net.ssl.SSLHandshakeException("secret-url"))),"TLS error code only");
        check("upload_timeout".equals(TikTokApi.uploadTransportCode(new java.net.http.HttpTimeoutException("secret-url"))),"Timeout error code only");
        var job=new TikTokDraftService.Job(UUID.randomUUID(),UUID.randomUUID(),"test","test.mp4",32,"NEEDS_REVIEW",true,null,null);
        var partialUpload=new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",0L);
        check("NEEDS_REVIEW".equals(TikTokDraftService.checkedState(job,partialUpload)),"Incomplete bytes hold review");
        check(TikTokDraftService.checkedDetail(job,partialUpload,"NEEDS_REVIEW").contains("0 / 32 byte"),"Byte count exposed");
        check("NEEDS_REVIEW".equals(TikTokDraftService.checkedState(job,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",null))),"Unknown byte count stays held");
        check("PROCESSING".equals(TikTokDraftService.checkedState(job,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",32L))),"All bytes received allows processing");
        check("INBOX".equals(TikTokDraftService.checkedState(job,new TikTokApi.Status("SEND_TO_USER_INBOX","unknown_error",null))),"Provider inbox confirms receipt");
        check("FAILED".equals(TikTokDraftService.checkedState(job,new TikTokApi.Status("FAILED","file_format_check_failed",0L))),"Provider confirmed failure preserved");
        check(!TikTokDraftService.canCloseExpired(job,partialUpload,true),"First observation alone does not close");
        var zeroReviewed=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"NEEDS_REVIEW",true,
            TikTokDraftService.checkedDetail(job,partialUpload,"NEEDS_REVIEW"),null);
        check(TikTokDraftService.canCloseExpired(zeroReviewed,partialUpload,true),"Old twice-confirmed zero-byte review can close locally");
        check(!TikTokDraftService.canCloseExpired(zeroReviewed,partialUpload,false),"Young upload not closed");
        check(!TikTokDraftService.canCloseExpired(zeroReviewed,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",null),true),"Missing bytes never closes");
        check(!TikTokDraftService.canCloseExpired(zeroReviewed,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",1L),true),"Even one byte prevents closure");
        check(!TikTokDraftService.canCloseExpired(zeroReviewed,new TikTokApi.Status("PROCESSING_DOWNLOAD","unknown_error",0L),true),"Wrong transport never closes");
        check(!TikTokDraftService.canCloseExpired(zeroReviewed,new TikTokApi.Status("FAILED","internal",0L),true),"Provider failure remains provider failure");
        var closed=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"FAILED",true,TikTokDraftService.localExpiryDetail(32),null);
        check(TikTokDraftService.locallyClosed(closed.state(),closed.detail()),"Local failure identifiable");
        check(TikTokDraftService.canCloseExpired(closed,partialUpload,true),"Rechecking zero preserves local closure");
        check("INBOX".equals(TikTokDraftService.checkedState(closed,new TikTokApi.Status("SEND_TO_USER_INBOX","unknown_error",null))),"Late delivery reconciled");
        check("NEEDS_REVIEW".equals(TikTokDraftService.checkedState(closed,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",1L))),"Late partial data restores review");
        var active=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"UPLOADING",false,null,null);
        check(!TikTokDraftService.canCloseExpired(active,partialUpload,true),"Active upload never closed");
        var delivered=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"INBOX",true,null,null);
        check(!TikTokDraftService.canCloseExpired(delivered,partialUpload,true),"Delivered inbox never closed");
        check(TikTokDraftService.localExpiryDetail(20971520L).length()<=300,"Detail fits existing column");
        var precheck=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"NEEDS_REVIEW",true,
            "Chưa xác nhận kết quả gửi (PUT: unapproved_upload_endpoint); không tự gửi lại",null);
        check(TikTokDraftService.canClosePrecheck(precheck,partialUpload),"Proven pre-send rejection and fresh zero close locally");
        check(!TikTokDraftService.canClosePrecheck(precheck,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",null)),"No byte count is not proof");
        check(!TikTokDraftService.canClosePrecheck(precheck,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",1L)),"Positive bytes prevent closure");
        check(!TikTokDraftService.canClosePrecheck(precheck,new TikTokApi.Status("PROCESSING_DOWNLOAD","unknown_error",0L)),"Wrong provider state prevents closure");
        check(!TikTokDraftService.canClosePrecheck(precheck,new TikTokApi.Status("FAILED","internal",0L)),"Remote failure must remain provider failure");
        check(!TikTokDraftService.canClosePrecheck(job,partialUpload),"Generic unknown result cannot close");
        var timeout=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"NEEDS_REVIEW",true,
            "Chưa xác nhận kết quả gửi (PUT: upload_timeout); không tự gửi lại",null);
        check(!TikTokDraftService.canClosePrecheck(timeout,partialUpload),"Transport timeout remains uncertain");
        check(!TikTokDraftService.canClosePrecheck(active,partialUpload),"Active sender cannot close");
        var noReceipt=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"NEEDS_REVIEW",false,precheck.detail(),null);
        check(!TikTokDraftService.canClosePrecheck(noReceipt,partialUpload),"No receipt cannot close");
        var precheckClosed=new TikTokDraftService.Job(job.id(),job.accountId(),"test","test.mp4",32,"FAILED",true,
            TikTokDraftService.localPrecheckDetail(32),null);
        check(TikTokDraftService.locallyClosed(precheckClosed.state(),precheckClosed.detail()),"Precheck closure remains recheckable");
        check(TikTokDraftService.canClosePrecheck(precheckClosed,partialUpload),"Fresh zero preserves precheck closure without expiry wait");
        check(!TikTokDraftService.canCloseExpired(precheckClosed,partialUpload,true),"Do not confuse local closure markers");
        check(!TikTokDraftService.canClosePrecheck(precheckClosed,new TikTokApi.Status("PROCESSING_UPLOAD","unknown_error",1L)),"Late bytes must reconcile");
        check("INBOX".equals(TikTokDraftService.checkedState(precheckClosed,new TikTokApi.Status("SEND_TO_USER_INBOX","unknown_error",null))),"Late inbox reconciles");
        check(TikTokDraftService.localPrecheckDetail(20971520L).length()<=300,"Local precheck detail fits existing column");
        check("INBOX".equals(TikTokApi.localState("SEND_TO_USER_INBOX")),"Inbox must not equal posted");
        check("PUBLISHED".equals(TikTokApi.localState("PUBLISH_COMPLETE")),"Post complete recorded");
        check("NEEDS_REVIEW".equals(TikTokApi.localState("NEW_UNKNOWN_STATUS")),"Unknown status fails closed");
        check(!new TikTokApi.ProviderError(500,"unknown_error").definiteInitFailure(),"Unknown init cannot be replayed");
        check(new TikTokApi.ProviderError(403,"spam_risk_user_banned_from_posting").postingHold(),"Account restriction holds");
        byte[] mp4={0,0,0,12,'f','t','y','p','i','s','o','m'};
        check(TikTokDraftService.validMp4(mp4),"MP4 header accepted");
        check(!TikTokDraftService.validMp4(new byte[12]),"Wrong MP4 header rejected");
        check(TikTokDraftService.sha256(mp4).length()==64,"Digest");
        check("a.mp4".equals(TikTokDraftService.safeName("C:\\folder\\a.mp4")),"Only filename stored");
        var cipher=new DriveTokenCipher(config.tokenKey);
        UUID ws=UUID.randomUUID(), account=UUID.randomUUID();
        String encrypted=cipher.seal("test-value",ws,account,config.purpose("access"));
        check("test-value".equals(cipher.open(encrypted,ws,account,config.purpose("access"))),"Token roundtrip");
        rejects(()->cipher.open(encrypted,UUID.randomUUID(),account,config.purpose("access")),"Cipher workspace binding");
        rejects(()->cipher.open(encrypted,ws,account,config.purpose("refresh")),"Cipher purpose binding");
        rejects(()->cipher.open(encrypted,ws,UUID.randomUUID(),config.purpose("access")),"Cipher account binding");
        System.out.println("TikTok safety smoke PASS: "+checks+" checks; no live provider calls");
    }
}
