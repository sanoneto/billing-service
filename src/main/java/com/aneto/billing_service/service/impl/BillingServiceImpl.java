package com.aneto.billing_service.service.impl;

import com.aneto.billing_service.config.RabbitMQConfig;
import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.dto.EmailQueuePayload;
import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.aneto.billing_service.dto.response.CheckoutSessionResponse;
import com.aneto.billing_service.dto.response.PaymentHistoryResponse;
import com.aneto.billing_service.dto.response.SubscriptionResponse;
import com.aneto.billing_service.enums.PaymentStatus;
import com.aneto.billing_service.enums.SubscriptionStatus;
import com.aneto.billing_service.models.DashboardPlan;
import com.aneto.billing_service.models.PaymentHistory;
import com.aneto.billing_service.models.Subscription;
import com.aneto.billing_service.repository.PaymentHistoryRepository;
import com.aneto.billing_service.repository.SubscriptionRepository;
import com.aneto.billing_service.service.BillingService;
import com.aneto.billing_service.service.DashboardBillingService;
import com.stripe.Stripe;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.*;
import com.stripe.model.checkout.Session;
import com.stripe.net.Webhook;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class BillingServiceImpl implements BillingService {

    private final SubscriptionRepository subscriptionRepository;
    private final PaymentHistoryRepository paymentHistoryRepository;
    private final RabbitTemplate rabbitTemplate;
    private final StripePriceProperties stripePriceProperties;
    private final DashboardBillingService dashboardBilling;

    @Value("${stripe.secret-key}")
    private String stripeSecretKey;

    @Value("${stripe.webhook-secret}")
    private String webhookSecret;

    @Value("${stripe.success-url}")
    private String successUrl;

    @Value("${stripe.cancel-url}")
    private String cancelUrl;

    @Value("${url.front-end:http://localhost:5173}")
    private String frontendBaseUrl;

    @PostConstruct
    public void init() {
        Stripe.apiKey = stripeSecretKey;
    }

    @Override
    @Transactional
    public CheckoutSessionResponse createCheckoutSession(CreateCheckoutRequest request, UUID actor) throws StripeException {
        if (DashboardPlan.reserved(request.planCode()) || DashboardPlan.reserved(request.effectiveModuleCode())
                || dashboardBilling.dashboardPrice(request.priceId())) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "Os planos de Dashboards usam o checkout próprio.");
        }
        String normalizedPlanCode = CheckoutPricePolicy.code(request.planCode());
        String moduleCode = CheckoutPricePolicy.code(request.effectiveModuleCode());
        String effectivePriceId = CheckoutPricePolicy.authorize(
                stripePriceProperties, request, actor, normalizedPlanCode, moduleCode);
        List<Subscription> existingSubs = subscriptionRepository.findAllByUserPublicId(request.userPublicId());

        String customerId = existingSubs.stream()
                .map(Subscription::getStripeCustomerId)
                .filter(id -> id != null && !id.isBlank())
                .findFirst()
                .orElse(null);

        if (customerId == null) {
            CustomerCreateParams customerParams = CustomerCreateParams.builder()
                    .setEmail(request.userEmail())
                    .setName(request.username())
                    .putMetadata("userPublicId", request.userPublicId().toString())
                    .putMetadata("username", request.username())
                    .build();

            Customer customer = Customer.create(customerParams);
            customerId = customer.getId();
        }

        Subscription sub = Subscription.builder()
                .userPublicId(request.userPublicId())
                .username(request.username())
                .userEmail(request.userEmail())
                .planCode(normalizedPlanCode)
                .moduleCode(moduleCode)
                .stripePriceId(effectivePriceId)
                .stripeCustomerId(customerId)
                .status(SubscriptionStatus.INCOMPLETE)
                .build();

        sub = subscriptionRepository.save(sub);
        String localSubId = sub.getId() != null ? sub.getId().toString() : "";

        var checkout = SessionCreateParams.builder()
                .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .setCustomer(customerId)
                .setSuccessUrl(successUrl)
                .setCancelUrl(cancelUrl)
                .setClientReferenceId(request.userPublicId().toString())
                .putMetadata("userPublicId", request.userPublicId().toString())
                .putMetadata("username", request.username())
                .putMetadata("planCode", normalizedPlanCode)
                .putMetadata("moduleCode", moduleCode)
                .putMetadata("localSubscriptionId", localSubId)
                .setSubscriptionData(
                        SessionCreateParams.SubscriptionData.builder()
                                .putMetadata("userPublicId", request.userPublicId().toString())
                                .putMetadata("username", request.username())
                                .putMetadata("planCode", normalizedPlanCode)
                                .putMetadata("moduleCode", moduleCode)
                                .putMetadata("localSubscriptionId", localSubId)
                                .build()
                )
                .addLineItem(
                        SessionCreateParams.LineItem.builder()
                                .setPrice(effectivePriceId)
                                .setQuantity(1L)
                                .build()
                );
        if (effectivePriceId.equals(stripePriceProperties.getTestPriceId())) {
            checkout.setPaymentMethodCollection(SessionCreateParams.PaymentMethodCollection.IF_REQUIRED);
        }

        Session session = Session.create(checkout.build());
        log.info("Sessão Stripe Checkout criada [{}] para utilizador {} (plano={}, módulo={}, priceId={})",
                session.getId(), request.username(), normalizedPlanCode, moduleCode, effectivePriceId);

        return new CheckoutSessionResponse(session.getId(), session.getUrl());
    }

    @Override
    public String createCustomerPortalUrl(UUID userPublicId) throws StripeException {
        List<Subscription> subs = subscriptionRepository.findAllByUserPublicId(userPublicId);
        if (subs.isEmpty()) {
            throw new IllegalArgumentException("Subscrição não encontrada para o utilizador.");
        }

        String customerId = subs.stream()
                .map(Subscription::getStripeCustomerId)
                .filter(id -> id != null && !id.isBlank())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Utilizador ainda não possui Customer ID no Stripe."));

        com.stripe.param.billingportal.SessionCreateParams params =
                com.stripe.param.billingportal.SessionCreateParams.builder()
                        .setCustomer(customerId)
                        .setReturnUrl(frontendBaseUrl + "/perfil")
                        .build();

        com.stripe.model.billingportal.Session portalSession =
                com.stripe.model.billingportal.Session.create(params);

        return portalSession.getUrl();
    }

    @Override
    @Transactional(readOnly = true)
    public SubscriptionResponse getSubscriptionByUserPublicId(UUID userPublicId) {
        List<Subscription> subs = subscriptionRepository.findAllByUserPublicId(userPublicId);
        if (subs.isEmpty()) {
            return new SubscriptionResponse(
                    false,
                    userPublicId,
                    null,
                    null,
                    SubscriptionStatus.INCOMPLETE,
                    false,
                    null,
                    null,
                    null,
                    List.of()
            );
        }

        List<Subscription> activeSubs = subs.stream()
                .filter(this::isActiveStatus)
                .sorted(Comparator.comparing(Subscription::getId, Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .toList();

        List<String> activeModuleCodes = activeSubs.stream()
                .map(s -> s.getModuleCode() != null && !s.getModuleCode().isBlank() ? s.getModuleCode() : s.getPlanCode())
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .toList();

        Subscription primary = !activeSubs.isEmpty()
                ? activeSubs.get(0)
                : subs.stream()
                .max(Comparator.comparing(Subscription::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .orElse(subs.get(0));

        boolean hasActive = !activeSubs.isEmpty();

        return new SubscriptionResponse(
                hasActive,
                userPublicId,
                primary.getPlanCode(),
                primary.getModuleCode(),
                primary.getStatus(),
                primary.isCancelAtPeriodEnd(),
                primary.getCurrentPeriodStart(),
                primary.getCurrentPeriodEnd(),
                primary.getStripeSubscriptionId(),
                activeModuleCodes
        );
    }

    @Override
    @Transactional(readOnly = true)
    public List<PaymentHistoryResponse> getPaymentHistory(UUID userPublicId) {
        return paymentHistoryRepository.findAllByUserPublicIdOrderByCreatedAtDesc(userPublicId)
                .stream()
                .map(p -> new PaymentHistoryResponse(
                        p.getId(),
                        p.getStripeInvoiceId(),
                        p.getPlanCode(),
                        p.getModuleCode(),
                        p.getAmount(),
                        p.getCurrency(),
                        p.getStatus(),
                        p.getDescription(),
                        p.getHostedInvoiceUrl(),
                        p.getInvoicePdfUrl(),
                        p.getPaidAt(),
                        p.getCreatedAt()
                ))
                .toList();
    }

    @Override
    @Transactional
    public void handleWebhook(String payload, String sigHeader) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, sigHeader, webhookSecret);
        } catch (SignatureVerificationException e) {
            log.error("Assinatura do webhook Stripe inválida: {}", e.getMessage());
            throw new SecurityException("Assinatura Stripe inválida.");
        }

        if (!java.util.Set.of("checkout.session.completed", "invoice.paid", "invoice.payment_failed",
                "customer.subscription.updated", "customer.subscription.deleted",
                "customer.subscription.created", "checkout.session.expired").contains(event.getType())) return;
        if (event.getId() == null || event.getId().isBlank()) throw new IllegalArgumentException("Evento sem ID");
        if (subscriptionRepository.claimWebhook(event.getId()) == 0) return;

        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject stripeObject = deserializer.getObject().orElse(null);

        if (stripeObject == null) {
            log.warn("Evento Stripe {} ({}) sem objeto desserializável", event.getId(), event.getType());
            throw new IllegalStateException("Evento Stripe pendente de reconciliação");
        }

        try {
            if (dashboardBilling.routeSubscriptionEvent(stripeObject)) return;
        } catch (StripeException error) {
            throw new IllegalStateException("Falha ao reconciliar o estado Stripe dos Dashboards.", error);
        }
        switch (event.getType()) {
            case "checkout.session.completed" -> handleCheckoutCompleted(event.getId(), (Session) stripeObject);
            case "invoice.paid" -> handleInvoicePaid(event.getId(), (Invoice) stripeObject);
            case "invoice.payment_failed" -> handleInvoicePaymentFailed(event.getId(), (Invoice) stripeObject);
            case "customer.subscription.updated" ->
                    handleSubscriptionUpdated(event.getId(), (com.stripe.model.Subscription) stripeObject);
            case "customer.subscription.deleted" ->
                    handleSubscriptionDeleted(event.getId(), (com.stripe.model.Subscription) stripeObject);
            default -> log.debug("Evento Stripe ignorado: {}", event.getType());
        }
    }

    @Override
    public void handleCheckoutCompleted(String eventId, Session session) {
        String customerId = session.getCustomer();
        String subscriptionId = session.getSubscription();
        Map<String, String> metadata = session.getMetadata();

        String planCode = metadata != null
                ? metadata.getOrDefault("planCode", "PRO")
                : "PRO";
        String moduleCode = metadata != null
                ? metadata.getOrDefault("moduleCode", planCode)
                : planCode;
        String localSubIdStr = metadata != null ? metadata.get("localSubscriptionId") : null;

        Subscription targetSub = resolveSubscriptionForCheckout(customerId, subscriptionId, moduleCode, localSubIdStr);
        if (targetSub == null) {
            log.warn("Checkout concluído para customerId {} sem subscrição local correspondente.", customerId);
            throw new IllegalStateException("Evento Stripe pendente de reconciliação");
        }

        if (eventId.equals(targetSub.getLastProcessedEventId())) {
            log.info("Evento {} já processado para subscrição {}", eventId, targetSub.getId());
            return;
        }

        targetSub.setStripeCustomerId(customerId);
        targetSub.setStripeSubscriptionId(subscriptionId);
        targetSub.setPlanCode(planCode);
        targetSub.setModuleCode(moduleCode);
        targetSub.setStatus(SubscriptionStatus.ACTIVE);
        if (targetSub.getCurrentPeriodStart() == null) {
            targetSub.setCurrentPeriodStart(Instant.now());
        }
        syncPeriodFromStripeSubscription(targetSub, subscriptionId);
        targetSub.setLastProcessedEventId(eventId);
        subscriptionRepository.save(targetSub);

        publishModuleAccessEvent(targetSub, true);

        publishEmail(
                targetSub.getUsername(),
                targetSub.getUserEmail(),
                "Subscrição ProAct Ativada!",
                "A sua subscrição do plano " + planCode + " foi ativada com sucesso."
        );
    }

    @Override
    public void handleInvoicePaid(String eventId, Invoice invoice) {
        if (paymentHistoryRepository.existsByStripeEventId(eventId)) {
            log.info("Pagamento do evento {} já registado.", eventId);
            return;
        }

        String customerId = invoice.getCustomer();
        String invoiceSubId = extractSubscriptionIdFromInvoice(invoice);

        List<Subscription> customerSubs = subscriptionRepository.findAllByStripeCustomerId(customerId);
        Subscription sub = resolveSubscriptionByStripeSubIdOrLatest(customerSubs, invoiceSubId);
        if (sub == null) {
            log.warn("Invoice paga para customerId {} sem subscrição local.", customerId);
            throw new IllegalStateException("Evento Stripe pendente de reconciliação");
        }

        BigDecimal amount = invoice.getAmountPaid() != null
                ? BigDecimal.valueOf(invoice.getAmountPaid()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        String currency = invoice.getCurrency() != null ? invoice.getCurrency().toUpperCase() : "EUR";
        String moduleCode = sub.getModuleCode() != null ? sub.getModuleCode() : sub.getPlanCode();

        PaymentHistory history = PaymentHistory.builder()
                .subscription(sub)
                .userPublicId(sub.getUserPublicId())
                .username(sub.getUsername())
                .stripeEventId(eventId)
                .stripeInvoiceId(invoice.getId())
                .planCode(sub.getPlanCode())
                .moduleCode(moduleCode)
                .amount(amount)
                .currency(currency)
                .status(PaymentStatus.PAID)
                .description("Fatura subscrição " + sub.getPlanCode())
                .hostedInvoiceUrl(invoice.getHostedInvoiceUrl())
                .invoicePdfUrl(invoice.getInvoicePdf())
                .paidAt(Instant.now())
                .build();

        paymentHistoryRepository.save(history);

        sub.setStatus(SubscriptionStatus.ACTIVE);
        String effectiveSubId = invoiceSubId != null ? invoiceSubId : sub.getStripeSubscriptionId();
        syncPeriodFromStripeSubscription(sub, effectiveSubId);
        sub.setLastProcessedEventId(eventId);
        subscriptionRepository.save(sub);

        publishModuleAccessEvent(sub, true);

        publishEmail(
                sub.getUsername(),
                sub.getUserEmail(),
                "Recibo de Pagamento - ProAct",
                "Confirmamos o pagamento de " + amount + " " + currency + " referente ao plano " + sub.getPlanCode() + "."
        );
    }

    @Override
    public void handleInvoicePaymentFailed(String eventId, Invoice invoice) {
        if (paymentHistoryRepository.existsByStripeEventId(eventId)) {
            return;
        }

        String customerId = invoice.getCustomer();
        String invoiceSubId = extractSubscriptionIdFromInvoice(invoice);
        List<Subscription> customerSubs = subscriptionRepository.findAllByStripeCustomerId(customerId);
        Subscription sub = resolveSubscriptionByStripeSubIdOrLatest(customerSubs, invoiceSubId);

        if (sub == null) throw new IllegalStateException("Subscrição pendente");
        BigDecimal amount = invoice.getAmountDue() != null
                ? BigDecimal.valueOf(invoice.getAmountDue()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        String currency = invoice.getCurrency() != null ? invoice.getCurrency().toUpperCase() : "EUR";

        PaymentHistory history = PaymentHistory.builder()
                .subscription(sub)
                .userPublicId(sub.getUserPublicId())
                .username(sub.getUsername())
                .stripeEventId(eventId)
                .stripeInvoiceId(invoice.getId())
                .planCode(sub.getPlanCode())
                .moduleCode(sub.getModuleCode())
                .amount(amount)
                .currency(currency)
                .status(PaymentStatus.FAILED)
                .description("Falha no pagamento da subscrição " + sub.getPlanCode())
                .hostedInvoiceUrl(invoice.getHostedInvoiceUrl())
                .build();

        paymentHistoryRepository.save(history);

        sub.setStatus(SubscriptionStatus.PAST_DUE);
        sub.setLastProcessedEventId(eventId);
        subscriptionRepository.save(sub);

        publishEmail(
                sub.getUsername(),
                sub.getUserEmail(),
                "Falha no Pagamento da Subscrição - ProAct",
                "Não foi possível processar o pagamento da sua subscrição. Aceda ao portal para atualizar o método de pagamento."
        );
    }

    @Override
    public void handleSubscriptionUpdated(String eventId, com.stripe.model.Subscription stripeSub) {
        Subscription sub = subscriptionRepository.findByStripeSubscriptionId(stripeSub.getId()).orElseThrow();
        if (eventId.equals(sub.getLastProcessedEventId())) {
            return;
        }

        SubscriptionStatus mapped = mapStatus(stripeSub.getStatus());
        sub.setStatus(mapped);
        applyPeriodFromStripeModel(sub, stripeSub);

        sub.setLastProcessedEventId(eventId);
        subscriptionRepository.save(sub);

        boolean active = isActiveStatus(sub);
        publishModuleAccessEvent(sub, active);
    }

    @Override
    public void handleSubscriptionDeleted(String eventId, com.stripe.model.Subscription stripeSub) {
        Subscription sub = subscriptionRepository.findByStripeSubscriptionId(stripeSub.getId()).orElseThrow();
        if (eventId.equals(sub.getLastProcessedEventId())) {
            return;
        }

        sub.setStatus(SubscriptionStatus.CANCELED);
        sub.setCancelAtPeriodEnd(false);
        sub.setLastProcessedEventId(eventId);
        subscriptionRepository.save(sub);

        publishModuleAccessEvent(sub, false);

        publishEmail(
                sub.getUsername(),
                sub.getUserEmail(),
                "Subscrição Cancelada - ProAct",
                "A sua subscrição foi cancelada. Pode reativar um plano a qualquer momento."
        );
    }

    private void syncPeriodFromStripeSubscription(Subscription localSub, String stripeSubscriptionId) {
        if (localSub == null || stripeSubscriptionId == null || stripeSubscriptionId.isBlank()) {
            return;
        }
        try {
            com.stripe.model.Subscription stripeSub =
                    com.stripe.model.Subscription.retrieve(stripeSubscriptionId);
            applyPeriodFromStripeModel(localSub, stripeSub);
        } catch (StripeException e) {
            log.warn("Não foi possível sincronizar datas da subscrição Stripe {}: {}",
                    stripeSubscriptionId, e.getMessage());
        }
    }

    private void applyPeriodFromStripeModel(Subscription localSub, com.stripe.model.Subscription stripeSub) {
        if (localSub == null || stripeSub == null) {
            return;
        }

        localSub.setCancelAtPeriodEnd(Boolean.TRUE.equals(stripeSub.getCancelAtPeriodEnd()));

        if (stripeSub.getItems() != null && !stripeSub.getItems().getData().isEmpty()) {
            SubscriptionItem firstItem = stripeSub.getItems().getData().get(0);
            if (firstItem.getCurrentPeriodStart() != null) {
                localSub.setCurrentPeriodStart(Instant.ofEpochSecond(firstItem.getCurrentPeriodStart()));
            }
            if (firstItem.getCurrentPeriodEnd() != null) {
                localSub.setCurrentPeriodEnd(Instant.ofEpochSecond(firstItem.getCurrentPeriodEnd()));
            }
        }
    }

    private Subscription resolveSubscriptionForCheckout(
            String customerId,
            String subscriptionId,
            String moduleCode,
            String localSubIdStr
    ) {
        if (subscriptionId != null && !subscriptionId.isBlank()) {
            Subscription bySubId = subscriptionRepository.findByStripeSubscriptionId(subscriptionId).orElse(null);
            if (bySubId != null) return bySubId;
        }

        if (localSubIdStr != null && !localSubIdStr.isBlank()) {
            try {
                Long localId = Long.parseLong(localSubIdStr);
                Subscription byLocalId = subscriptionRepository.findById(localId).orElse(null);
                if (byLocalId != null) return byLocalId;
            } catch (NumberFormatException ignored) {
            }
        }

        List<Subscription> subs = subscriptionRepository.findAllByStripeCustomerId(customerId);
        return subs.stream()
                .filter(s -> s.getStatus() == SubscriptionStatus.INCOMPLETE && moduleCode.equals(s.getModuleCode()))
                .max(Comparator.comparing(Subscription::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .orElseGet(() -> subs.stream()
                        .max(Comparator.comparing(Subscription::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                        .orElse(null));
    }

    private Subscription resolveSubscriptionByStripeSubIdOrLatest(List<Subscription> subs, String stripeSubscriptionId) {
        if (subs == null || subs.isEmpty()) return null;
        if (stripeSubscriptionId != null && !stripeSubscriptionId.isBlank()) {
            for (Subscription sub : subs) {
                if (stripeSubscriptionId.equals(sub.getStripeSubscriptionId())) {
                    return sub;
                }
            }
        }
        return subs.stream()
                .max(Comparator.comparing(Subscription::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .orElse(subs.get(0));
    }

    private String extractSubscriptionIdFromInvoice(Invoice invoice) {
        if (invoice.getParent() != null
                && invoice.getParent().getSubscriptionDetails() != null
                && invoice.getParent().getSubscriptionDetails().getSubscription() != null) {
            return invoice.getParent().getSubscriptionDetails().getSubscription();
        }
        return null;
    }

    private boolean isActiveStatus(Subscription sub) {
        return sub.getStatus() == SubscriptionStatus.ACTIVE || sub.getStatus() == SubscriptionStatus.TRIALING;
    }

    private void publishModuleAccessEvent(Subscription sub, boolean granted) {
        try {
            Map<String, Object> eventPayload = Map.of(
                    "userPublicId", sub.getUserPublicId().toString(),
                    "username", sub.getUsername(),
                    "moduleCode", sub.getModuleCode() != null ? sub.getModuleCode() : "",
                    "planCode", sub.getPlanCode() != null ? sub.getPlanCode() : "",
                    "granted", granted
            );
            rabbitTemplate.convertAndSend(
                    RabbitMQConfig.EMAIL_EXCHANGE,
                    "billing.module.access",
                    eventPayload
            );
            log.info("Evento de acesso a módulo publicado [user={}, module={}, granted={}]",
                    sub.getUsername(), sub.getModuleCode(), granted);
        } catch (Exception e) {
            log.error("Falha ao publicar evento de módulo para {}: {}", sub.getUsername(), e.getMessage());
        }
    }

    private SubscriptionStatus mapStatus(String stripeStatus) {
        if (stripeStatus == null) return SubscriptionStatus.INCOMPLETE;
        return switch (stripeStatus.toLowerCase()) {
            case "active" -> SubscriptionStatus.ACTIVE;
            case "trialing" -> SubscriptionStatus.TRIALING;
            case "past_due" -> SubscriptionStatus.PAST_DUE;
            case "canceled" -> SubscriptionStatus.CANCELED;
            case "unpaid" -> SubscriptionStatus.UNPAID;
            default -> SubscriptionStatus.INCOMPLETE;
        };
    }

    private void publishEmail(String username, String email, String subject, String message) {
        try {
            EmailQueuePayload payload = new EmailQueuePayload(
                    username,
                    null,
                    email,
                    subject,
                    message,
                    null
            );
            rabbitTemplate.convertAndSend(
                    RabbitMQConfig.EMAIL_EXCHANGE,
                    RabbitMQConfig.EMAIL_ROUTING_KEY,
                    payload
            );
        } catch (Exception e) {
            log.error("Falha ao publicar e-mail na fila RabbitMQ para {}: {}", email, e.getMessage());
        }
    }

    @Override
    @Transactional
    public SubscriptionResponse confirmCheckoutSession(String sessionId, UUID actor) throws StripeException {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId é obrigatório.");
        }

        Session session = Session.retrieve(sessionId);
        if (dashboardBilling.dashboardSession(session)) {
            throw new org.springframework.security.access.AccessDeniedException("Sessão de checkout incompatível.");
        }
        Map<String, String> metadata = session.getMetadata();
        String userPublicIdStr = metadata != null
                ? firstNonBlank(metadata.get("userPublicId"), session.getClientReferenceId())
                : session.getClientReferenceId();

        if (!actor.toString().equals(userPublicIdStr)
                || (session.getClientReferenceId() != null && !actor.toString().equals(session.getClientReferenceId()))) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        }
        String paymentStatus = session.getPaymentStatus();

        if ("paid".equalsIgnoreCase(paymentStatus) || "no_payment_required".equalsIgnoreCase(paymentStatus)) {
            String syntheticEventId = "confirm_session_" + session.getId();
            handleCheckoutCompleted(syntheticEventId, session);
        }

        return getSubscriptionByUserPublicId(actor);
    }

    private String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    @Override
    @Transactional
    public SubscriptionResponse cancelSubscription(
            UUID targetUserPublicId,
            String stripeSubscriptionId,
            boolean immediate,
            UUID authenticatedUserPublicId,
            String authenticatedRole
    ) throws StripeException {
        boolean isAdmin = "ADMIN".equalsIgnoreCase(authenticatedRole)
                || "ROLE_ADMIN".equalsIgnoreCase(authenticatedRole);

        if (!isAdmin && authenticatedUserPublicId != null && !authenticatedUserPublicId.equals(targetUserPublicId)) {
            throw new AccessDeniedException("Não tem permissão para cancelar subscrições de outro utilizador.");
        }

        if (immediate && !isAdmin) {
            throw new AccessDeniedException("Apenas administradores podem executar cancelamento imediato.");
        }

        List<Subscription> userSubs = subscriptionRepository.findAllByUserPublicId(targetUserPublicId);
        if (userSubs.isEmpty()) {
            throw new IllegalArgumentException("Subscrição não encontrada para o utilizador.");
        }

        Subscription targetSub = userSubs.stream()
                .filter(s -> stripeSubscriptionId != null && !stripeSubscriptionId.isBlank()
                        ? stripeSubscriptionId.equals(s.getStripeSubscriptionId())
                        : isActiveStatus(s))
                .sorted(Comparator.comparing(Subscription::getId, Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Nenhuma subscrição elegível para cancelamento."));

        String subId = targetSub.getStripeSubscriptionId();
        if (subId == null || subId.isBlank()) {
            throw new IllegalStateException("Subscrição sem ID associado no Stripe.");
        }

        com.stripe.model.Subscription stripeSub = com.stripe.model.Subscription.retrieve(subId);

        if (immediate) {
            com.stripe.model.Subscription canceledSub = stripeSub.cancel();
            targetSub.setStatus(SubscriptionStatus.CANCELED);
            targetSub.setCancelAtPeriodEnd(false);
            applyPeriodFromStripeModel(targetSub, canceledSub);
            subscriptionRepository.save(targetSub);

            log.warn("Cancelamento IMEDIATO executado por actor={} (role={}) na subscrição {} do utilizador {}",
                    authenticatedUserPublicId, authenticatedRole, subId, targetUserPublicId);

            publishModuleAccessEvent(targetSub, false);
            publishEmail(
                    targetSub.getUsername(),
                    targetSub.getUserEmail(),
                    "Subscrição Cancelada - ProAct",
                    "A sua subscrição do plano " + targetSub.getPlanCode() + " foi cancelada imediatamente."
            );
        } else {
            SubscriptionUpdateParams updateParams = SubscriptionUpdateParams.builder()
                    .setCancelAtPeriodEnd(true)
                    .build();
            com.stripe.model.Subscription updatedSub = stripeSub.update(updateParams);
            targetSub.setCancelAtPeriodEnd(true);
            targetSub.setStatus(mapStatus(updatedSub.getStatus()));
            applyPeriodFromStripeModel(targetSub, updatedSub);
            subscriptionRepository.save(targetSub);

            log.info("Cancelamento NO FIM DO PERÍODO agendado por actor={} na subscrição {} do utilizador {}",
                    authenticatedUserPublicId, subId, targetUserPublicId);

            publishEmail(
                    targetSub.getUsername(),
                    targetSub.getUserEmail(),
                    "Cancelamento Agendado - ProAct",
                    "A subscrição do plano " + targetSub.getPlanCode() + " continuará ativa até ao fim do período atual e não será renovada."
            );
        }

        return getSubscriptionByUserPublicId(targetUserPublicId);
    }
}
