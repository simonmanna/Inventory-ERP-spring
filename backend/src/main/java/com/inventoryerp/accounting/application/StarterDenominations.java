package com.inventoryerp.accounting.application;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * ADR-S106: the notes and coins a company starts with for a currency. They are copied into editable
 * {@code CurrencyDenomination} rows the first time a company sets the currency up; from then on the rows are the
 * source and this list is not read again. The lists are the ones the till's shift-close count has used so far
 * ({@code web/src/features/pos/currency.ts}).
 */
final class StarterDenominations {

    private StarterDenominations() {}

    private static final Map<String, List<String>> FACES = Map.ofEntries(
            Map.entry("UGX", List.of("50000", "20000", "10000", "5000", "2000", "1000", "500", "200", "100", "50")),
            Map.entry("KES", List.of("1000", "500", "200", "100", "50", "20", "10", "5", "1")),
            Map.entry("TZS", List.of("10000", "5000", "2000", "1000", "500", "200", "100", "50")),
            Map.entry("RWF", List.of("5000", "2000", "1000", "500", "100", "50", "20", "10", "5")),
            Map.entry("SSP", List.of("1000", "500", "100", "50", "25", "20", "10", "5", "1")),
            Map.entry("ETB", List.of("200", "100", "50", "10", "5", "1")),
            Map.entry("IDR", List.of("100000", "50000", "20000", "10000", "5000", "2000", "1000", "500", "200", "100")),
            Map.entry("USD", List.of("100", "50", "20", "10", "5", "2", "1", "0.25", "0.1", "0.05", "0.01")),
            Map.entry("EUR", List.of("500", "200", "100", "50", "20", "10", "5", "2", "1", "0.5", "0.2", "0.1", "0.05",
                    "0.02", "0.01")),
            Map.entry("GBP", List.of("50", "20", "10", "5", "2", "1", "0.5", "0.2", "0.1", "0.05", "0.02", "0.01")),
            Map.entry("AED", List.of("1000", "500", "200", "100", "50", "20", "10", "5", "1", "0.5", "0.25")),
            Map.entry("SAR", List.of("500", "100", "50", "10", "5", "1", "0.5", "0.25", "0.1", "0.05")),
            Map.entry("EGP", List.of("200", "100", "50", "20", "10", "5", "1", "0.5", "0.25")));

    private static final List<String> WHOLE_UNITS = List.of("50000", "20000", "10000", "5000", "2000", "1000", "500",
            "200", "100", "50", "20", "10", "5", "1");
    private static final List<String> WITH_CENTS = List.of("1000", "500", "200", "100", "50", "20", "10", "5", "2", "1",
            "0.5", "0.25", "0.1", "0.05", "0.01");

    /**
     * Face values for {@code code}, largest first. A currency without a list of its own gets the usual 1-2-5 steps:
     * whole units for a currency without decimals, down to 0.01 otherwise. No face has more decimals than the currency.
     */
    static List<BigDecimal> of(String code, int decimalPlaces) {
        List<String> faces = FACES.get(code == null ? "" : code.toUpperCase());
        if (faces == null) {
            faces = decimalPlaces <= 0 ? WHOLE_UNITS : WITH_CENTS;
        }
        return faces.stream().map(BigDecimal::new).filter(f -> f.scale() <= Math.max(decimalPlaces, 0)).toList();
    }
}
