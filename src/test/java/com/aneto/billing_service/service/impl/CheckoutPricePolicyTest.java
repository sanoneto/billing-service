package com.aneto.billing_service.service.impl;

import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.controller.BillingController;
import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.aneto.billing_service.repository.SubscriptionRepository;
import com.stripe.model.Price;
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
    private final BillingController api = new BillingController(new BillingServiceImpl(repo,null,null,cfg));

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
}
