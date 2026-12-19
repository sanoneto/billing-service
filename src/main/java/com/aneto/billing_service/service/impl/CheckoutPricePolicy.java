package com.aneto.billing_service.service.impl;

import com.aneto.billing_service.config.StripePriceProperties;
import com.aneto.billing_service.dto.request.CreateCheckoutRequest;
import com.stripe.exception.StripeException;
import com.stripe.model.Price;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;

final class CheckoutPricePolicy {
    private CheckoutPricePolicy() {}

    static String code(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_]+")) throw denied();
        return value.toUpperCase(Locale.ROOT);
    }

    static String authorize(StripePriceProperties config, CreateCheckoutRequest request,
                            java.util.UUID actor, String plan, String module) throws StripeException {
        String id = request.priceId();
        if (!plan.equals(module) || request.userPublicId() == null || id == null
                || !id.matches("price_[A-Za-z0-9]+")) throw denied();

        boolean test = id.equals(config.getTestPriceId());
        if (test) {
            if (!request.userPublicId().equals(actor) || !request.userPublicId().equals(config.getTestUserId())
                    || !module.equals(code(config.getTestModule()))) throw denied();
        } else {
            var prices = config.getPrices();
            if (prices == null || prices.entrySet().stream()
                    .filter(e -> module.equalsIgnoreCase(e.getKey())).count() != 1
                    || prices.entrySet().stream().filter(e -> id.equals(e.getValue())).count() != 1
                    || prices.entrySet().stream().noneMatch(e -> module.equalsIgnoreCase(e.getKey())
                    && id.equals(e.getValue()))) throw denied();
        }

        // Check the server-authorized Stripe price before creating any customer or subscription.
        Price price = Price.retrieve(id);
        if (!id.equals(price.getId()) || !Boolean.TRUE.equals(price.getActive())
                || price.getRecurring() == null || price.getUnitAmountDecimal() == null
                || !"per_unit".equals(price.getBillingScheme())
                || (test ? price.getUnitAmountDecimal().signum() != 0 || !"eur".equals(price.getCurrency())
                    || !"licensed".equals(price.getRecurring().getUsageType())
                    : price.getUnitAmountDecimal().signum() <= 0)) throw denied();
        return id;
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Preço não autorizado para este produto e utilizador.");
    }
}
