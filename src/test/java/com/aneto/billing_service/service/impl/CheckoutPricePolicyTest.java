package com.aneto.billing_service.service.impl;

import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.controller.BillingController;
import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.aneto.billing_service.repository.SubscriptionRepository;
import com.stripe.model.Price;
import com.aneto.billing_service.service.DashboardBillingService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CheckoutPricePolicyTest {
    private final UUID test = UUID.randomUUID(), other = UUID.randomUUID();
    private final StripePriceProperties cfg = new StripePriceProperties();
    private final SubscriptionRepository repo = mock(SubscriptionRepository.class);
    private final DashboardBillingService dashboard = mock(DashboardBillingService.class);
    private final BillingController api = new BillingController(new BillingServiceImpl(repo,null,null,cfg,dashboard),dashboard);

    @Test void dashboardPriceCannotBypassCompanyCheckout() {
        when(dashboard.dashboardPrice("price_paid")).thenReturn(true);
        denied(other, "USER", request(other, "PRO", "price_paid"));
    }

    CheckoutPricePolicyTest() {
        cfg.getPrices().put("pro","price_paid");
        cfg.setTestUserId(test);
        cfg.setTestPriceId("price_free");
        cfg.setTestModule("PRO");
    }

    private CreateCheckoutRequest request(UUID id, String module, String price) {
        return new CreateCheckoutRequest(id,"test","test@example.invalid","PRO",module,price);
    }

    private void denied(UUID actor, String role, CreateCheckoutRequest body) {
        var auth = new UsernamePasswordAuthenticationToken(actor,null,List.of(new SimpleGrantedAuthority(role)));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.createCheckout(body,auth)).getStatusCode().value());
        verifyNoInteractions(repo);
    }

    @Test void rejectsManipulatedRequestsBeforeStripe() {
        try(var stripe=mockStatic(Price.class)) {
            denied(other,"ROLE_USER",request(test,null,"price_free"));
            denied(other,"ROLE_ADMIN",request(test,null,"price_free"));
            denied(other,"ROLE_USER",request(other,null,"price_free"));
            denied(test,"ROLE_USER",request(test,"OTHER","price_free"));
            denied(other,"ROLE_USER",request(other,"OTHER","price_paid"));
            denied(other,"ROLE_USER",request(other,null,"price_unknown"));
            cfg.getPrices().put("OTHER","price_paid");
            denied(other,"ROLE_USER",request(other,null,"price_paid"));
            cfg.setTestUserId(null);
            denied(test,"ROLE_USER",request(test,null,"price_free"));
            stripe.verifyNoInteractions();
        }
    }

    @Test void verifiesAmountsAndProductBeforePersistence() throws Exception {
        try(var stripe=mockStatic(Price.class)) {
            Price p = new Price();
            p.setId("price_free");
            p.setCurrency("eur");
            p.setActive(true);
            p.setBillingScheme("per_unit");
            p.setRecurring(new Price.Recurring());
            p.getRecurring().setUsageType("licensed");
            p.getRecurring().setIntervalCount(1L);
            p.getRecurring().setInterval("month");
            p.setUnitAmountDecimal(BigDecimal.ZERO);
            stripe.when(()->Price.retrieve("price_free")).thenReturn(p);
            assertEquals("price_free",CheckoutPricePolicy.authorize(cfg,request(test,null,p.getId()),test,"PRO","PRO"));
            p.setUnitAmountDecimal(BigDecimal.ONE);
            denied(test,"ROLE_USER",request(test,null,p.getId()));
            p.setId("price_paid");
            stripe.when(()->Price.retrieve("price_paid")).thenReturn(p);
            assertEquals("price_paid",CheckoutPricePolicy.authorize(cfg,request(other,null,p.getId()),other,"PRO","PRO"));
            p.setUnitAmountDecimal(BigDecimal.ZERO);
            denied(other,"ROLE_USER",request(other,null,p.getId()));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "PLANOS_TREINOS,month,999", "PLANOS_TREINOS,year,9900",
        "GESTAO_HORAS,month,799", "GESTAO_HORAS,year,7900",
        "AGENDA,month,499", "AGENDA,year,4900",
        "DASHBOARDS_UTILIDADES,month,499", "DASHBOARDS_UTILIDADES,year,4900",
        "SUITE_COMPLETA,month,1999", "SUITE_COMPLETA,year,19900"
    })
    void supportsOnlyConfiguredProductAndCycle(String module, String cycle, long cents) throws Exception {
        cfg.getPrices().put(module,"price_month");
        cfg.getYearlyPrices().put(module,"price_year");
        String id = "price_" + cycle;
        var body = new CreateCheckoutRequest(other,"user","test@example.invalid",module,null,id);
        try (var stripe = mockStatic(Price.class)) {
            var price = new Price();
            price.setActive(true);
            price.setCurrency("eur");
            price.setId(id);
            price.setUnitAmountDecimal(BigDecimal.valueOf(cents));
            price.setBillingScheme("per_unit");
            price.setRecurring(new Price.Recurring());
            price.getRecurring().setInterval(cycle);
            price.getRecurring().setIntervalCount(1L);
            price.getRecurring().setUsageType("licensed");
            stripe.when(() -> Price.retrieve(id)).thenReturn(price);
            assertEquals(id,CheckoutPricePolicy.authorize(cfg,body,other,module,module));
            denied(other,"ROLE_USER",request(other,null,id));
            price.getRecurring().setInterval(cycle.equals("year") ? "month" : "year");
            denied(other,"ROLE_USER",body);
            cfg.getYearlyPrices().put(module,"price_month");
            denied(other,"ROLE_USER",body);
        }
    }

    @Test void bindsTenExternalSlots() throws Exception {
        var env = new org.springframework.core.env.StandardEnvironment();
        var values = new java.util.HashMap<String,Object>();
        var names = java.util.Map.of("PLANOS_TREINOS","PLANOS","GESTAO_HORAS","HORAS","AGENDA","AGENDA",
                "DASHBOARDS_UTILIDADES","DASHBOARDS","SUITE_COMPLETA","SUITE");
        names.forEach((code,name) -> {
            values.put("STRIPE_PRICE_"+name+"_MONTHLY",code+"M");
            values.put("STRIPE_PRICE_"+name+"_YEARLY",code+"Y");
        });
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test",values));
        var resource = new org.springframework.core.io.ClassPathResource("application.yaml");
        new org.springframework.boot.env.YamlPropertySourceLoader().load("config",resource)
                .forEach(env.getPropertySources()::addLast);
        var bound = org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("stripe",StripePriceProperties.class).get();
        names.keySet().forEach(code -> {
            assertEquals(code+"M",bound.getPrices().get(code));
            assertEquals(code+"Y",bound.getYearlyPrices().get(code));
        });
    }
}
