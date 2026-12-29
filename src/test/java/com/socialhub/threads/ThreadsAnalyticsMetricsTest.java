package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ThreadsAnalyticsMetricsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void officialLifetimeResponsePreservesZeroAndSeparateShares() throws Exception {
        var metrics=ThreadsAnalyticsMetrics.parse(json.readTree("""
                {"data":[
                  {"name":"views","period":"lifetime","values":[{"value":1000}]},
                  {"name":"likes","period":"lifetime","values":[{"value":100}]},
                  {"name":"replies","period":"lifetime","values":[{"value":10}]},
                  {"name":"reposts","period":"lifetime","values":[{"value":3}]},
                  {"name":"quotes","period":"lifetime","values":[{"value":0}]},
                  {"name":"shares","period":"lifetime","values":[{"value":7}]}
                ]}
                """));
        assertNotNull(metrics);
        assertEquals(113L, metrics.engagement());
        assertEquals(7L, metrics.shares());
        assertEquals(0L, metrics.quotes());
        assertEquals(1000L, metrics.value(ThreadsAnalyticsMetrics.Sort.VIEWS));
    }

    @Test void missingDataDoesNotBecomeZeroOrRank() throws Exception {
        var m=ThreadsAnalyticsMetrics.parse(json.readTree("""
                {"data":[{"name":"likes","values":[{"value":0}]},
                         {"name":"shares","values":[{"value":-1}]}]}
                """));
        assertNotNull(m);
        assertEquals(0L,m.likes());
        assertNull(m.shares());
        assertNull(m.engagement());
        assertNull(m.value(ThreadsAnalyticsMetrics.Sort.REPLIES));
    }

    @Test void rejectsAmbiguousAndNonLifetimeResponses() throws Exception {
        assertNull(ThreadsAnalyticsMetrics.parse(json.readTree("""
                {"data":[{"name":"likes","values":[{"value":4}]},{"name":"likes","values":[{"value":5}]}]}
                """)));
        assertNull(ThreadsAnalyticsMetrics.parse(json.readTree("""
                {"data":[{"name":"likes","period":"day","values":[{"value":4}]}]}
                """)));
        assertNull(ThreadsAnalyticsMetrics.parse(json.readTree("""
                {"data":[{"name":"likes","values":[{"value":"4"}]}]}
                """)));
        assertNull(ThreadsAnalyticsMetrics.parse(json.readTree("""
                {"error":{"code":200},"data":[{"name":"likes","values":[{"value":4}]}]}
                """)));
        assertNull(ThreadsAnalyticsMetrics.parse(json.readTree("{\"data\":[]}")));
    }

    @Test void overflowCannotProduceNegativeScore() {
        var m=new ThreadsAnalyticsMetrics.Metrics(1L,Long.MAX_VALUE,1L,0L,0L,null);
        assertNull(m.engagement());
    }

    @Test void oauthScopeIsExplicitPerAppAndDefaultUnchanged() {
        assertEquals("threads_basic,threads_content_publish",ThreadsAnalyticsMetrics.oauthScope("123",null,false));
        assertEquals("threads_basic,threads_content_publish,threads_manage_replies",
                ThreadsAnalyticsMetrics.oauthScope("123","1234, 456",true));
        assertEquals("threads_basic,threads_content_publish,threads_manage_replies,threads_manage_insights",
                ThreadsAnalyticsMetrics.oauthScope("123","456, 123",true));
    }
}
