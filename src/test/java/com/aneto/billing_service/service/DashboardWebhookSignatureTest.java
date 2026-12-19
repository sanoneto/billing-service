package com.aneto.billing_service.service;

import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.repository.PaymentHistoryRepository;
import com.aneto.billing_service.repository.SubscriptionRepository;
import com.aneto.billing_service.service.impl.BillingServiceImpl;
import com.stripe.Stripe;
import com.stripe.model.checkout.Session;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class DashboardWebhookSignatureTest {
    @Test void onlySignedDashboardEventsReachTheNewHandler() throws Exception {
        String secret = "whsec_proact_fixture_webhook";
        long time = Instant.now().getEpochSecond();
        var dashboards = mock(DashboardBillingService.class);
        var subscriptions = mock(SubscriptionRepository.class);
        var billing = new BillingServiceImpl(subscriptions, mock(PaymentHistoryRepository.class),
                mock(RabbitTemplate.class), new StripePriceProperties(), dashboards);
        ReflectionTestUtils.setField(billing, "webhookSecret", secret);
        String payload = """
                {"id":"evt_proact_fixture","type":"checkout.session.completed","api_version":"%s",
                 "data":{"object":{"object":"checkout.session","id":"cs_test_proact_fixture",
                 "livemode":false,"metadata":{"proactDashboardCheckout":"b507ecce-a9b2-4b89-b77c-d8dfb5167a18"}}}}
                """.formatted(Stripe.API_VERSION);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal((time + "." + payload).getBytes(StandardCharsets.UTF_8)));
        assertThrows(SecurityException.class, () -> billing.handleWebhook(payload, "t=" + time + ",v1=00"));
        verifyNoInteractions(dashboards);
        verifyNoInteractions(subscriptions);
        when(dashboards.routeSubscriptionEvent(any())).thenReturn(true);
        when(subscriptions.claimWebhook("evt_proact_fixture")).thenReturn(1, 0);
        billing.handleWebhook(payload, "t=" + time + ",v1=" + signature);
        billing.handleWebhook(payload, "t=" + time + ",v1=" + signature);
        verify(dashboards).routeSubscriptionEvent(argThat(object -> object instanceof Session session
                && "cs_test_proact_fixture".equals(session.getId())));
        verify(subscriptions, times(2)).claimWebhook("evt_proact_fixture");
        verifyNoMoreInteractions(subscriptions);
    }
}
