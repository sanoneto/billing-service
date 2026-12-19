package com.aneto.billing_service.service.impl;

import com.aneto.billing_service.repository.SubscriptionRepository;
import com.aneto.billing_service.service.DashboardBillingService;
import com.stripe.net.Webhook;
import com.stripe.model.Event;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class WebhookReceiptTest {
    @Test void signedEventIsProcessedOnce() throws Exception {
        var repo = mock(SubscriptionRepository.class);
        var rabbit = mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
        var service = new BillingServiceImpl(repo, null, rabbit, null, mock(DashboardBillingService.class));
        String secret = java.util.UUID.randomUUID().toString();
        ReflectionTestUtils.setField(service, "webhookSecret", secret);
        var sub = com.aneto.billing_service.models.Subscription.builder()
                .username("test").userPublicId(java.util.UUID.randomUUID()).build();
        when(repo.findByStripeSubscriptionId("sub_test")).thenReturn(java.util.Optional.of(sub));
        when(repo.claimWebhook("evt_test")).thenReturn(1, 0);
        String payload = """
            {"id":"evt_test","object":"event","api_version":"%s","type":"customer.subscription.updated",
             "data":{"object":{"id":"sub_test","object":"subscription","status":"active"}}}
            """.formatted(com.stripe.Stripe.API_VERSION);
        long now = java.time.Instant.now().getEpochSecond();
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = "t=" + now + ",v1=" + java.util.HexFormat.of().formatHex(
                mac.doFinal((now + "." + payload).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        service.handleWebhook(payload, signature);
        sub.setLastProcessedEventId("evt_later");
        service.handleWebhook(payload, signature);
        verify(repo, times(1)).save(sub);
        assertEquals("evt_later", sub.getLastProcessedEventId());
    }

    @Test void authenticateBeforeClaimAndIgnoreRedelivery() throws Exception {
        var repo = mock(SubscriptionRepository.class);
        var service = new BillingServiceImpl(repo, null, null, null, mock(DashboardBillingService.class));
        ReflectionTestUtils.setField(service, "webhookSecret", "test");
        assertThrows(SecurityException.class, () -> service.handleWebhook("{}", "t=1,v1=bad"));
        verifyNoInteractions(repo);
        try (var stripe = mockStatic(Webhook.class)) {
            var event = new Event();
            event.setId("evt_test");
            event.setType("customer.subscription.updated");
            stripe.when(() -> Webhook.constructEvent("{}", "signed", "test")).thenReturn(event);
            when(repo.claimWebhook("evt_test")).thenReturn(0);
            service.handleWebhook("{}", "signed");
            verify(repo).claimWebhook("evt_test");
            verifyNoMoreInteractions(repo);
        }
    }
}
