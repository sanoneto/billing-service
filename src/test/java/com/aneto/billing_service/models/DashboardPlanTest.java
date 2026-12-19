package com.aneto.billing_service.models;

import com.stripe.model.Price;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DashboardPlanTest {
    @Test void exactRecurringEuroPriceIsRequired() {
        var price = new Price();
        var recurring = new Price.Recurring();
        recurring.setInterval("month");
        recurring.setIntervalCount(1L);
        recurring.setUsageType("licensed");
        price.setRecurring(recurring);
        price.setActive(true);
        price.setCurrency("eur");
        price.setUnitAmount(999L);
        assertTrue(DashboardPlan.GESTAO_FATURAS.matches(price));
        assertFalse(DashboardPlan.PROACT_EMPRESAS.matches(price));
        assertFalse(DashboardPlan.ENTRETENIMENTO.matches(price));
        price.setCurrency("usd");
        assertFalse(DashboardPlan.GESTAO_FATURAS.matches(price));
        price.setCurrency("eur");
        recurring.setInterval("year");
        assertFalse(DashboardPlan.GESTAO_FATURAS.matches(price));
    }
}
