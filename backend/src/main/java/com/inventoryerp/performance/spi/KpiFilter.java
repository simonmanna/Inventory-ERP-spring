package com.inventoryerp.performance.spi;

import java.util.Arrays;

/** What a figure can be limited to (spec KPI-1). A filter the KPI cannot honour is refused, never ignored (KPI-8). */
public enum KpiFilter {

    BRANCH("branchId"), CATEGORY("productCategoryId"), COST_CENTRE("costCenterId"), PROJECT("projectId"),
    DEPARTMENT("departmentId"),
    /** The budget a budget KPI is measured against; always needed there. */
    BUDGET("budgetId");

    private final String key;

    KpiFilter(String key) {
        this.key = key;
    }

    /** The JSON key and column name. */
    public String key() {
        return key;
    }

    public static KpiFilter of(String key) {
        return Arrays.stream(values()).filter(f -> f.key.equals(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown KPI filter " + key));
    }
}
