package com.aneto.billing_service.models;

import com.stripe.model.Price;

public enum DashboardPlan {
    ENTRETENIMENTO("Entretenimento", 0, false),
    PROACT_PESSOAL("ProAct Pessoal", 299, false),
    GESTAO_FATURAS("Gestão de Faturas", 999, true),
    PROACT_EMPRESAS("ProAct Empresas", 1499, true),
    PROACT_SUITE("ProAct Suite", 1999, true),
    PLANOS_TREINOS("Planos e Treinos", 999, false),
    GESTAO_HORAS("Gestão de Horas", 799, false),
    AGENDA("Agenda", 499, false);

    public static final long TRIAL_DAYS = 15;
    public final String label;
    public final long cents;
    public final boolean company;

    DashboardPlan(String label, long cents, boolean company) {
        this.label = label;
        this.cents = cents;
        this.company = company;
    }

    public boolean matches(Price price) {
        return cents > 0 && Boolean.TRUE.equals(price.getActive()) && "eur".equals(price.getCurrency())
                && Long.valueOf(cents).equals(price.getUnitAmount()) && price.getRecurring() != null
                && "month".equals(price.getRecurring().getInterval())
                && Long.valueOf(1).equals(price.getRecurring().getIntervalCount())
                && "licensed".equals(price.getRecurring().getUsageType());
    }

    public boolean legacyModule() {
        return this == PLANOS_TREINOS || this == GESTAO_HORAS || this == AGENDA;
    }

    public static boolean reserved(String code) {
        if (code == null) return false;
        for (DashboardPlan plan : values())
            if (!plan.legacyModule() && plan.name().equalsIgnoreCase(code.strip())) return true;
        return false;
    }
}
