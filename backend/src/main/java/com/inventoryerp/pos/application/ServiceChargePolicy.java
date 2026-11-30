package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.Obj;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * ADR-S099 — the organisation's restaurant service-charge setting ({@code pos} module config {@code serviceCharge}),
 * resolved with its defaults and the {@code serviceCharge} capability of the POS mode.
 *
 * <p>The charge is {@link #active() active} only when the capability is on (default: restaurant mode only), the setting
 * is {@code enabled} and {@code percent > 0}. Defaults: disabled, 0 %, taxable, label "Service charge", applies to
 * dine-in orders. {@code taxId} null = the organisation's default sales tax ({@code accounting.defaultSalesTaxId}).
 */
public record ServiceChargePolicy(boolean capability, boolean enabled, BigDecimal percent, boolean taxable,
        String label, String appliesTo, String taxId) {

    public static final String DEFAULT_LABEL = "Service charge";
    public static final String DINE_IN = "dine_in";
    public static final String ALL = "all";
    public static final List<String> APPLIES_TO = List.of(DINE_IN, ALL);

    /** The stored setting (any shape; unknown or missing values take their defaults) under {@code capability}. */
    public static ServiceChargePolicy of(Object raw, boolean capability) {
        Map<String, Object> m = raw instanceof Map<?, ?> map ? PosSql.map(map) : Map.of();
        BigDecimal percent = BigDecimal.ZERO;
        Object p = m.get("percent");
        if (p instanceof Number || p instanceof String) {
            try {
                percent = new BigDecimal(p.toString().trim());
            } catch (NumberFormatException e) {
                percent = BigDecimal.ZERO;
            }
        }
        Object label = m.get("label");
        Object applies = m.get("appliesTo");
        Object tax = m.get("taxId");
        return new ServiceChargePolicy(capability, Boolean.TRUE.equals(m.get("enabled")), percent,
                !Boolean.FALSE.equals(m.get("taxable")),
                label instanceof String s && !s.isBlank() ? s.trim() : DEFAULT_LABEL,
                applies instanceof String a && APPLIES_TO.contains(a) ? a : DINE_IN,
                tax instanceof String t && !t.isBlank() ? t : null);
    }

    /** Charged at all: capability on, enabled and a positive percentage. */
    public boolean active() {
        return capability && enabled && percent.signum() > 0;
    }

    /** Charged on an order of {@code orderType} ({@code dine_in} | {@code takeaway} | {@code delivery}). */
    public boolean appliesTo(Object orderType) {
        return active() && (ALL.equals(appliesTo) || DINE_IN.equals(orderType == null ? null : orderType.toString()));
    }

    /** The bill line's description, e.g. "Service charge 10%". */
    public String lineLabel() {
        return label + " " + percent.stripTrailingZeros().toPlainString() + "%";
    }

    /** Settings view (GET /pos/settings {@code serviceCharge}). */
    public Map<String, Object> toMap() {
        return Obj.of("enabled", enabled, "percent", PosSql.js(percent), "taxable", taxable, "label", label,
                "appliesTo", appliesTo, "taxId", taxId, "active", active());
    }
}
