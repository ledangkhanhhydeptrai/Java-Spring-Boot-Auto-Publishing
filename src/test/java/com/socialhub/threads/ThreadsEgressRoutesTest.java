package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ThreadsEgressRoutesTest {
    @TempDir Path directory;
    @Test void assignedRouteIsFixedAndMissingRouteDoesNotFallBack() throws Exception{
        var db=mock(JdbcTemplate.class);
        var path=directory.resolve("routes.json");
        Files.writeString(path,"""
            [{"key":"company-a","host":"proxy.example.invalid","port":8080}]
            """);
        var routes=new ThreadsEgressRoutes(db,new ObjectMapper(),path.toString());
        routes.load();
        assertTrue(routes.configured());
        assertEquals(List.of("company-a"),routes.keys());
        UUID account=UUID.randomUUID();
        when(db.query(eq("SELECT proxy_key FROM threads_egress_bindings WHERE account_id=?"),
            org.mockito.ArgumentMatchers.<RowMapper<String>>any(),eq(account))).thenReturn(List.of("company-a"));
        var selected=routes.forAccount(account).proxy().orElseThrow().select(URI.create("https://graph.threads.net/v1.0/me"));
        assertEquals(1,selected.size());
        assertEquals(Proxy.Type.HTTP,selected.getFirst().type());
        assertEquals(8080,((InetSocketAddress)selected.getFirst().address()).getPort());
        when(db.query(eq("SELECT proxy_key FROM threads_egress_bindings WHERE account_id=?"),
            org.mockito.ArgumentMatchers.<RowMapper<String>>any(),eq(account))).thenReturn(List.of("removed-route"));
        assertThrows(IllegalStateException.class,()->routes.forAccount(account));
    }
    @Test void unboundAccountKeepsDefaultClientAndUnknownProbeDoesNotConnect() {
        var db=mock(JdbcTemplate.class);
        var routes=new ThreadsEgressRoutes(db,new ObjectMapper(),"");
        routes.load();
        UUID account=UUID.randomUUID();
        when(db.query(eq("SELECT proxy_key FROM threads_egress_bindings WHERE account_id=?"),
            org.mockito.ArgumentMatchers.<RowMapper<String>>any(),eq(account))).thenReturn(List.of());
        assertSame(routes.forAccount(account),routes.forAccount(account));
        assertEquals("ROUTE_UNAVAILABLE",routes.probe("unknown").state());
        assertFalse(routes.probe("unknown").reachable());
    }
    @Test void capacityFiveIsSharedAndRejectsSixthAssignment(){
        var routes=new ThreadsEgressRoutes(mock(JdbcTemplate.class),new ObjectMapper(),"");
        assertEquals(5,routes.capacity());
        assertTrue(routes.hasCapacity(4));
        assertFalse(routes.hasCapacity(5));
        assertFalse(routes.hasCapacity(6));
    }
    @Test void invalidConfigDoesNotExposeOrEnablePartialRoutes() throws Exception{
        var db=mock(JdbcTemplate.class);
        var path=directory.resolve("invalid.json");
        Files.writeString(path,"""
            [{"key":"ok","host":"proxy.example.invalid","port":8080},
             {"key":"bad","host":"https://invalid/path","port":8080}]
            """);
        var routes=new ThreadsEgressRoutes(db,new ObjectMapper(),path.toString());
        routes.load();
        assertFalse(routes.configured());
        assertTrue(routes.keys().isEmpty());
    }
}
