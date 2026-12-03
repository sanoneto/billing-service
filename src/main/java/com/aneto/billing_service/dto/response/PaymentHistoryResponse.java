package com.aneto.billing_service.dto.response;

import com.aneto.billing_service.enums.PaymentStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

public record PaymentHistoryResponse(
        Long id,
        String stripeInvoiceId,
        String planCode,
        String moduleCode,
        BigDecimal amount,
        String currency,
        PaymentStatus status,
        String description,
        String hostedInvoiceUrl,
        String invoicePdfUrl,
        Instant paidAt,
        LocalDateTime createdAt
) {
}