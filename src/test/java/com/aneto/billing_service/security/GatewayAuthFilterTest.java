package com.aneto.billing_service.security;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.security.core.context.SecurityContextHolder;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class GatewayAuthFilterTest {
    @Test void verifiesIdentityAndRejectsRevokedSession() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var id = UUID.randomUUID();
        server.createContext("/internal/session/identity", ex -> {
            ex.getResponseHeaders().set("X-Account-Id",id.toString());
            ex.getResponseHeaders().set("X-Account-Authority","ROLE_USER");
            ex.sendResponseHeaders("Bearer active".equals(ex.getRequestHeaders().getFirst("Authorization")) ? 204 : 401,-1);
            ex.close();
        });
        server.start();
        try {
            var filter = new GatewayAuthFilter("http://127.0.0.1:"+server.getAddress().getPort());
            for(String token : new String[]{"active","revoked",""}) {
                SecurityContextHolder.clearContext();
                var req = new MockHttpServletRequest("GET","/api/private");
                req.addHeader("X-User-Role","ADMIN");
                if (!token.isEmpty()) req.addHeader("Authorization","Bearer "+token);
                var res = new MockHttpServletResponse();
                filter.doFilter(req,res,(r,w)-> {
                    assertEquals("active",token);
                    var actor = SecurityContextHolder.getContext().getAuthentication();
                    assertEquals(id, actor.getPrincipal());
                    assertEquals("ROLE_USER",actor.getAuthorities().iterator().next().getAuthority());
                });
                assertEquals(token.equals("active") ? 200 : 401,res.getStatus());
            }
        } finally { server.stop(0); SecurityContextHolder.clearContext(); }
    }
}
