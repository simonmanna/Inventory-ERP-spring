package com.inventoryerp.pos.application;

import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR-S106: the company's settings for tills that take other currencies, stored as {@code multiCurrency} in the POS
 * module config. Today that is how a refund of a sale paid in another currency may be paid out:
 *
 * <ul>
 *   <li>{@code base_original}: in the company's currency, at the value the sale was taken at;</li>
 *   <li>{@code tender_original}: in the currency the customer paid in, at the rate stored on that payment;</li>
 *   <li>{@code tender_current}: in the currency the customer paid in, at today's approved rate for giving it out.</li>
 * </ul>
 *
 * <p>The value refunded is the same under every policy; the policy decides the currency and rate of the pay-out.
 * A company that never saved the setting allows {@code base_original} only.
 *
 * <p>{@code rateOldAfterHours}: from which age on a till shows the rate as an old one (0: never). It only says so; the
 * sale goes on at that rate until somebody enters a new one.
 */
public record MultiCurrencySettings(List<String> refundPolicies, String defaultRefundPolicy, int rateOldAfterHours) {

    /** A rate of yesterday is an old one. */
    public static final int RATE_OLD_AFTER_HOURS = 24;

    /** The longest age that can be set: 30 days. */
    public static final int MAX_RATE_HOURS = 720;

    /** Every pay-out policy, in the order they are offered. */
    public static final List<String> REFUND_POLICIES = List.of("base_original", "tender_original", "tender_current");

    /** The stored {@code multiCurrency} object (any shape) with its defaults. */
    public static MultiCurrencySettings of(Object raw) {
        Map<String, Object> m = raw instanceof Map<?, ?> map ? PosSql.map(map) : Map.of();
        List<String> allowed = new ArrayList<>();
        if (m.get("refundPolicies") instanceof List<?> l) {
            for (String p : REFUND_POLICIES) {
                if (l.contains(p)) {
                    allowed.add(p);
                }
            }
        }
        if (allowed.isEmpty()) {
            allowed.add("base_original");
        }
        Object chosen = m.get("defaultRefundPolicy");
        String def = chosen instanceof String s && allowed.contains(s) ? s : allowed.getFirst();
        int hours = m.get("rateOldAfterHours") instanceof Number n && n.intValue() >= 0 && n.intValue() <= MAX_RATE_HOURS
                ? n.intValue() : RATE_OLD_AFTER_HOURS;
        return new MultiCurrencySettings(List.copyOf(allowed), def, hours);
    }

    /**
     * Check a setting before it is stored: the list names known policies and at least one, and the default is one of
     * the list.
     */
    static void validate(Map<String, Object> merged) {
        Object list = merged.get("refundPolicies");
        if (list != null) {
            if (!(list instanceof List<?> l) || l.isEmpty()) {
                throw ApiException.badRequest("multiCurrency.refundPolicies should not be empty");
            }
            for (Object p : l) {
                if (!REFUND_POLICIES.contains(p)) {
                    throw ApiException.badRequest("each value in multiCurrency.refundPolicies must be one of the"
                            + " following values: " + String.join(", ", REFUND_POLICIES));
                }
            }
        }
        Object def = merged.get("defaultRefundPolicy");
        if (def != null) {
            if (!REFUND_POLICIES.contains(def)) {
                throw ApiException.badRequest("multiCurrency.defaultRefundPolicy must be one of the following values: "
                        + String.join(", ", REFUND_POLICIES));
            }
            List<String> allowed = of(merged).refundPolicies();
            if (!allowed.contains(def)) {
                throw ApiException.badRequest("multiCurrency.defaultRefundPolicy must be one of the allowed refund"
                        + " policies: " + String.join(", ", allowed));
            }
        }
    }

    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("refundPolicies", refundPolicies);
        m.put("defaultRefundPolicy", defaultRefundPolicy);
        m.put("rateOldAfterHours", rateOldAfterHours);
        return m;
    }
}
