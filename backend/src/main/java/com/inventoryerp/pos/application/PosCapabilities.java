package com.inventoryerp.pos.application;

import com.inventoryerp.shared.web.ApiException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR-S098 / C4 — what a POS mode can do. Each mode resolves to a capability profile; an organisation may override single
 * capabilities ({@code pos} module config {@code capabilities}). Services and screens read capabilities, never the mode
 * name (guarded by {@code PosModeGuardTest}). Defaults keep today's behaviour for the existing modes (C5): only the
 * new {@code restaurant} mode holds the kitchen on save.
 */
public final class PosCapabilities {

    public static final List<String> MODES = List.of("cafe", "retail", "rental", "restaurant", "takeaway", "bar",
            "erp", "hotel");

    /**
     * tables · courses · KDS · auto-fire on save · hold/recall · split by seat · blind close · service charge (ADR-S099:
     * the charge is taken only where this is on <em>and</em> the organisation's {@code serviceCharge} setting is enabled)
     * · tips (ADR-S100: a tip may be taken with a payment and paid out from the drawer) · price override (R-series:
     * a cashier may re-price a line with a reason, manager-approved without {@code pos:price_override}) · pricelists
     * (R-series: the customer's sales pricelist prices POS lines) · blind sales (a blind close hides the sales totals of
     * the open shift too: with the float they tell the cash of a shift that took only cash; no effect without blind close).
     */
    public static final List<String> KEYS = List.of("tables", "courses", "kds", "autoFireOnSave", "holdRecall",
            "splitBySeat", "blindClose", "serviceCharge", "tips", "priceOverride", "pricelists", "blindSales");

    private static final Map<String, boolean[]> PROFILES = Map.of(
            // tables courses kds autoFire hold seat blind service tips priceOverride pricelists blindSales
            "cafe", new boolean[] {true, false, true, true, true, false, false, false, false, false, false, true},
            "restaurant", new boolean[] {true, true, true, false, true, true, false, true, true, false, false, true},
            "takeaway", new boolean[] {false, false, true, true, true, false, false, false, false, false, false, true},
            "bar", new boolean[] {true, false, true, true, true, false, false, false, false, false, false, true},
            // R-series (2026-12-01): a counter shop closes blind and may re-price lines / use customer pricelists.
            "retail", new boolean[] {false, false, false, true, true, false, true, false, false, true, true, true},
            "rental", new boolean[] {false, false, false, true, false, false, false, false, false, false, false, true},
            // 2026-12-26: the back office without a till, for a company that sells products; as retail if one is opened anyway.
            "erp", new boolean[] {false, false, false, true, true, false, true, false, false, true, true, true},
            // 2026-12-26: a hotel's restaurant and bar work as the restaurant mode.
            "hotel", new boolean[] {true, true, true, false, true, true, false, true, true, false, false, true});

    private PosCapabilities() {}

    /** The profile for {@code mode} (unknown → cafe) with {@code overrides} applied; {@code blind} = legacy setting. */
    public static Map<String, Boolean> resolve(Object mode, Map<String, Object> overrides, boolean legacyBlindClose) {
        boolean[] p = PROFILES.getOrDefault(mode == null ? "cafe" : mode.toString(), PROFILES.get("cafe"));
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (int i = 0; i < KEYS.size(); i++) {
            out.put(KEYS.get(i), p[i]);
        }
        if (legacyBlindClose) {
            out.put("blindClose", true);
        }
        if (overrides != null) {
            overrides.forEach((k, v) -> {
                if (out.containsKey(k) && v instanceof Boolean b) {
                    out.put(k, b);
                }
            });
        }
        return out;
    }

    /**
     * A counter shop: every till sells for itself, and there is no floor of open orders its tills share. As the web's
     * {@code terminalShell}, the one place that reads this from the mode.
     */
    public static boolean counterShop(Object mode) {
        return "retail".equals(mode) || "erp".equals(mode);
    }

    /** Refuse unknown capability keys or non-boolean values (a typo would silently change nothing). */
    public static void validate(Map<?, ?> overrides) {
        if (overrides == null) {
            return;
        }
        for (Map.Entry<?, ?> e : overrides.entrySet()) {
            if (!KEYS.contains(String.valueOf(e.getKey()))) {
                throw ApiException.badRequest("Unknown POS capability: " + e.getKey());
            }
            if (!(e.getValue() instanceof Boolean)) {
                throw ApiException.badRequest("POS capability " + e.getKey() + " must be true or false");
            }
        }
    }
}
