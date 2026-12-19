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
        String interval = null;
        if (test) {
            if (!request.userPublicId().equals(actor) || !request.userPublicId().equals(config.getTestUserId())
                    || !module.equals(code(config.getTestModule()))) throw denied();
        } else {
            var monthly = config.getPrices();
            var yearly = config.getYearlyPrices();
            if (monthly == null || yearly == null) throw denied();
            long matches = java.util.stream.Stream.concat(monthly.values().stream(), yearly.values().stream())
                    .filter(id::equals).count();
            if (matches != 1) throw denied();
            if (matchesSlot(monthly, module, id)) interval = "month";
            else if (matchesSlot(yearly, module, id)) interval = "year";
            else throw denied();
        }

        Price price = Price.retrieve(id);
        var recurring = price.getRecurring();
        if (!id.equals(price.getId()) || !Boolean.TRUE.equals(price.getActive())
                || recurring == null || price.getUnitAmountDecimal() == null
                || !"per_unit".equals(price.getBillingScheme()) || !"eur".equals(price.getCurrency())
                || !"licensed".equals(recurring.getUsageType())
                || !Long.valueOf(1).equals(recurring.getIntervalCount())
                || (test ? price.getUnitAmountDecimal().signum() != 0
                    : price.getUnitAmountDecimal().signum() <= 0 || !interval.equals(recurring.getInterval()))) {
            throw denied();
        }
        return id;
    }

    private static boolean matchesSlot(java.util.Map<String, String> prices, String module, String id) {
        var entries = prices.entrySet().stream().filter(e -> module.equalsIgnoreCase(e.getKey())).toList();
        return entries.size() == 1 && id.equals(entries.get(0).getValue());
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Preço não autorizado para este produto e utilizador.");
    }
}
