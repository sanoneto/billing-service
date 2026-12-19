package com.aneto.billing_service.security;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Component
public class GatewayAuthFilter extends OncePerRequestFilter {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI identity;
    public GatewayAuthFilter(@Value("${URI_AUTH_SERVICE:http://localhost:8081}") String auth) {
        identity = URI.create(auth).resolve("/internal/session/identity");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/") || "/api/v1/billing/webhook".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String bearer = request.getHeader("Authorization");
        if (bearer == null || !bearer.startsWith("Bearer ") || bearer.length() <= 7) {
            response.setStatus(401);
            return;
        }
        try {
            var check = HttpRequest.newBuilder(identity).timeout(Duration.ofSeconds(4))
                    .header("Authorization", bearer).GET().build();
            var result = client.send(check, HttpResponse.BodyHandlers.discarding());
            if (result.statusCode() != 204) {
                response.setStatus(result.statusCode() == 401 || result.statusCode() == 403 ? 401 : 503);
                return;
            }
            UUID account = UUID.fromString(result.headers().firstValue("X-Account-Id").orElse(""));
            String role = result.headers().firstValue("X-Account-Authority").orElse("");
            if (!role.matches("ROLE_[A-Z0-9_]+")) {
                response.setStatus(403);
                return;
            }
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    account, null, List.of(new SimpleGrantedAuthority(role))));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            response.setStatus(503);
            return;
        } catch (IOException | IllegalArgumentException unavailable) {
            response.setStatus(503);
            return;
        }
        chain.doFilter(request, response);
    }
}
