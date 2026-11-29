package com.socialhub.grouppublishingtask.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.net.http.HttpRequest;

/** Offline only: no provider requests or database writes. */
public class UnipilePhase22ContractTest {
    static int checks;
    static void check(boolean pass) { if(!pass) throw new AssertionError("check "+(checks+1)); checks++; }
    static void rejected(Runnable fn) { try { fn.run(); } catch(RuntimeException ex) { checks++;return; } throw new AssertionError("Expected rejection"); }
    static byte[] collect(HttpRequest.BodyPublisher publisher) throws Exception {
        var out=new ByteArrayOutputStream(); var done=new CompletableFuture<byte[]>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer b) { byte[] bytes=new byte[b.remaining()];b.get(bytes);out.writeBytes(bytes); }
            public void onError(Throwable t) { done.completeExceptionally(t); }
            public void onComplete() { done.complete(out.toByteArray()); }
        }); return done.get(5,TimeUnit.SECONDS);
    }
    public static void main(String[] args) throws Exception {
        var json=new ObjectMapper(); var allowed=Set.of("acc_one","acc_two","acc_unknown");
        var list=UnipileAccountDirectory.parseAccounts(json.readTree("""
          {"data":[{"id":"acc_one","name":"One","provider":"facebook","status":"running","is_locked":false},
          {"id":"acc_two","name":"Two","provider":"facebook","status":"running","is_locked":true},
          {"id":"acc_unknown","provider":"facebook","status":"running"},
          {"id":"acc_foreign","provider":"facebook","status":"running","is_locked":false},
          {"id":"acc_one","provider":"instagram","status":"running","is_locked":false}]}
          """),allowed);
        check(list.size()==3); check(list.getFirst().operational()); check(!list.get(1).operational()); check(!list.get(2).operational());
        check(list.stream().noneMatch(a->a.id().equals("acc_foreign")));
        rejected(()->UnipileAccountDirectory.parseAccounts(json.createObjectNode(),allowed));
        check(!UnipileAccountDirectory.validId("acc/../bad"));check(UnipileAccountDirectory.validId("acc_test"));
        var group=UnipileAccountDirectory.parseGroup(json.readTree("{\"object\":\"Group\",\"id\":\"123\",\"membership_status\":\"member\",\"is_admin\":true}"),"123");
        check(group.member()&&group.admin());
        check(!UnipileAccountDirectory.parseGroup(json.readTree("{\"object\":\"Group\",\"id\":\"123\",\"membership_status\":\"pending\"}"),"123").member());
        var wrong=json.createObjectNode().put("object","Group").put("id","999");rejected(()->UnipileAccountDirectory.parseGroup(wrong,"123"));
        Instant now=Instant.parse("2026-11-28T00:00:00Z");
        check(UnipileAccountService.cooldown("",now).equals(now.plusSeconds(3600)));check(UnipileAccountService.cooldown("7200",now).equals(now.plusSeconds(7200)));
        check(UnipileAccountService.cooldown("Sat, 28 Nov 2026 03:00:00 GMT",now).equals(now.plusSeconds(10800)));check(UnipileAccountService.cooldown("bad",now).equals(now.plusSeconds(3600)));
        byte[] original=new byte[3*1024*1024];original[4]='f';original[5]='t';original[6]='y';original[7]='p';original[original.length-1]=42;
        var media=UnipileMediaResolver.encode("VIDEO","video/mp4",original);
        check(media.multipart());check(Arrays.equals(original,media.bytes()));
        var small=UnipileMediaResolver.encode("VIDEO","video/mp4",Arrays.copyOf(original,1024));check(!small.multipart());
        check(!UnipileMediaResolver.encode("VIDEO","video/mp4",Arrays.copyOf(original,1024*1024)).multipart());
        check(UnipileMediaResolver.encode("VIDEO","video/mp4",Arrays.copyOf(original,1024*1024+1)).multipart());
        var body=UnipilePilotClient.multipart("Bài kiểm thử",media,"test-boundary");var wire=collect(body);
        check(body.contentLength()==wire.length);
        String header="--test-boundary\r\nContent-Disposition: form-data; name=\"text\"\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nBài kiểm thử\r\n--test-boundary\r\nContent-Disposition: form-data; name=\"attachments[0]\"; filename=\"video.mp4\"\r\nContent-Type: video/mp4\r\n\r\n";
        byte[] h=header.getBytes(StandardCharsets.UTF_8);check(Arrays.equals(h,Arrays.copyOf(wire,h.length)));
        check(Arrays.equals(original,Arrays.copyOfRange(wire,h.length,h.length+original.length)));
        check(new String(wire,h.length+original.length,wire.length-h.length-original.length,StandardCharsets.UTF_8).equals("\r\n--test-boundary--\r\n"));
        rejected(()->UnipilePilotClient.multipart("x",media,"bad\r\n"));
        check(!UnipileMediaResolver.allowedReference("https://res.cloudinary.com.evil.test/cloud/video/upload/v1/a.mp4","VIDEO"));
        check(UnipileMediaResolver.allowedReference("https://res.cloudinary.com/cloud/video/upload/v1/a.mp4","VIDEO"));
        try { UnipileMediaResolver.encode("VIDEO","video/mp4",new byte[UnipileMediaResolver.MAX_BYTES+1]);throw new AssertionError("oversize accepted"); } catch(java.io.IOException expected) { checks++; }
        try { UnipileMediaResolver.encode("VIDEO","video/mp4",new byte[64]);throw new AssertionError("signature accepted"); } catch(java.io.IOException expected) { checks++; }
        System.out.println("PASS: "+checks+" Phase 2.2 offline contract checks");
    }
}
