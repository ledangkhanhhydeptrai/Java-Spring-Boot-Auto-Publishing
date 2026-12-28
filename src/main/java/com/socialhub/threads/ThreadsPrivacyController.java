package com.socialhub.threads;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/threads/oauth")
public class ThreadsPrivacyController {
    private final ThreadsPrivacyService privacy;
    public ThreadsPrivacyController(ThreadsPrivacyService privacy) { this.privacy=privacy; }

    @PostMapping(value="/deauthorize", consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> deauthorize(@RequestParam("signed_request") String signed) {
        privacy.receive(ThreadsPrivacyService.Kind.DEAUTHORIZE,signed);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(value="/data-deletion", consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String,String>> delete(@RequestParam("signed_request") String signed) {
        var receipt=privacy.receive(ThreadsPrivacyService.Kind.DATA_DELETION,signed);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(Map.of("url",receipt.url(),"confirmation_code",receipt.code().toString()));
    }

    // The generic application advice otherwise translates ResponseStatusException into 500.
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> rejected(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(value="/data-deletion/status/{code}",produces=MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> status(@PathVariable UUID code) {
        String state = privacy.deletionStatus(code);
        String message = switch (state) {
            case "PENDING_MANUAL_REVIEW" -> "Request received. Awaiting privacy review.";
            case "PROCESSING" -> "Privacy review in progress. Data deletion is not yet confirmed complete.";
            case "COMPLETED" -> "The authorized privacy operator has confirmed completion of the deletion review.";
            default -> throw new ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Deletion status unavailable");
        };
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            "SocialHub data deletion request: "+state+"\n"+message);
    }
}
