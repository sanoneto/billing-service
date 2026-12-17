package com.aneto.billing_service.controller;

import com.aneto.billing_service.service.BillingService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingControllerTest {
    @Test void accessIsCheckedBeforeBilling() throws Exception {
        var service = mock(BillingService.class);
        var controller = new BillingController(service);
        var me = UUID.randomUUID();
        var other = UUID.randomUUID();
        var actor = new UsernamePasswordAuthenticationToken(me,null,List.of(new SimpleGrantedAuthority("ROLE_USER")));
        assertEquals(401,assertThrows(ResponseStatusException.class,()->controller.getPayments(me,null)).getStatusCode().value());
        assertThrows(ResponseStatusException.class,()->controller.getSubscription(other,actor));
        assertThrows(ResponseStatusException.class,()->controller.getPayments(other,actor));
        assertThrows(ResponseStatusException.class,()->controller.cancelSubscription(other,null,false,actor));
        assertThrows(ResponseStatusException.class,()->controller.createPortal(other,actor));
        verifyNoInteractions(service);
        controller.getPayments(me,actor);
        verify(service).getPaymentHistory(me);
    }
}
