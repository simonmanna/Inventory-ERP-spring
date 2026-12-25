package com.inventoryerp.performance.spi;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * One KPI for many owners over one period (OPS-3: one query, not one per owner).
 *
 * @param from first day, in the company's time zone (SRC-3)
 * @param to last day, included; the day a closing balance is read on
 * @param filters only filters the KPI declared
 */
public record KpiQuery(String key, LocalDate from, LocalDate to, Map<KpiFilter, String> filters, List<KpiOwner> owners) {

    public String filter(KpiFilter f) {
        return filters.get(f);
    }
}
