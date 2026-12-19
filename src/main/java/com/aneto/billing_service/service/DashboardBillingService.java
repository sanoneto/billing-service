package com.aneto.billing_service.service;

import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.dto.response.CheckoutSessionResponse;
import com.aneto.billing_service.models.DashboardPlan;
import com.stripe.exception.StripeException;
import com.stripe.model.Invoice;
import com.stripe.model.Price;
import com.stripe.model.StripeObject;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.checkout.SessionCreateParams;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class DashboardBillingService {
    private static final String METADATA = "proactDashboardCheckout";
    private static final String SLOT_FIELDS = """
            SELECT id, account_id AS actor, plan, price_id, status, checkout_id, stripe_subscription_id, period_end
            FROM billing.dashboard_subscriptions
            """;
    private final JdbcClient db;
    private final StripePriceProperties properties;
    private final boolean enabled;
    private final String returnUrl;

    public DashboardBillingService(JdbcClient db, StripePriceProperties properties,
                                   @Value("${stripe.dashboards.enabled:false}") boolean enabled,
                                   @Value("${url.front-end:http://localhost:5173}") String frontend) {
        this.db = db;
        this.properties = properties;
        this.enabled = enabled;
        this.returnUrl = frontend.replaceFirst("/+$", "") + "/modulo/Dashboards";
    }

    public List<CatalogueItem> catalogue(UUID actor, UUID companyId) {
        if (enabled && companyId != null) requireMember(actor, companyId, false);
        Trial personalTrial = enabled ? trial(scope(actor, null)) : null;
        Trial companyTrial = enabled && companyId != null ? trial(scope(actor, companyId)) : null;
        Trial suiteTrial = enabled ? currentSuiteTrial(actor) : null;
        var result = new ArrayList<CatalogueItem>();
        for (DashboardPlan plan : DashboardPlan.values()) {
            if (plan.legacyModule()) {
                if (enabled) result.add(legacyModuleTrial(actor, plan));
                continue;
            }
            if (plan.cents == 0) {
                result.add(new CatalogueItem(plan, plan.label, 0, false, "ACTIVE", true, false, false, null));
                continue;
            }
            Slot slot = enabled && (!plan.company || companyId != null)
                    ? latest(actor, plan.company ? companyId : null) : null;
            boolean owner = !plan.company || (companyId != null && enabled && member(actor, companyId, true));
            boolean availableSeat = !plan.company || !bundled(plan)
                    || (owner && !hasBundleInAnotherCompany(actor, companyId));
            boolean covered = slot != null && covers(slot.plan(), plan);
            boolean personalViaSuite = enabled && plan == DashboardPlan.PROACT_PESSOAL && hasPersonalViaOtherPlan(actor);
            Trial localTrial = plan.company ? companyTrial : personalTrial;
            Trial coveringTrial = localTrial != null && covers(localTrial.plan(), plan) ? localTrial : null;
            if (plan == DashboardPlan.PROACT_PESSOAL && suiteTrial != null) coveringTrial = suiteTrial;
            boolean paid = personalViaSuite || (covered && isCurrent(slot));
            boolean trialActive = !paid && isCurrent(coveringTrial);
            boolean scopeAvailable = enabled && owner && availableSeat && !paid
                    && !isCurrent(localTrial) && !trialActive;
            boolean trialAvailable = scopeAvailable && localTrial == null
                    && (slot == null || !slot.blocksFreeTrial())
                    && !hasTrialHistory(actor, plan, plan.company ? companyId : null)
                    && (plan != DashboardPlan.PROACT_SUITE || !hasPersonalAccess(actor));
            result.add(new CatalogueItem(plan, plan.label, plan.cents, plan.company,
                    personalViaSuite ? "ACTIVE" : paid ? effectiveStatus(slot) : trialActive ? "TRIALING"
                            : covered ? effectiveStatus(slot) : coveringTrial != null ? "EXPIRED" : "NONE",
                    scopeAvailable && configuredPrice(plan) != null
                            && (slot == null || "INCOMPLETE".equals(slot.status()) || !slot.holdsCheckout()),
                    paid || trialActive, trialAvailable, trialActive ? coveringTrial.expiresAt() : null));
        }
        return result;
    }

    private CatalogueItem legacyModuleTrial(UUID actor, DashboardPlan plan) {
        Trial previous = trial(trialScope(actor, plan, null));
        boolean paid = db.sql("""
                SELECT EXISTS (SELECT 1 FROM billing.tb_subscriptions
                  WHERE user_public_id = :actor AND status IN ('ACTIVE', 'TRIALING')
                    AND upper(coalesce(nullif(module_code, ''), plan_code)) IN
                        (:plan, 'SUITE_COMPLETA', 'PRO_MENSAL', 'PRO_ANUAL', 'PROACT_ALL_IN_ONE'))
                """).param("actor", actor).param("plan", plan.name()).query(Boolean.class).single();
        boolean active = isCurrent(previous);
        return new CatalogueItem(plan, plan.label, plan.cents, false,
                active ? "TRIALING" : previous != null ? "EXPIRED" : "NONE",
                false, active, previous == null && !paid, active ? previous.expiresAt() : null);
    }

    public List<TrialCompany> trialCompanies(UUID actor) {
        return db.sql("""
                SELECT c.id, c.denominacao FROM registos.dashboard_trial_companies c
                JOIN registos.dashboard_billing_members m ON m.empresa_id = c.id
                WHERE m.user_public_id = :actor AND m.proprietario ORDER BY c.denominacao, c.id
                """).param("actor", actor).query(TrialCompany.class).list();
    }

    @Transactional
    public void startTrial(UUID actor, DashboardPlan plan, UUID companyId, UUID grantedBy) {
        if (!enabled) throw error(HttpStatus.SERVICE_UNAVAILABLE, "Avaliações indisponíveis.");
        if (plan.cents == 0 || plan.company != (companyId != null))
            throw error(HttpStatus.BAD_REQUEST, "Plano ou empresa inválidos.");
        if (companyId != null) requireMember(actor, companyId, true);
        if (!actor.equals(grantedBy) && !db.sql("""
                SELECT EXISTS (SELECT 1 FROM billing.dashboard_trial_accounts WHERE public_id = :actor)
                """).param("actor", actor).query(Boolean.class).single())
            throw error(HttpStatus.NOT_FOUND, "Conta inexistente.");
        String scope = trialScope(actor, plan, companyId);
        lock("bundle:" + actor);
        lock(scope);
        if (catalogue(actor, companyId).stream().noneMatch(item -> item.code() == plan && item.podeExperimentar()))
            throw error(HttpStatus.CONFLICT, "A avaliação já foi utilizada ou existe um acesso incompatível.");
        int created = db.sql("""
                INSERT INTO billing.dashboard_trials (scope_key, account_id, company_id, plan, granted_by, expires_at)
                VALUES (:scope, :actor, :company, :plan, :by,
                        statement_timestamp() + (:days * interval '24 hours'))
                ON CONFLICT (scope_key) DO NOTHING
                """).param("scope", scope).param("actor", actor).param("company", companyId)
                .param("plan", plan.name()).param("by", grantedBy).param("days", DashboardPlan.TRIAL_DAYS).update();
        if (created == 0) throw error(HttpStatus.CONFLICT, "A avaliação já foi utilizada.");
    }

    @Transactional(rollbackFor = StripeException.class)
    public CheckoutSessionResponse checkout(UUID actor, DashboardPlan plan, UUID companyId) throws StripeException {
        if (!enabled) throw error(HttpStatus.SERVICE_UNAVAILABLE, "Subscrições de Dashboards indisponíveis.");
        if (plan.cents == 0 || plan.legacyModule() || plan.company != (companyId != null))
            throw error(HttpStatus.BAD_REQUEST, "Plano ou empresa inválidos.");
        if (companyId != null) requireMember(actor, companyId, true);
        String scope = scope(actor, companyId);
        lock("bundle:" + actor);
        if (bundled(plan) && hasBundleInAnotherCompany(actor, companyId))
            throw error(HttpStatus.CONFLICT, "Já existe um plano de pacote noutra empresa. Usa Gestão de Faturas.");
        lock(scope);
        if (isCurrent(trial(scope)) || (plan == DashboardPlan.PROACT_PESSOAL && currentSuiteTrial(actor) != null))
            throw error(HttpStatus.CONFLICT, "Já existe uma avaliação ativa.");
        if (plan == DashboardPlan.PROACT_PESSOAL && hasPersonalViaOtherPlan(actor))
            throw error(HttpStatus.CONFLICT, "ProAct Pessoal já está incluído numa subscrição ativa.");
        Slot last = latest(actor, companyId);
        if (last != null && last.holdsCheckout()) {
            if (!"INCOMPLETE".equals(last.status()) || last.checkoutId() == null)
                throw error(HttpStatus.CONFLICT, "Já existe uma subscrição ou um pagamento em curso.");
            Session previous = Session.retrieve(last.checkoutId());
            if ("open".equals(previous.getStatus()) && last.plan() == plan && actor.equals(last.actor()))
                return new CheckoutSessionResponse(previous.getId(), previous.getUrl());
            if (!"expired".equals(previous.getStatus()))
                throw error(HttpStatus.CONFLICT, "Já existe um checkout para esta subscrição.");
            db.sql("UPDATE billing.dashboard_subscriptions SET status = 'EXPIRED' WHERE id = :id")
                    .param("id", last.id()).update();
        }
        String priceId = configuredPrice(plan);
        if (priceId == null || !plan.matches(Price.retrieve(priceId)))
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "Preço Stripe indisponível ou divergente.");
        UUID id = UUID.nameUUIDFromBytes((scope + ":" + (last == null ? "first" : last.id()))
                .getBytes(StandardCharsets.UTF_8));
        db.sql("""
                INSERT INTO billing.dashboard_subscriptions (id, scope_key, account_id, company_id, plan, price_id, status)
                VALUES (:id, :scope, :actor, :company, :plan, :price, 'INCOMPLETE')
                """).param("id", id).param("scope", scope).param("actor", actor).param("company", companyId)
                .param("plan", plan.name()).param("price", priceId).update();
        var data = SessionCreateParams.SubscriptionData.builder().putMetadata(METADATA, id.toString());
        var params = SessionCreateParams.builder().setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .setSuccessUrl(returnUrl).setCancelUrl(returnUrl)
                .setClientReferenceId(actor.toString()).putMetadata(METADATA, id.toString())
                .setSubscriptionData(data.build())
                .addLineItem(SessionCreateParams.LineItem.builder().setPrice(priceId).setQuantity(1L).build())
                .build();
        Session checkout = Session.create(params, RequestOptions.builder().setIdempotencyKey("proact-dashboard-" + id).build());
        db.sql("UPDATE billing.dashboard_subscriptions SET checkout_id = :checkout WHERE id = :id")
                .param("checkout", checkout.getId()).param("id", id).update();
        return new CheckoutSessionResponse(checkout.getId(), checkout.getUrl());
    }

    public boolean dashboardSession(Session session) {
        return marker(session.getMetadata()) != null;
    }

    public boolean dashboardPrice(String priceId) {
        return priceId != null && java.util.Arrays.stream(DashboardPlan.values())
                .filter(plan -> !plan.legacyModule())
                .anyMatch(plan -> priceId.equals(configuredPrice(plan)));
    }

    @Transactional(rollbackFor = StripeException.class)
    public boolean routeSubscriptionEvent(StripeObject event) throws StripeException {
        String subscriptionId;
        UUID id;
        if (event instanceof Session session && dashboardSession(session)) {
            id = marker(session.getMetadata());
            subscriptionId = session.getSubscription();
            if (subscriptionId == null) {
                if ("expired".equals(session.getStatus()))
                    db.sql("""
                            UPDATE billing.dashboard_subscriptions SET status = 'EXPIRED'
                            WHERE id = :id AND checkout_id = :checkout AND status = 'INCOMPLETE'
                              AND stripe_subscription_id IS NULL
                            """).param("id", id).param("checkout", session.getId()).update();
                return true;
            }
        } else if (event instanceof Subscription subscription && marker(subscription.getMetadata()) != null) {
            id = marker(subscription.getMetadata());
            subscriptionId = subscription.getId();
        } else if (event instanceof Invoice invoice && invoice.getParent() != null
                && invoice.getParent().getSubscriptionDetails() != null) {
            var details = invoice.getParent().getSubscriptionDetails();
            id = marker(details.getMetadata());
            subscriptionId = details.getSubscription();
            if (id == null || subscriptionId == null) return false;
        } else {
            return false;
        }
        Slot slot = db.sql(SLOT_FIELDS + " WHERE id = :id FOR UPDATE")
                .param("id", id).query(Slot.class).optional().orElse(null);
        if (slot == null) return true;
        // Consultar o estado corrente depois do bloqueio impede que reentregas revertam uma alteração mais recente.
        Subscription stripe = Subscription.retrieve(subscriptionId);
        if (!id.equals(marker(stripe.getMetadata()))) return true;
        var items = stripe.getItems().getData();
        if (items.size() != 1 || !Objects.equals(slot.priceId(), items.get(0).getPrice().getId())
                || !Long.valueOf(1).equals(items.get(0).getQuantity())
                || (slot.stripeSubscriptionId() != null && !slot.stripeSubscriptionId().equals(stripe.getId()))) {
            db.sql("UPDATE billing.dashboard_subscriptions SET status = 'UNPAID' WHERE id = :id")
                    .param("id", id).update();
            return true;
        }
        var periodEnd = "trialing".equals(stripe.getStatus()) ? stripe.getTrialEnd() : items.get(0).getCurrentPeriodEnd();
        db.sql("""
                UPDATE billing.dashboard_subscriptions
                SET stripe_subscription_id = :stripe, status = upper(:status), period_end = :period
                WHERE id = :id
                """).param("stripe", stripe.getId()).param("status", stripe.getStatus())
                .param("period", periodEnd == null ? null : Instant.ofEpochSecond(periodEnd).atOffset(ZoneOffset.UTC))
                .param("id", id).update();
        return true;
    }

    private static UUID marker(Map<String, String> metadata) {
        if (metadata == null || !metadata.containsKey(METADATA)) return null;
        return UUID.fromString(metadata.get(METADATA));
    }

    private Slot latest(UUID actor, UUID companyId) {
        return db.sql(SLOT_FIELDS + " WHERE scope_key = :scope ORDER BY seq DESC LIMIT 1")
                .param("scope", scope(actor, companyId)).query(Slot.class).optional().orElse(null);
    }

    private Trial trial(String scope) {
        return db.sql("SELECT plan, expires_at FROM billing.dashboard_trials WHERE scope_key = :scope")
                .param("scope", scope).query(Trial.class).optional().orElse(null);
    }

    private Trial currentSuiteTrial(UUID actor) {
        return db.sql("""
                SELECT plan, expires_at FROM billing.dashboard_trials
                WHERE account_id = :actor AND plan = 'PROACT_SUITE' AND expires_at > now()
                """).param("actor", actor).query(Trial.class).optional().orElse(null);
    }

    private boolean hasTrialHistory(UUID actor, DashboardPlan plan, UUID companyId) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM billing.dashboard_subscriptions
                  WHERE stripe_subscription_id IS NOT NULL AND (scope_key = :scope
                    OR (account_id = :actor AND ((:personal AND plan = 'PROACT_SUITE')
                       OR (:suite AND plan IN ('PROACT_PESSOAL', 'PROACT_SUITE'))))))
                OR EXISTS (SELECT 1 FROM billing.dashboard_trials
                  WHERE account_id = :actor AND ((:personal AND plan = 'PROACT_SUITE')
                    OR (:suite AND plan IN ('PROACT_PESSOAL', 'PROACT_SUITE'))))
                """).param("scope", scope(actor, companyId)).param("actor", actor)
                .param("personal", plan == DashboardPlan.PROACT_PESSOAL)
                .param("suite", plan == DashboardPlan.PROACT_SUITE).query(Boolean.class).single();
    }

    private boolean hasPersonalAccess(UUID actor) {
        Slot personal = latest(actor, null);
        return (personal != null && isCurrent(personal)) || hasPersonalViaOtherPlan(actor);
    }

    private boolean hasPersonalViaOtherPlan(UUID actor) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM billing.dashboard_subscriptions
                  WHERE account_id = :actor AND plan = 'PROACT_SUITE'
                    AND status IN ('ACTIVE', 'TRIALING') AND period_end > now())
                OR EXISTS (SELECT 1 FROM billing.tb_subscriptions
                  WHERE user_public_id = :actor AND status IN ('ACTIVE', 'TRIALING')
                    AND upper(coalesce(nullif(module_code, ''), plan_code)) IN
                        ('DASHBOARDS_UTILIDADES', 'SUITE_COMPLETA', 'PRO_MENSAL', 'PRO_ANUAL', 'PROACT_ALL_IN_ONE'))
                """).param("actor", actor).query(Boolean.class).single();
    }

    private boolean hasBundleInAnotherCompany(UUID actor, UUID companyId) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM billing.dashboard_subscriptions WHERE account_id = :actor
                  AND company_id <> :company AND plan IN ('PROACT_EMPRESAS', 'PROACT_SUITE')
                  AND status IN ('INCOMPLETE', 'ACTIVE', 'TRIALING', 'PAST_DUE', 'UNPAID', 'PAUSED'))
                OR EXISTS (SELECT 1 FROM billing.dashboard_trials WHERE account_id = :actor
                  AND company_id <> :company AND plan IN ('PROACT_EMPRESAS', 'PROACT_SUITE') AND expires_at > now())
                """).param("actor", actor).param("company", companyId).query(Boolean.class).single();
    }

    private static boolean bundled(DashboardPlan plan) {
        return plan == DashboardPlan.PROACT_EMPRESAS || plan == DashboardPlan.PROACT_SUITE;
    }

    private void lock(String scope) {
        db.sql("SELECT true FROM pg_advisory_xact_lock(hashtextextended(:scope, 842913))")
                .param("scope", scope).query(Boolean.class).single();
    }

    private void requireMember(UUID actor, UUID companyId, boolean owner) {
        if (!member(actor, companyId, owner)) throw error(HttpStatus.FORBIDDEN, "Sem acesso à empresa.");
    }

    private boolean member(UUID actor, UUID companyId, boolean owner) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM registos.dashboard_billing_members
                  WHERE empresa_id = :company AND user_public_id = :actor AND (:owner = false OR proprietario))
                """).param("company", companyId).param("actor", actor).param("owner", owner)
                .query(Boolean.class).single();
    }

    private String configuredPrice(DashboardPlan plan) {
        String value = properties.getPrices().get(plan.name() + "_MONTHLY");
        return value != null && value.matches("price_[A-Za-z0-9]+") ? value : null;
    }

    private static String scope(UUID actor, UUID companyId) {
        return companyId == null ? "account:" + actor : "company:" + companyId;
    }

    private static String trialScope(UUID actor, DashboardPlan plan, UUID companyId) {
        return plan.legacyModule() ? "module:" + actor + ":" + plan.name() : scope(actor, companyId);
    }

    private static boolean covers(DashboardPlan actual, DashboardPlan requested) {
        return actual == requested || (requested == DashboardPlan.GESTAO_FATURAS && actual.company)
                || (requested == DashboardPlan.PROACT_EMPRESAS && actual == DashboardPlan.PROACT_SUITE);
    }

    private static boolean isCurrent(Slot slot) {
        return ("ACTIVE".equals(slot.status()) || "TRIALING".equals(slot.status()))
                && slot.periodEnd() != null && slot.periodEnd().toInstant().isAfter(Instant.now());
    }

    private static boolean isCurrent(Trial trial) {
        return trial != null && trial.expiresAt().toInstant().isAfter(Instant.now());
    }

    private static String effectiveStatus(Slot slot) {
        return isCurrent(slot) ? slot.status()
                : ("ACTIVE".equals(slot.status()) || "TRIALING".equals(slot.status())) ? "EXPIRED" : slot.status();
    }

    private static ResponseStatusException error(HttpStatus status, String description) {
        return new ResponseStatusException(status, description);
    }

    private record Slot(UUID id, UUID actor, DashboardPlan plan, String priceId, String status,
                        String checkoutId, String stripeSubscriptionId, OffsetDateTime periodEnd) {
        boolean holdsCheckout() {
            return List.of("INCOMPLETE", "ACTIVE", "TRIALING", "PAST_DUE", "UNPAID", "PAUSED").contains(status);
        }

        boolean blocksFreeTrial() {
            return holdsCheckout() && !("INCOMPLETE".equals(status) && stripeSubscriptionId == null && periodEnd == null);
        }
    }

    private record Trial(DashboardPlan plan, OffsetDateTime expiresAt) {}
    public record TrialCompany(UUID id, String denominacao) {}
    public record CatalogueItem(DashboardPlan code, String nome, long centimos, boolean porEmpresa,
                                String estado, boolean podeSubscrever, boolean ativo,
                                boolean podeExperimentar, OffsetDateTime avaliacaoAte) {}
}
