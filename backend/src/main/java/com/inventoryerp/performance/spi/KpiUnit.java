package com.inventoryerp.performance.spi;

import java.util.Arrays;

/** What a figure is counted in (spec KPI-1). */
public enum KpiUnit {

    MONEY("money"), NUMBER("number"), PERCENT("percent"), DAYS("days"), TIMES("times"),
    /** A unit the company typed, such as "visits". */
    OTHER("other");

    private final String value;

    KpiUnit(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static KpiUnit of(String value) {
        return Arrays.stream(values()).filter(u -> u.value.equals(value)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown KPI unit " + value));
    }
}
