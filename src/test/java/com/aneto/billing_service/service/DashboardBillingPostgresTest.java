package com.aneto.billing_service.service;

import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.models.DashboardPlan;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.checkout.SessionCreateParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

@EnabledIfSystemProperty(named = "dashboard.pg.port", matches = "[0-9]{2,5}")
class DashboardBillingPostgresTest {
    @Test void pendingCheckoutWithoutSubscriptionAllowsOneFreeTrialWithoutCallingStripe() {
        var db = JdbcClient.create(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("dashboard.pg.port") + "/dashboard_test",
                "postgres", ""));
        UUID actor = UUID.randomUUID();
        UUID inPayment = UUID.randomUUID();
        for (UUID account : List.of(actor, inPayment)) {
            db.sql("""
                    INSERT INTO billing.dashboard_subscriptions
                      (id, scope_key, account_id, plan, price_id, checkout_id, stripe_subscription_id, status)
                    VALUES (gen_random_uuid(), :scope, :account, 'PROACT_PESSOAL', 'price_TestOnly100',
                            :checkout, :stripe, 'INCOMPLETE')
                    """).param("scope", "account:" + account).param("account", account)
                    .param("checkout", "cs_test_" + account).param("stripe", account.equals(inPayment) ? "sub_test_in_payment" : null)
                    .update();
        }
        var service = new DashboardBillingService(db, new StripePriceProperties(), true, "https://example.test");
        try (var stripe = mockStatic(Session.class)) {
            assertTrue(service.catalogue(actor, null).stream().anyMatch(plan -> plan.code() == DashboardPlan.PROACT_PESSOAL
                    && plan.podeExperimentar() && "INCOMPLETE".equals(plan.estado())));
            assertFalse(service.catalogue(inPayment, null).stream().anyMatch(plan -> plan.code() == DashboardPlan.PROACT_PESSOAL
                    && plan.podeExperimentar()));
            service.startTrial(actor, DashboardPlan.PROACT_PESSOAL, null, actor);
            assertTrue(service.catalogue(actor, null).stream().anyMatch(plan -> plan.code() == DashboardPlan.PROACT_PESSOAL
                    && plan.ativo() && !plan.podeExperimentar()));
            assertEquals("INCOMPLETE", db.sql("SELECT status FROM billing.dashboard_subscriptions WHERE account_id = :actor")
                    .param("actor", actor).query(String.class).single());
            assertThrows(ResponseStatusException.class,
                    () -> service.startTrial(actor, DashboardPlan.PROACT_PESSOAL, null, actor));
            stripe.verifyNoInteractions();
        }
    }

    @Test void freeTrialIsAuditedExpiresAndCannotBeRepeated() {
        var db = JdbcClient.create(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("dashboard.pg.port") + "/dashboard_test",
                "postgres", ""));
        UUID owner = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        UUID company = UUID.randomUUID();
        for (UUID actor : List.of(owner, admin, stranger)) {
            db.sql("INSERT INTO auth.tb_users(public_id) VALUES (:id)").param("id", actor).update();
        }
        db.sql("INSERT INTO registos.faturas_empresa(id, denominacao, nif) VALUES (:id, 'Sintética avaliação', '599998202')")
                .param("id", company).update();
        db.sql("""
                INSERT INTO registos.faturas_membro(id, empresa_id, user_public_id, papel, ativo)
                VALUES (gen_random_uuid(), :company, :owner, 'PROPRIETARIO', true)
                """).param("company", company).param("owner", owner).update();
        var service = new DashboardBillingService(db, new StripePriceProperties(), true, "https://example.test");
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.startTrial(stranger, DashboardPlan.PROACT_SUITE, company, admin)).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> service.startTrial(UUID.randomUUID(), DashboardPlan.AGENDA, null, admin)).getStatusCode().value());
        service.startTrial(owner, DashboardPlan.PROACT_SUITE, company, admin);
        assertTrue(service.catalogue(owner, null).stream().anyMatch(plan -> plan.code() == DashboardPlan.PROACT_PESSOAL
                && plan.ativo() && "TRIALING".equals(plan.estado())));
        assertEquals(admin, db.sql("SELECT granted_by FROM billing.dashboard_trials WHERE company_id = :company")
                .param("company", company).query(UUID.class).single());
        assertTrue(db.sql("""
                SELECT expires_at - started_at = interval '360 hours' FROM billing.dashboard_trials WHERE company_id = :company
                """).param("company", company).query(Boolean.class).single());
        assertTrue(db.sql("SELECT EXISTS (SELECT 1 FROM registos.dashboard_billing_entitlements WHERE empresa_id = :company)")
                .param("company", company).query(Boolean.class).single());
        assertFalse(db.sql("SELECT EXISTS (SELECT 1 FROM billing.dashboard_subscriptions WHERE company_id = :company)")
                .param("company", company).query(Boolean.class).single());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.checkout(owner, DashboardPlan.GESTAO_FATURAS, company)).getStatusCode().value());
        db.sql("""
                UPDATE billing.dashboard_trials SET started_at = now() - interval '20 days',
                    expires_at = now() - interval '5 days' WHERE company_id = :company
                """).param("company", company).update();
        assertFalse(service.catalogue(owner, company).stream().anyMatch(plan -> plan.code() == DashboardPlan.GESTAO_FATURAS
                && (plan.ativo() || plan.podeExperimentar())));
        assertFalse(db.sql("SELECT EXISTS (SELECT 1 FROM registos.dashboard_billing_entitlements WHERE empresa_id = :company)")
                .param("company", company).query(Boolean.class).single());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.startTrial(owner, DashboardPlan.GESTAO_FATURAS, company, owner)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.startTrial(owner, DashboardPlan.PROACT_PESSOAL, null, owner)).getStatusCode().value());

        service.startTrial(owner, DashboardPlan.AGENDA, null, owner);
        assertTrue(service.catalogue(owner, null).stream().anyMatch(plan -> plan.code() == DashboardPlan.AGENDA && plan.ativo()));
        assertFalse(service.catalogue(stranger, null).stream().anyMatch(plan -> plan.code() == DashboardPlan.AGENDA && plan.ativo()));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.startTrial(owner, DashboardPlan.AGENDA, null, admin)).getStatusCode().value());
    }

    @Test void bundleCannotCoverASecondCompanyForTheSameAccount() throws Exception {
        var db = JdbcClient.create(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("dashboard.pg.port") + "/dashboard_test",
                "postgres", ""));
        UUID actor = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        for (UUID company : List.of(first, second)) {
            db.sql("INSERT INTO registos.faturas_empresa(id, denominacao, nif) VALUES (:id, 'Sintética Suite', :nif)")
                    .param("id", company).param("nif", company.equals(first) ? "599998200" : "599998201").update();
            db.sql("""
                    INSERT INTO registos.faturas_membro(id, empresa_id, user_public_id, papel, ativo)
                    VALUES (gen_random_uuid(), :company, :actor, 'PROPRIETARIO', true)
                    """).param("company", company).param("actor", actor).update();
        }
        db.sql("""
                INSERT INTO billing.dashboard_subscriptions
                  (id, scope_key, account_id, company_id, plan, price_id, status, period_end)
                VALUES (gen_random_uuid(), :scope, :actor, :company, 'PROACT_SUITE', 'price_TestOnly100',
                        'ACTIVE', now() + interval '14 days')
                """).param("scope", "company:" + first).param("actor", actor).param("company", first).update();
        var service = new DashboardBillingService(db, new StripePriceProperties(), true, "https://example.test");
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.checkout(actor, DashboardPlan.PROACT_SUITE, second)).getStatusCode().value());
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> service.checkout(actor, DashboardPlan.GESTAO_FATURAS, second)).getStatusCode().value());
    }

    @Test void trialCheckoutAndWebhookStayWithinTheSelectedCompany() throws Exception {
        var db = JdbcClient.create(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("dashboard.pg.port") + "/dashboard_test",
                "postgres", ""));
        db.sql("""
                CREATE TABLE IF NOT EXISTS billing.tb_subscriptions
                  (user_public_id uuid, module_code text, plan_code text, status text)
                """).update();
        UUID company = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID reader = UUID.randomUUID();
        db.sql("INSERT INTO registos.faturas_empresa(id, denominacao, nif) VALUES (:id, 'Sintética Checkout', '599998199')")
                .param("id", company).update();
        for (UUID actor : List.of(owner, reader)) {
            db.sql("""
                    INSERT INTO registos.faturas_membro(id, empresa_id, user_public_id, papel, ativo)
                    VALUES (gen_random_uuid(), :company, :actor, :role, true)
                    """).param("company", company).param("actor", actor)
                    .param("role", actor.equals(owner) ? "PROPRIETARIO" : "LEITOR").update();
        }
        var prices = new StripePriceProperties();
        String priceId = "price_TestOnly100";
        prices.getPrices().put("GESTAO_FATURAS_MONTHLY", priceId);
        var service = new DashboardBillingService(db, prices, true, "https://example.test");
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.checkout(reader, DashboardPlan.GESTAO_FATURAS, company)).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.catalogue(owner, UUID.randomUUID())).getStatusCode().value());

        var price = new Price();
        price.setId(priceId);
        price.setActive(true);
        price.setUnitAmount(999L);
        price.setCurrency("eur");
        var recurring = new Price.Recurring();
        recurring.setInterval("month");
        recurring.setIntervalCount(1L);
        recurring.setUsageType("licensed");
        price.setRecurring(recurring);

        var captured = new AtomicReference<SessionCreateParams>();
        var checkout = new Session();
        checkout.setId("cs_test_ProActDashboard");
        checkout.setUrl("https://checkout.stripe.com/c/pay/cs_test_ProActDashboard");
        try (var stripePrices = mockStatic(Price.class); var stripeSessions = mockStatic(Session.class);
             var stripeSubscriptions = mockStatic(Subscription.class)) {
            stripePrices.when(() -> Price.retrieve(priceId)).thenReturn(price);
            stripeSessions.when(() -> Session.create(any(SessionCreateParams.class), any(RequestOptions.class)))
                    .thenAnswer(call -> { captured.set(call.getArgument(0)); return checkout; });
            assertEquals(checkout.getId(), service.checkout(owner, DashboardPlan.GESTAO_FATURAS, company).sessionId());
            assertNull(captured.get().getSubscriptionData().getTrialPeriodDays());
            assertEquals(priceId, captured.get().getLineItems().getFirst().getPrice());

            var subscription = new Subscription();
            subscription.setId("sub_test_ProActDashboard");
            subscription.setMetadata(captured.get().getSubscriptionData().getMetadata());
            subscription.setStatus("trialing");
            subscription.setTrialEnd(Instant.now().plusSeconds(1200).getEpochSecond());
            var item = new SubscriptionItem();
            item.setPrice(price);
            item.setQuantity(1L);
            var items = new SubscriptionItemCollection();
            items.setData(List.of(item));
            subscription.setItems(items);
            stripeSubscriptions.when(() -> Subscription.retrieve(subscription.getId())).thenReturn(subscription);
            assertTrue(service.routeSubscriptionEvent(subscription));
            var fiscal = service.catalogue(reader, company).stream()
                    .filter(plan -> plan.code() == DashboardPlan.GESTAO_FATURAS).findFirst().orElseThrow();
            assertEquals("TRIALING", fiscal.estado());
            assertTrue(fiscal.ativo());
            assertFalse(fiscal.podeSubscrever());
            subscription.setStatus("canceled");
            assertTrue(service.routeSubscriptionEvent(subscription));
            assertFalse(service.catalogue(reader, company).stream()
                    .anyMatch(plan -> plan.code() == DashboardPlan.GESTAO_FATURAS && plan.ativo()));
        }
    }
}
