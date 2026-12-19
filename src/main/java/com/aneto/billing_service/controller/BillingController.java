package com.aneto.billing_service.controller;

import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.aneto.billing_service.dto.response.CheckoutSessionResponse;
import com.aneto.billing_service.dto.response.PaymentHistoryResponse;
import com.aneto.billing_service.dto.response.SubscriptionResponse;
import com.aneto.billing_service.service.BillingService;
import com.aneto.billing_service.service.DashboardBillingService;
import com.aneto.billing_service.models.DashboardPlan;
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
    private final DashboardBillingService dashboardBilling;

    @GetMapping("/dashboards")
    public ResponseEntity<List<DashboardBillingService.CatalogueItem>> dashboards(
            @RequestParam(required = false) UUID empresaId, Authentication authentication) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(dashboardBilling.catalogue(account(authentication), empresaId));
    }

    @PostMapping("/dashboards/checkout")
    public CheckoutSessionResponse checkoutDashboards(@Valid @RequestBody DashboardCheckout request,
                                                       Authentication authentication) throws StripeException {
        return dashboardBilling.checkout(account(authentication), request.plano(), request.empresaId());
    }

    public record DashboardCheckout(@jakarta.validation.constraints.NotNull DashboardPlan plano, UUID empresaId) {}

    @PostMapping("/dashboards/trial")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void startDashboardTrial(@Valid @RequestBody DashboardCheckout request, Authentication authentication) {
        UUID actor = account(authentication);
        dashboardBilling.startTrial(actor, request.plano(), request.empresaId(), actor);
    }

    @GetMapping("/dashboards/trial/admin/{userPublicId}/companies")
    public ResponseEntity<List<DashboardBillingService.TrialCompany>> trialCompanies(
            @PathVariable UUID userPublicId, Authentication authentication) {
        requireAdmin(authentication);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(dashboardBilling.trialCompanies(userPublicId));
    }

    @GetMapping("/dashboards/trial/admin/{userPublicId}")
    public ResponseEntity<List<DashboardBillingService.CatalogueItem>> adminTrialPlans(
            @PathVariable UUID userPublicId, @RequestParam(required = false) UUID empresaId, Authentication authentication) {
        requireAdmin(authentication);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(dashboardBilling.catalogue(userPublicId, empresaId));
    }

    @PostMapping("/dashboards/trial/admin/{userPublicId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void grantDashboardTrial(@PathVariable UUID userPublicId, @Valid @RequestBody DashboardCheckout request,
                                    Authentication authentication) {
        UUID admin = requireAdmin(authentication);
        dashboardBilling.startTrial(userPublicId, request.plano(), request.empresaId(), admin);
    }

    private UUID requireAdmin(Authentication authentication) {
        UUID actor = account(authentication);
        if (authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .noneMatch(authority -> "ADMIN".equals(authority) || "ROLE_ADMIN".equals(authority)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return actor;
    }

    @PostMapping("/checkout")
    public ResponseEntity<CheckoutSessionResponse> createCheckout(
            @RequestBody @Valid CreateCheckoutRequest request, Authentication authentication
    ) throws StripeException {
        requireAccess(request.userPublicId(), authentication);
        return ResponseEntity.ok(billingService.createCheckoutSession(request, account(authentication)));
    }

    @PostMapping("/portal/{userPublicId}")
    public ResponseEntity<?> createPortal(
            @PathVariable UUID userPublicId,
            Authentication authentication
    ) throws StripeException {
        UUID authUserId = account(authentication);
        String authRole = role(authentication);
        enforceOwnerOrAdmin(userPublicId, authUserId, authRole);

        String url = billingService.createCustomerPortalUrl(userPublicId);
        return ResponseEntity.ok(Map.of("url", url));
    }

    @PostMapping("/subscription/{userPublicId}/cancel")
    public ResponseEntity<SubscriptionResponse> cancelSubscription(
            @PathVariable UUID userPublicId,
            @RequestParam(value = "subscriptionId", required = false) String stripeSubscriptionId,
            @RequestParam(value = "immediate", defaultValue = "false") boolean immediate,
            Authentication authentication
    ) throws StripeException {
        UUID authUserId = account(authentication);
        String authRole = role(authentication);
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
    public ResponseEntity<SubscriptionResponse> getSubscription(@PathVariable UUID userPublicId, Authentication authentication) {
        requireAccess(userPublicId, authentication);
        return ResponseEntity.ok(billingService.getSubscriptionByUserPublicId(userPublicId));
    }

    @GetMapping("/payments/{userPublicId}")
    public ResponseEntity<List<PaymentHistoryResponse>> getPayments(@PathVariable UUID userPublicId, Authentication authentication) {
        requireAccess(userPublicId, authentication);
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
    public ResponseEntity<SubscriptionResponse> confirmCheckout(@RequestParam("sessionId") String sessionId, Authentication authentication) throws StripeException {
        return ResponseEntity.ok(billingService.confirmCheckoutSession(sessionId, account(authentication)));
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

    private void requireAccess(UUID owner, Authentication actor) {
        enforceOwnerOrAdmin(owner, account(actor), role(actor));
    }

    private UUID account(Authentication actor) {
        if (actor == null || !actor.isAuthenticated() || !(actor.getPrincipal() instanceof UUID id))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return id;
    }

    private String role(Authentication actor) {
        return actor.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN))
                .replaceFirst("^ROLE_", "");
    }
}
