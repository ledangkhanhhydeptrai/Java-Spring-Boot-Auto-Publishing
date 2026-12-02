package com.socialhub.maintenance;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

/** Block all new HTTP operations during maintenance; health remains available. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MaintenanceHttpFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if ("GET".equals(request.getMethod()) &&
                (request.getContextPath() + "/actuator/health").equals(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) {
                response.setStatus(503);
                response.setHeader("Retry-After", "60");
                response.setHeader("Cache-Control", "no-store");
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":\"MAINTENANCE\",\"message\":\"SocialHub is temporarily unavailable\"}");
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
