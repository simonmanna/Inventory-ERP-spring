package com.inventoryerp.performance.spi;

import java.time.LocalDate;
import java.util.Map;

/**
 * Whose target is wanted, for which KPI and period (LIF-11). Only a target for exactly these days and filters fits.
 *
 * @param level company, department, team or employee
 * @param userId the login of the employee; null without one and for the other levels
 * @param salesTeamId the sales team an organisation team is linked to; null without one and for the other levels
 */
public record KpiTargetQuery(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters, String level,
        String userId, String salesTeamId) {

    public String filter(KpiFilter f) {
        return filters.get(f);
    }
}
