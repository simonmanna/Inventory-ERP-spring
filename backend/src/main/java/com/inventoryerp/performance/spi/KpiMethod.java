package com.inventoryerp.performance.spi;

import java.util.Arrays;

/** How the two parts of a figure combine (spec KPI-2). A group figure is rebuilt from the parts, never averaged. */
public enum KpiMethod {

    /** Total of the first part. */
    SUM("sum"),
    /** Number of records. */
    COUNT("count"),
    /** First ÷ second: the days per order. */
    AVERAGE("average"),
    /** First ÷ second, shown in percent or "times". */
    RATIO("ratio"),
    /** First − second: sales less cost. */
    DIFFERENCE("difference"),
    /** The value on the last day. */
    CLOSING("closing");

    private final String value;

    KpiMethod(String value) {
        this.value = value;
    }

    /** The value stored and sent. */
    public String value() {
        return value;
    }

    /** Needs the second part. */
    public boolean twoParts() {
        return this == AVERAGE || this == RATIO || this == DIFFERENCE;
    }

    /** Grows with every day of the period, so it is compared with the part of the target expected by now (CAL-9). */
    public boolean buildsUp() {
        return this == SUM || this == COUNT || this == DIFFERENCE;
    }

    public static KpiMethod of(String value) {
        return Arrays.stream(values()).filter(m -> m.value.equals(value)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown KPI method " + value));
    }
}
