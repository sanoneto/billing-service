package com.aneto.billing_service.controller;

import com.aneto.billing_service.service.BillingService;
import com.aneto.billing_service.service.DashboardBillingService;
import com.aneto.billing_service.models.DashboardPlan;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingControllerTest {
    @Test void onlyAdministratorsCanGrantOrInspectAnotherAccountsTrial() {
        var dashboard = mock(DashboardBillingService.class);
        var controller = new BillingController(mock(BillingService.class), dashboard);
        UUID user = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        var request = new BillingController.DashboardCheckout(DashboardPlan.PROACT_PESSOAL, null);
        var ordinary = new UsernamePasswordAuthenticationToken(user, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> controller.grantDashboardTrial(target, request, ordinary)).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> controller.adminTrialPlans(target, null, ordinary)).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> controller.trialCompanies(target, ordinary)).getStatusCode().value());
        verifyNoInteractions(dashboard);
        controller.startDashboardTrial(request, ordinary);
        verify(dashboard).startTrial(user, DashboardPlan.PROACT_PESSOAL, null, user);
        var admin = new UsernamePasswordAuthenticationToken(user, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        controller.grantDashboardTrial(target, request, admin);
        verify(dashboard).startTrial(target, DashboardPlan.PROACT_PESSOAL, null, user);
    }

    @Test void accessIsCheckedBeforeBilling() throws Exception {
        var service = mock(BillingService.class);
        var controller = new BillingController(service, mock(DashboardBillingService.class));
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

    @Test void dashboardCheckoutUsesAuthenticatedAccount() throws Exception {
        var dashboard = mock(DashboardBillingService.class);
        var controller = new BillingController(mock(BillingService.class), dashboard);
        var me = UUID.randomUUID();
        var company = UUID.randomUUID();
        var request = new BillingController.DashboardCheckout(DashboardPlan.GESTAO_FATURAS, company);
        assertEquals(401, assertThrows(ResponseStatusException.class,
                () -> controller.checkoutDashboards(request, null)).getStatusCode().value());
        var actor = new UsernamePasswordAuthenticationToken(me, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        controller.checkoutDashboards(request, actor);
        verify(dashboard).checkout(me, DashboardPlan.GESTAO_FATURAS, company);
    }
}
