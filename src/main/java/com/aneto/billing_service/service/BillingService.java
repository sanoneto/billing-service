package com.aneto.billing_service.service;

import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.aneto.billing_service.dto.response.CheckoutSessionResponse;
import com.aneto.billing_service.dto.response.PaymentHistoryResponse;
import com.aneto.billing_service.dto.response.SubscriptionResponse;
import com.stripe.exception.StripeException;
import com.stripe.model.Invoice;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;

import java.util.List;
import java.util.UUID;

public interface BillingService {

    CheckoutSessionResponse createCheckoutSession(CreateCheckoutRequest request, UUID actor) throws StripeException;

    String createCustomerPortalUrl(UUID userPublicId) throws StripeException;

    SubscriptionResponse cancelSubscription(
            UUID targetUserPublicId,
            String stripeSubscriptionId,
            boolean immediate,
            UUID authenticatedUserPublicId,
            String authenticatedRole
    ) throws StripeException;

    SubscriptionResponse getSubscriptionByUserPublicId(UUID userPublicId);

    List<PaymentHistoryResponse> getPaymentHistory(UUID userPublicId);

    void handleWebhook(String payload, String sigHeader);

    void handleCheckoutCompleted(String eventId, Session session);

    void handleInvoicePaid(String eventId, Invoice invoice);

    void handleInvoicePaymentFailed(String eventId, Invoice invoice);

    void handleSubscriptionUpdated(String eventId, Subscription stripeSub);

    void handleSubscriptionDeleted(String eventId, Subscription stripeSub);

    SubscriptionResponse confirmCheckoutSession(String sessionId, UUID actor) throws StripeException;
}