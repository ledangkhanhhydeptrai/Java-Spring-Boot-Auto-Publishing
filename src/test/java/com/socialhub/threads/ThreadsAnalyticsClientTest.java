package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ThreadsAnalyticsClientTest {
    private final ObjectMapper json=new ObjectMapper();
    private final ThreadsAnalyticsClient client=new ThreadsAnalyticsClient(json);

    @Test void verifiesScopeOnlyAfterExactIssuerAndSubject() throws Exception {
        var good=json.readTree("""
                {"data":{"is_valid":true,"app_id":"123","user_id":"456","scopes":
                  ["threads_basic","threads_content_publish","threads_manage_insights"]}}
                """);
        assertEquals(ThreadsAnalyticsClient.State.OK,ThreadsAnalyticsClient.verifyScope(good,"123","456"));
        assertEquals(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED,ThreadsAnalyticsClient.verifyScope(good,"124","456"));
        assertEquals(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED,ThreadsAnalyticsClient.verifyScope(good,"123","999"));
        var missing=json.readTree("""
                {"data":{"is_valid":true,"user_id":"456","scopes":["threads_basic","threads_content_publish"]}}
                """);
        assertEquals(ThreadsAnalyticsClient.State.INSIGHTS_SCOPE_REQUIRED,ThreadsAnalyticsClient.verifyScope(missing,"123","456"));
    }

    @Test void policyRejectionNeverClassifiedAsTechnicalOutage() throws Exception {
        assertEquals(ThreadsAnalyticsClient.State.PROVIDER_REJECTED,ThreadsAnalyticsClient.classifyHttp(503,json.readTree("""
                {"error":{"code":200,"error_subcode":5258006}}
                """)));
        assertEquals(ThreadsAnalyticsClient.State.RATE_LIMITED,ThreadsAnalyticsClient.classifyHttp(429,null));
        assertEquals(ThreadsAnalyticsClient.State.TEMPORARY_UNAVAILABLE,ThreadsAnalyticsClient.classifyHttp(503,null));
        assertEquals(ThreadsAnalyticsClient.State.PROVIDER_REJECTED,ThreadsAnalyticsClient.classifyHttp(302,null));
    }

    @Test void invalidMediaAndRedirectClientsNeverMakeRemoteRequest() throws Exception {
        HttpClient http=mock(HttpClient.class);
        assertEquals(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED,client.read(http,"../me","fixture").state());
        verifyNoInteractions(http);
        when(http.followRedirects()).thenReturn(HttpClient.Redirect.ALWAYS);
        assertEquals(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED,client.read(http,"123","fixture").state());
        verify(http,never()).send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test void insightUsesOneReadWithBearerAndNoRetry() throws Exception {
        HttpClient http=mock(HttpClient.class);
        @SuppressWarnings("unchecked") HttpResponse<String> response=mock(HttpResponse.class);
        when(http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
        when(http.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any())).thenReturn(response);
        when(response.statusCode()).thenReturn(429);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("1800")),(k,v)->true));
        when(response.body()).thenReturn("{\"error\":{\"code\":4}}");
        var result=client.read(http,"123","fixture");
        assertEquals(ThreadsAnalyticsClient.State.RATE_LIMITED,result.state());
        assertEquals(1800L,result.retryAfterSeconds());
        var request=ArgumentCaptor.forClass(HttpRequest.class);
        verify(http,times(1)).send(request.capture(),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        assertEquals("GET",request.getValue().method());
        assertEquals("graph.threads.com",request.getValue().uri().getHost());
        assertEquals("/v1.0/123/insights",request.getValue().uri().getPath());
        assertEquals("Bearer fixture",request.getValue().headers().firstValue("Authorization").orElseThrow());
        assertFalse(request.getValue().uri().toString().contains("fixture"));
    }
}
