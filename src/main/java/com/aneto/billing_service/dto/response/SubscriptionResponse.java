package com.aneto.billing_service.dto.response;

import com.aneto.billing_service.enums.SubscriptionStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record SubscriptionResponse(
        boolean hasSubscription,
        UUID userPublicId,
        String planCode,
        String moduleCode,
        SubscriptionStatus status,
        boolean cancelAtPeriodEnd,
        Instant currentPeriodStart,
        Instant currentPeriodEnd,
        String stripeSubscriptionId,
        List<String> activeModuleCodes
) {
    public SubscriptionResponse(
            boolean hasSubscription,
            UUID userPublicId,
            String planCode,
            String moduleCode,
            SubscriptionStatus status,
            boolean cancelAtPeriodEnd,
            Instant currentPeriodStart,
            Instant currentPeriodEnd,
            String stripeSubscriptionId
    ) {
        this(
                hasSubscription,
                userPublicId,
                planCode,
                moduleCode,
                status,
                cancelAtPeriodEnd,
                currentPeriodStart,
                currentPeriodEnd,
                stripeSubscriptionId,
                moduleCode != null && !moduleCode.isBlank() ? List.of(moduleCode) : List.of()
        );
    }
}