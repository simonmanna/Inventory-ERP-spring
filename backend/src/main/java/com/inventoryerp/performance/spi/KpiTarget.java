package com.inventoryerp.performance.spi;

import java.math.BigDecimal;

/**
 * A target the company already has for a KPI, which a goal can copy (LIF-11).
 *
 * @param kind {@value #SALES_TARGET} or {@value #BUDGET}
 * @param id its own id there
 * @param name how the screen tells two of them apart; null when the kind says enough
 * @param amount in the unit of the KPI
 * @param permission what somebody needs to see it where it comes from
 */
public record KpiTarget(String kind, String id, String name, BigDecimal amount, String permission) {

    public static final String SALES_TARGET = "sales_target";
    public static final String BUDGET = "budget";
}
