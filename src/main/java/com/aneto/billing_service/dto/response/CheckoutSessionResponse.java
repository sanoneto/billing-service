package com.aneto.billing_service.dto.response;

public record CheckoutSessionResponse(
        String sessionId,
        String checkoutUrl
) {}