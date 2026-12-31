package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsProxyHealthTest {
    @Test void verifiesTransportAndGrantIndependence() throws Exception {
        ThreadsProxyHealthSmoke.main(new String[0]);
    }

    @Test void diagnosticsStillRequireWorkspaceAdminAndConfiguredRoute() {
        var access=mock(AccessService.class);
        var routes=mock(ThreadsEgressRoutes.class);
        var controller=new ThreadsEgressController(null,null,access,routes,null);
        var workspace=UUID.randomUUID();
        doThrow(new ApiException(HttpStatus.FORBIDDEN,"fixture denied")).when(access).admin(workspace);
        assertThrows(ApiException.class,()->controller.health(workspace,"fixture"));
        verifyNoInteractions(routes);
        doNothing().when(access).admin(workspace);
        assertThrows(ApiException.class,()->controller.health(workspace,"fixture"));
        verify(routes,never()).probe(anyString());
        when(routes.known("fixture")).thenReturn(true);
        var probe=new ThreadsEgressRoutes.Probe(false,null,"CONNECT_TIMEOUT");
        when(routes.probe("fixture")).thenReturn(probe);
        // No grant/DB dependency is provided; diagnostics must not use them.
        assertEquals(probe,controller.health(workspace,"fixture"));
    }
}
