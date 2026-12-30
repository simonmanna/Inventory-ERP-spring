package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.Obj;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * R-series (docs/spec/pos-retail.md) — the organisation's retail till settings ({@code pos} module config
 * {@code retail}), resolved with their defaults. Every field is optional in storage; a missing or malformed value takes
 * its default, so an organisation that never saved the object keeps today's behaviour.
 */
public record RetailSettings(CashRounding cashRounding, List<CashRounding> earlierCashRounding, String serialCapture,
        String lotCapture, String expiredStock, ScaleBarcode scaleBarcode, Integer returnWindowDays,
        boolean refundToStoreCredit, boolean noSaleRequiresApproval, boolean belowCostRequiresApproval,
        boolean minimumMarginRequiresApproval, boolean autoPrintReceipt, boolean taxExemptCustomers,
        String noReceiptReturns, boolean removalsRequireApproval, Integer idleLockMinutes, boolean registeredTillsOnly) {

    /**
     * The stored key of the rounding rules a save replaced, the latest first. A till that sends a sale later rounded its
     * cash by the rule it had (ADR-S106 rule 12). Written by the settings service, not part of the view.
     */
    static final String EARLIER_CASH_ROUNDING = "earlierCashRounding";

    public static final List<String> SERIAL_CAPTURE = List.of("off", "prompt", "required");
    public static final List<String> LOT_CAPTURE = List.of("auto", "prompt");
    public static final List<String> EXPIRED_STOCK = List.of("allow", "warn", "block");
    public static final List<String> ROUNDING_MODES = List.of("nearest", "down", "up");
    public static final List<String> ROUNDING_APPLIES = List.of("cash", "all");
    public static final List<String> SCALE_VALUE_TYPES = List.of("weight", "price");
    /** No-receipt returns: off, refunded to store credit only (default), or to cash or store credit. */
    public static final List<String> NO_RECEIPT_RETURNS = List.of("off", "store_credit", "any");

    /** Cash rounding: the bill total is rounded to a multiple of {@code increment} (0 = off). */
    public record CashRounding(BigDecimal increment, String mode, String appliesTo) {

        public boolean active() {
            return increment != null && increment.signum() > 0;
        }

        /** {@code amount} rounded to the increment (HALF_UP for {@code nearest}). */
        public BigDecimal apply(BigDecimal amount) {
            if (!active() || amount == null) {
                return amount;
            }
            RoundingMode rm = switch (mode) {
                case "down" -> RoundingMode.FLOOR;
                case "up" -> RoundingMode.CEILING;
                default -> RoundingMode.HALF_UP;
            };
            return amount.divide(increment, 0, rm).multiply(increment);
        }

        /** The most of {@code amount} that whole increments can pay. */
        BigDecimal within(BigDecimal amount) {
            return active() ? amount.divide(increment, 0, RoundingMode.FLOOR).multiply(increment) : amount;
        }

        /** True when both round every amount alike; two rules that round nothing do. */
        boolean same(CashRounding other) {
            return increment.compareTo(other.increment) == 0
                    && (!active() || (mode.equals(other.mode) && appliesTo.equals(other.appliesTo)));
        }

        /** A stored or stated rule (any shape) with its defaults. */
        static CashRounding of(Object raw) {
            Map<String, Object> m = raw instanceof Map<?, ?> map ? PosSql.map(map) : Map.of();
            BigDecimal increment = dec(m.get("increment"));
            return new CashRounding(increment == null || increment.signum() < 0 ? BigDecimal.ZERO : increment,
                    pick(m.get("mode"), ROUNDING_MODES, "nearest"), pick(m.get("appliesTo"), ROUNDING_APPLIES, "cash"));
        }

        /** True when a payment with these tenders takes the cash-rounded total. */
        public boolean appliesToPayment(boolean hasCash) {
            return active() && ("all".equals(appliesTo) || hasCash);
        }

        Map<String, Object> toMap() {
            return Obj.of("increment", PosSql.js(increment), "mode", mode, "appliesTo", appliesTo);
        }
    }

    /**
     * In-store (scale label) barcodes: EAN-13 {@code PP IIIII VVVVV C} — prefix, item code (the product's
     * {@code code}/{@code sku}/{@code barcode}), value (weight in kg × 10^decimals or price in currency units ×
     * 10^decimals) and check digit.
     */
    public record ScaleBarcode(boolean enabled, List<String> prefixes, int itemDigits, int valueDigits,
            String valueType, int valueDecimals) {

        Map<String, Object> toMap() {
            return Obj.of("enabled", enabled, "prefixes", prefixes, "itemDigits", itemDigits, "valueDigits", valueDigits,
                    "valueType", valueType, "valueDecimals", valueDecimals);
        }
    }

    /** The stored {@code retail} object (any shape) with its defaults. */
    public static RetailSettings of(Object raw) {
        Map<String, Object> m = raw instanceof Map<?, ?> map ? PosSql.map(map) : Map.of();
        Map<String, Object> sb = m.get("scaleBarcode") instanceof Map<?, ?> s ? PosSql.map(s) : Map.of();
        List<CashRounding> earlier = m.get(EARLIER_CASH_ROUNDING) instanceof List<?> l
                ? l.stream().map(CashRounding::of).filter(CashRounding::active).toList() : List.of();
        List<String> prefixes = new ArrayList<>();
        if (sb.get("prefixes") instanceof List<?> l) {
            l.forEach(p -> {
                if (p != null && p.toString().matches("\\d{1,3}")) {
                    prefixes.add(p.toString());
                }
            });
        }
        if (prefixes.isEmpty()) {
            for (int i = 20; i <= 29; i++) {
                prefixes.add(String.valueOf(i));
            }
        }
        ScaleBarcode scale = new ScaleBarcode(Boolean.TRUE.equals(sb.get("enabled")), prefixes,
                intIn(sb.get("itemDigits"), 1, 8, 5), intIn(sb.get("valueDigits"), 1, 8, 5),
                pick(sb.get("valueType"), SCALE_VALUE_TYPES, "weight"), intIn(sb.get("valueDecimals"), 0, 4, 3));
        Integer window = m.get("returnWindowDays") instanceof Number n && n.intValue() > 0 ? n.intValue() : null;
        return new RetailSettings(CashRounding.of(m.get("cashRounding")), earlier,
                pick(m.get("serialCapture"), SERIAL_CAPTURE, "prompt"),
                pick(m.get("lotCapture"), LOT_CAPTURE, "auto"), pick(m.get("expiredStock"), EXPIRED_STOCK, "warn"),
                scale, window, !Boolean.FALSE.equals(m.get("refundToStoreCredit")),
                Boolean.TRUE.equals(m.get("noSaleRequiresApproval")),
                Boolean.TRUE.equals(m.get("belowCostRequiresApproval")),
                Boolean.TRUE.equals(m.get("minimumMarginRequiresApproval")),
                Boolean.TRUE.equals(m.get("autoPrintReceipt")),
                !Boolean.FALSE.equals(m.get("taxExemptCustomers")),
                pick(m.get("noReceiptReturns"), NO_RECEIPT_RETURNS, "store_credit"),
                Boolean.TRUE.equals(m.get("removalsRequireApproval")),
                m.get("idleLockMinutes") instanceof Number idle && idle.intValue() > 0 ? idle.intValue() : null,
                Boolean.TRUE.equals(m.get("registeredTillsOnly")));
    }

    /** Whether the company rounds, or has rounded, its cash by {@code rule}. */
    boolean knows(CashRounding rule) {
        return rule.same(cashRounding) || earlierCashRounding.stream().anyMatch(rule::same);
    }

    /** The rules to keep as {@link #EARLIER_CASH_ROUNDING} when {@code next} is saved over these settings. */
    List<Map<String, Object>> earlierThan(CashRounding next) {
        List<CashRounding> out = new ArrayList<>();
        for (CashRounding r : Stream.concat(Stream.of(cashRounding), earlierCashRounding.stream()).toList()) {
            if (r.active() && !r.same(next) && out.stream().noneMatch(r::same)) {
                out.add(r);
            }
        }
        return out.stream().map(CashRounding::toMap).toList();
    }

    /** Settings view (GET /pos/settings {@code retail}). */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cashRounding", cashRounding.toMap());
        out.put("serialCapture", serialCapture);
        out.put("lotCapture", lotCapture);
        out.put("expiredStock", expiredStock);
        out.put("scaleBarcode", scaleBarcode.toMap());
        out.put("returnWindowDays", returnWindowDays);
        out.put("refundToStoreCredit", refundToStoreCredit);
        out.put("noSaleRequiresApproval", noSaleRequiresApproval);
        out.put("belowCostRequiresApproval", belowCostRequiresApproval);
        out.put("minimumMarginRequiresApproval", minimumMarginRequiresApproval);
        out.put("autoPrintReceipt", autoPrintReceipt);
        out.put("taxExemptCustomers", taxExemptCustomers);
        out.put("noReceiptReturns", noReceiptReturns);
        out.put("removalsRequireApproval", removalsRequireApproval);
        out.put("idleLockMinutes", idleLockMinutes);
        out.put("registeredTillsOnly", registeredTillsOnly);
        return out;
    }

    private static String pick(Object v, List<String> allowed, String dflt) {
        return v instanceof String s && allowed.contains(s) ? s : dflt;
    }

    private static int intIn(Object v, int min, int max, int dflt) {
        return v instanceof Number n && n.intValue() >= min && n.intValue() <= max ? n.intValue() : dflt;
    }

    private static BigDecimal dec(Object v) {
        if (v instanceof Number || v instanceof String) {
            try {
                return new BigDecimal(v.toString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
