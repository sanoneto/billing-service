package com.aneto.billing_service.controller;

import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.aneto.billing_service.dto.response.CheckoutSessionResponse;
import com.aneto.billing_service.dto.response.PaymentHistoryResponse;
import com.aneto.billing_service.dto.response.SubscriptionResponse;
import com.aneto.billing_service.service.BillingService;
import com.stripe.exception.StripeException;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/billing")
@RequiredArgsConstructor
public class BillingController {

    private final BillingService billingService;

    @PostMapping("/checkout")
    public ResponseEntity<CheckoutSessionResponse> createCheckout(
            @RequestBody @Valid CreateCheckoutRequest request
    ) throws StripeException {
        return ResponseEntity.ok(billingService.createCheckoutSession(request));
    }

    @PostMapping("/portal/{userPublicId}")
    public ResponseEntity<?> createPortal(
            @PathVariable UUID userPublicId,
            @RequestHeader(value = "X-User-Public-Id", required = false) String headerUserId,
            @RequestHeader(value = "X-User-Role", required = false) String headerRole,
            Authentication authentication
    ) throws StripeException {
        UUID authUserId = resolveAuthenticatedUserId(authentication, headerUserId);
        String authRole = resolveAuthenticatedRole(authentication, headerRole);
        enforceOwnerOrAdmin(userPublicId, authUserId, authRole);

        String url = billingService.createCustomerPortalUrl(userPublicId);
        return ResponseEntity.ok(Map.of("url", url));
    }

    @PostMapping("/subscription/{userPublicId}/cancel")
    public ResponseEntity<SubscriptionResponse> cancelSubscription(
            @PathVariable UUID userPublicId,
            @RequestParam(value = "subscriptionId", required = false) String stripeSubscriptionId,
            @RequestParam(value = "immediate", defaultValue = "false") boolean immediate,
            @RequestHeader(value = "X-User-Public-Id", required = false) String headerUserId,
            @RequestHeader(value = "X-User-Role", required = false) String headerRole,
            Authentication authentication
    ) throws StripeException {
        UUID authUserId = resolveAuthenticatedUserId(authentication, headerUserId);
        String authRole = resolveAuthenticatedRole(authentication, headerRole);
        enforceOwnerOrAdmin(userPublicId, authUserId, authRole);

        return ResponseEntity.ok(
                billingService.cancelSubscription(
                        userPublicId,
                        stripeSubscriptionId,
                        immediate,
                        authUserId,
                        authRole
                )
        );
    }

    @GetMapping("/subscription/{userPublicId}")
    public ResponseEntity<SubscriptionResponse> getSubscription(@PathVariable UUID userPublicId) {
        return ResponseEntity.ok(billingService.getSubscriptionByUserPublicId(userPublicId));
    }

    @GetMapping("/payments/{userPublicId}")
    public ResponseEntity<List<PaymentHistoryResponse>> getPayments(@PathVariable UUID userPublicId) {
        return ResponseEntity.ok(billingService.getPaymentHistory(userPublicId));
    }

    @PostMapping("/webhook")
    public ResponseEntity<String> handleWebhook(
            @RequestBody String payload,
            @RequestHeader("Stripe-Signature") String sigHeader
    ) {
        billingService.handleWebhook(payload, sigHeader);
        return ResponseEntity.ok("OK");
    }

    @PostMapping("/checkout/confirm")
    public ResponseEntity<SubscriptionResponse> confirmCheckout(@RequestParam("sessionId") String sessionId) throws StripeException {
        return ResponseEntity.ok(billingService.confirmCheckoutSession(sessionId));
    }

    private void enforceOwnerOrAdmin(UUID targetUserPublicId, UUID authUserId, String authRole) {
        boolean isAdmin = "ADMIN".equalsIgnoreCase(authRole) || "ROLE_ADMIN".equalsIgnoreCase(authRole);
        if (isAdmin) {
            return;
        }
        if (authUserId == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Utilizador não autenticado."
            );
        }
        if (!authUserId.equals(targetUserPublicId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Sem permissão para gerir subscrições de outro utilizador."
            );
        }
    }

    private UUID resolveAuthenticatedUserId(Authentication authentication, String headerUserId) {
        if (headerUserId != null && !headerUserId.isBlank()) {
            try {
                return UUID.fromString(headerUserId.trim());
            } catch (IllegalArgumentException ignored) {
            }
        }

        if (authentication != null) {
            Object principal = authentication.getPrincipal();
            if (principal instanceof UUID uuid) {
                return uuid;
            }
            if (principal != null) {
                try {
                    return UUID.fromString(principal.toString().trim());
                } catch (IllegalArgumentException ignored) {
                }
            }

            String name = authentication.getName();
            if (name != null && !name.isBlank()) {
                try {
                    return UUID.fromString(name.trim());
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        return null;
    }

    private String resolveAuthenticatedRole(Authentication authentication, String headerRole) {
        if (authentication != null && authentication.getAuthorities() != null) {
            for (GrantedAuthority authority : authentication.getAuthorities()) {
                String auth = authority.getAuthority();
                if (auth != null && !auth.isBlank()) {
                    return auth.replaceFirst("^ROLE_", "").toUpperCase();
                }
            }
        }
        if (headerRole != null && !headerRole.isBlank()) {
            return headerRole.replaceFirst("^ROLE_", "").trim().toUpperCase();
        }
        return "USER";
    }
}