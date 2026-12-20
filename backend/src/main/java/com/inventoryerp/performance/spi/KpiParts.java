package com.inventoryerp.performance.spi;

import java.math.BigDecimal;
import java.util.Map;

/**
 * One figure as two raw parts (ADR-S104 §4). {@code part} is the amount, the number of records or the top of the
 * fraction; {@code whole} is the second part and null for a sum, count or closing balance.
 *
 * @param detail facts shown beside the figure, such as people without records (ATT-11); may be empty
 */
public record KpiParts(BigDecimal part, BigDecimal whole, Map<String, Object> detail) {

    public KpiParts {
        detail = detail == null ? Map.of() : detail;
    }

    public static KpiParts of(BigDecimal part) {
        return new KpiParts(part, null, Map.of());
    }

    public static KpiParts of(BigDecimal part, BigDecimal whole) {
        return new KpiParts(part, whole, Map.of());
    }

    public KpiParts plus(KpiParts other) {
        return new KpiParts(add(part, other.part), add(whole, other.whole), detail);
    }

    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        return a == null ? b : b == null ? a : a.add(b);
    }
}
