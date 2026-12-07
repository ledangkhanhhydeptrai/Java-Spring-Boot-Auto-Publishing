package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class WorkspaceGoogleIdentityAutomaticTest {
    private static final String PROJECT = "identity-test-project";
    private final AccessService access = mock(AccessService.class);
    private final WorkspaceGoogleIdentityService service = new WorkspaceGoogleIdentityService(access, new ObjectMapper());

    private void configure(boolean automatic, String allowlist) {
        ReflectionTestUtils.setField(service,"enabled",true);
        ReflectionTestUtils.setField(service,"project",PROJECT);
        ReflectionTestUtils.setField(service,"bootstrapFile","/config/identity/credentials.json");
        ReflectionTestUtils.setField(service,"liveWorkspaceConfig",allowlist);
        ReflectionTestUtils.setField(service,"automaticEnabled",automatic);
        service.validateTestMode();
    }

    @Test void automaticRoutesNewWorkspaceWithoutAllowlist() {
        configure(true, "");
        assertTrue(service.workspaceRoutingActive());
        for (int i=0;i<1000;i++) assertTrue(service.workspaceIdentityEnabled(UUID.randomUUID()));
        assertThrows(NullPointerException.class, () -> service.workspaceIdentityEnabled(null));
    }

    @Test void defaultModePreservesExplicitAllowlist() {
        UUID existing=UUID.randomUUID();
        configure(false,existing.toString());
        assertTrue(service.workspaceIdentityEnabled(existing));
        assertFalse(service.workspaceIdentityEnabled(UUID.randomUUID()));
    }

    @Test void automaticRejectsMissingBootstrapConfiguration() {
        ReflectionTestUtils.setField(service,"automaticEnabled",true);
        ReflectionTestUtils.setField(service,"enabled",true);
        ReflectionTestUtils.setField(service,"bootstrapFile","");
        ReflectionTestUtils.setField(service,"project",PROJECT);
        assertThrows(IllegalStateException.class,service::validateTestMode);
    }

    @Test void ownerOnlyAndDriveAdminAuthorizationBeforeGoogle() {
        configure(true, "");
        UUID workspace=UUID.randomUUID();
        doThrow(new ApiException(HttpStatus.FORBIDDEN,"Denied")).when(access).owner(workspace);
        doThrow(new ApiException(HttpStatus.FORBIDDEN,"Denied")).when(access).admin(workspace);
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(ApiException.class,()->service.provision(workspace)).status);
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(ApiException.class,()->service.status(workspace)).status);
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(ApiException.class,()->service.workspaceDriveToken(workspace)).status);
    }

    private record Provider(AtomicInteger creations, AtomicInteger tokens, AtomicBoolean exists) {}

    // Stub IAM and IAM Credentials only. No network, keys, database or RabbitMQ.
    @SuppressWarnings("unchecked")
    private Provider fakeProvider(UUID workspace, boolean alreadyExists, boolean mismatchedMarker) {
        GoogleCredentials bootstrap=mock(GoogleCredentials.class);
        when(bootstrap.getAccessToken()).thenReturn(new AccessToken("mock-bootstrap",Date.from(Instant.now().plusSeconds(3600))));
        ReflectionTestUtils.setField(service,"bootstrap",bootstrap);
        HttpClient client=mock(HttpClient.class);
        ReflectionTestUtils.setField(service,"http",client);
        AtomicBoolean exists=new AtomicBoolean(alreadyExists);
        AtomicInteger creations=new AtomicInteger(),tokens=new AtomicInteger();
        String email=WorkspaceGoogleIdentityName.email(workspace,PROJECT);
        String account="{\"email\":\""+email+"\",\"projectId\":\""+PROJECT+"\",\"description\":\"socialhub-workspace:"+(mismatchedMarker?UUID.randomUUID():workspace)+"\",\"uniqueId\":\"123456789\"}";
        when(client.<byte[]>sendAsync(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(invocation->{
            HttpRequest request=invocation.getArgument(0);
            String path=request.uri().getPath();
            int code;
            String body;
            if(path.endsWith(":generateAccessToken")){
                tokens.incrementAndGet();code=200;
                body="{\"accessToken\":\"mock-scoped\",\"expireTime\":\""+Instant.now().plusSeconds(600)+"\"}";
            }else if(request.method().equals("POST")&&path.endsWith("/serviceAccounts")){
                creations.incrementAndGet();exists.set(true);code=200;body=account;
            }else if(request.method().equals("GET")&&path.endsWith("/serviceAccounts/"+email)){
                code=exists.get()?200:404;body=exists.get()?account:"{}";
            }else throw new AssertionError("Unexpected IAM call");
            HttpResponse<byte[]> response=mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(code);
            when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
            return CompletableFuture.completedFuture(response);
        });
        return new Provider(creations,tokens,exists);
    }

    @Test void firstReadCreatesExactlyOnceAndUsesDedicatedToken() {
        configure(true, "");
        UUID workspace=UUID.randomUUID();
        Provider provider=fakeProvider(workspace,false,false);
        assertEquals("NOT_CREATED",service.status(workspace).state());
        assertEquals(0,provider.creations().get()); // GET is read-only.
        assertEquals("mock-scoped",service.workspaceSheetToken(workspace,false));
        assertEquals("mock-scoped",service.workspaceSheetToken(workspace,false));
        assertEquals(1,provider.creations().get());
        assertEquals(1,provider.tokens().get());
        assertEquals("CREATED",service.provision(workspace).state());
        assertEquals(1,provider.creations().get());
    }

    @Test void missingAccountCannotBeCreatedByNonOwnerOrWriteback() {
        configure(true, "");
        UUID workspace=UUID.randomUUID();
        Provider provider=fakeProvider(workspace,false,false);
        assertThrows(ApiException.class,()->service.workspaceSheetToken(workspace,true));
        doThrow(new ApiException(HttpStatus.FORBIDDEN,"Denied")).when(access).owner(workspace);
        assertEquals(HttpStatus.FORBIDDEN,assertThrows(ApiException.class,()->service.workspaceSheetToken(workspace,false)).status);
        assertEquals(0,provider.creations().get());
        assertEquals(0,provider.tokens().get());
    }

    @Test void wrongWorkspaceMarkerNeverImpersonated() {
        configure(true, "");
        UUID workspace=UUID.randomUUID();
        Provider provider=fakeProvider(workspace,true,true);
        assertEquals(HttpStatus.CONFLICT,assertThrows(ApiException.class,()->service.workspaceSheetToken(workspace,false)).status);
        assertEquals(0,provider.creations().get());
        assertEquals(0,provider.tokens().get());
    }
}
