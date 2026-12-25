package com.inventoryerp.decision.application;

import com.inventoryerp.inventory.application.ReplenishmentCalculator;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;

/**
 * DC-4 demand per product (ADR-S107, DC-DEM-1..6): pure, BigDecimal, no Spring.
 *
 * <ul>
 *   <li>velocity = units sold less returned over the last {@link #WINDOW_DAYS} days ÷ {@link #WINDOW_DAYS} (never
 *       below zero), 6 decimals HALF_UP;
 *   <li>available = on hand − reserved; cover days = available ÷ velocity (1 decimal); stock-out date = as-of +
 *       ⌊cover⌋ (as-of itself when nothing is available);
 *   <li>with replenishment rules: reorder point = the rules' minimum, suggestion = {@link ReplenishmentCalculator}
 *       (the inventory module's own rule) on the summed rules; lead time = the longest rule lead time;
 *   <li>without rules: lead time {@link #DEFAULT_LEAD_DAYS}; reorder point = velocity × (lead time +
 *       {@link #SAFETY_DAYS}); at or below it, order up to velocity × (lead time + {@link #REVIEW_DAYS}), whole units
 *       rounded up;
 *   <li>status, first that applies: stock-out risk (selling and cover shorter than the lead time), reorder
 *       (suggestion above zero), dead (stock but no sale in {@link #DEAD_DAYS} days), overstock (above the rules'
 *       maximum, or cover over {@link #OVERSTOCK_DAYS} days), slow (cover over {@link #SLOW_DAYS} days), ok.
 * </ul>
 */
public final class DemandEngine {

    public static final String VERSION = "demand-1";
    public static final int WINDOW_DAYS = 90;
    public static final int DEFAULT_LEAD_DAYS = 14;
    public static final int SAFETY_DAYS = 7;
    public static final int REVIEW_DAYS = 30;
    public static final int DEAD_DAYS = 180;
    public static final int SLOW_DAYS = 180;
    public static final int OVERSTOCK_DAYS = 365;

    /**
     * One product. {@code ruleMin} null = no active replenishment rule; {@code ruleMax}/{@code ruleReorderQty} null
     * when any of the rules leaves them empty. {@code unitsDead} = units sold less returned in the last
     * {@link #DEAD_DAYS} days.
     */
    public record Input(String productId, BigDecimal onHand, BigDecimal reserved, BigDecimal unitsWindow,
            BigDecimal unitsDead, BigDecimal ruleMin, BigDecimal ruleMax, BigDecimal ruleReorderQty,
            Integer ruleLeadDays, LocalDate asOf) {}

    public record Result(String productId, BigDecimal available, BigDecimal dailyVelocity, BigDecimal coverDays,
            LocalDate stockOutDate, int leadTimeDays, BigDecimal reorderPoint, BigDecimal suggestedQty,
            boolean hasRule, String status) {}

    private DemandEngine() {}

    public static Result run(Input in) {
        BigDecimal available = in.onHand().subtract(nz(in.reserved()));
        BigDecimal units = in.unitsWindow().max(BigDecimal.ZERO);
        BigDecimal v = units.divide(BigDecimal.valueOf(WINDOW_DAYS), 6, RoundingMode.HALF_UP);
        boolean selling = v.signum() > 0;
        BigDecimal cover = null;
        LocalDate out = null;
        if (selling) {
            cover = available.signum() <= 0 ? BigDecimal.ZERO.setScale(1)
                    : available.divide(v, 1, RoundingMode.HALF_UP);
            out = available.signum() <= 0 ? in.asOf()
                    : in.asOf().plusDays(available.divide(v, 0, RoundingMode.FLOOR).longValue());
        }
        boolean rule = in.ruleMin() != null;
        int lead = rule ? (in.ruleLeadDays() == null ? 0 : in.ruleLeadDays()) : DEFAULT_LEAD_DAYS;
        BigDecimal rop;
        BigDecimal suggested;
        if (rule) {
            rop = in.ruleMin();
            suggested = ReplenishmentCalculator.suggest(available, in.ruleMin(), in.ruleMax(), in.ruleReorderQty());
        } else {
            rop = v.multiply(BigDecimal.valueOf(lead + SAFETY_DAYS)).setScale(6, RoundingMode.HALF_UP);
            suggested = selling && available.compareTo(rop) <= 0
                    ? v.multiply(BigDecimal.valueOf(lead + REVIEW_DAYS)).subtract(available).setScale(0,
                            RoundingMode.CEILING).max(BigDecimal.ZERO)
                    : BigDecimal.ZERO;
        }
        suggested = suggested.max(BigDecimal.ZERO);

        String status;
        if (selling && cover.compareTo(BigDecimal.valueOf(lead)) < 0) {
            status = "stockout_risk";
        } else if (suggested.signum() > 0) {
            status = "reorder";
        } else if (in.onHand().signum() > 0 && nz(in.unitsDead()).signum() <= 0) {
            status = "dead";
        } else if ((rule && in.ruleMax() != null && in.onHand().compareTo(in.ruleMax()) > 0)
                || (cover != null && cover.compareTo(BigDecimal.valueOf(OVERSTOCK_DAYS)) > 0)) {
            status = "overstock";
        } else if (cover != null && cover.compareTo(BigDecimal.valueOf(SLOW_DAYS)) > 0) {
            status = "slow";
        } else {
            status = "ok";
        }
        return new Result(in.productId(), available, v, cover, out, lead, rop, suggested, rule, status);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
