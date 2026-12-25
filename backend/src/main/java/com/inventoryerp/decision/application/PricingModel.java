package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Inputs and assumptions of a pricing scenario (DC-PRC, ADR-S107 DC-1). The inputs are the products' sales over the
 * look-back window, frozen with every run so the run can be verified later; the assumptions are what the user
 * changes. Percentages are given as percent ({@code 12.5} = 12.5 %).
 */
public final class PricingModel {

    private PricingModel() {}

    public static final int MAX_ITEMS = 100;

    /**
     * Frozen inputs of a pricing run.
     *
     * @param from first day of the look-back window
     * @param to last day of the look-back window (a complete month)
     * @param months months in the window; volumes are per month on average
     * @param defaultFeePct payment fees, commissions and other costs that move with revenue, in % of net revenue, from
     *     the baseline's {@code variable_revenue} cost accounts
     */
    public record Inputs(String currency, String from, String to, int months, BigDecimal defaultFeePct,
            List<ProductFacts> products) {}

    /**
     * One product's sales in the window, in its base unit. {@code revenue} is after line discounts, without tax;
     * returns are credit-note quantities and amounts; {@code actualCost} false when some lines fell back to the
     * product's cost price.
     */
    public record ProductFacts(String productId, String code, String name, String categoryId, BigDecimal soldQty,
            BigDecimal revenue, BigDecimal discount, BigDecimal tax, BigDecimal cost, BigDecimal returnQty,
            BigDecimal returns, BigDecimal listPrice, BigDecimal costPrice, boolean actualCost,
            List<PricePoint> history) {}

    /** One month of a product: units sold and the average price paid (after discount, without tax). */
    public record PricePoint(String month, BigDecimal qty, BigDecimal price) {}

    /**
     * @param lookbackMonths complete months of sales the current figures are taken from, 1–24 (default 12)
     * @param returnsRestocked true (default): returned goods go back into stock, so they cost nothing
     * @param feePct overrides the default fee rate for every item
     * @param targetMarginPct target contribution margin for the price and discount thresholds (default none)
     */
    public record Assumptions(Integer lookbackMonths, Boolean returnsRestocked, BigDecimal feePct,
            BigDecimal targetMarginPct, List<Item> items, List<CrossEffect> crossEffects) {

        public int lookback() {
            return lookbackMonths == null ? 12 : lookbackMonths;
        }

        public boolean restocked() {
            return returnsRestocked == null || returnsRestocked;
        }

        public List<Item> itemsOrEmpty() {
            return items == null ? List.of() : items;
        }

        public List<CrossEffect> crossOrEmpty() {
            return crossEffects == null ? List.of() : crossEffects;
        }
    }

    /**
     * What changes for one product; every field but {@code productId} is optional and absent means "as today".
     *
     * @param newPrice new list price before discount and without tax; or {@code pricePct}, not both
     * @param elasticity % change of volume per 1 % change of the price paid (normally negative); absent = volume
     *     held (DC-PRC-4)
     * @param elasticitySource {@code entered} or {@code estimated} (from {@link ElasticityEstimator}, accepted fits
     *     only)
     * @param competitorPrice shown beside the new price, never used in the arithmetic
     */
    public record Item(String productId, BigDecimal newPrice, BigDecimal pricePct, BigDecimal discountPct,
            BigDecimal returnRatePct, BigDecimal feePct, BigDecimal unitCostPct, BigDecimal elasticity,
            String elasticitySource, BigDecimal competitorPrice, BigDecimal targetMarginPct) {}

    /**
     * Cannibalization or halo, entered by the user: the volume of {@code toProductId} changes by
     * (price-paid factor of {@code fromProductId})^elasticity (positive = substitutes).
     */
    public record CrossEffect(String fromProductId, String toProductId, BigDecimal elasticity) {}

    /** DC-PRC-1: refuses assumptions the engine cannot price. */
    public static void validate(Assumptions a) {
        if (a == null) {
            throw ApiException.badRequest("pricing assumptions are required");
        }
        if (a.lookback() < 1 || a.lookback() > 24) {
            throw ApiException.badRequest("lookbackMonths must be between 1 and 24");
        }
        if (a.itemsOrEmpty().isEmpty() || a.itemsOrEmpty().size() > MAX_ITEMS) {
            throw ApiException.badRequest("A pricing scenario has between 1 and " + MAX_ITEMS + " products");
        }
        rate(a.feePct(), "feePct");
        rate(a.targetMarginPct(), "targetMarginPct");
        Set<String> seen = new HashSet<>();
        for (Item i : a.itemsOrEmpty()) {
            if (i == null || i.productId() == null || i.productId().isBlank()) {
                throw ApiException.badRequest("productId is required for every item");
            }
            if (!seen.add(i.productId())) {
                throw ApiException.badRequest("A product appears twice in the scenario");
            }
            if (i.newPrice() != null && i.pricePct() != null) {
                throw ApiException.badRequest("Give newPrice or pricePct, not both");
            }
            if (i.newPrice() != null && i.newPrice().signum() <= 0) {
                throw ApiException.badRequest("newPrice must be greater than 0");
            }
            if (i.pricePct() != null && i.pricePct().compareTo(BigDecimal.valueOf(-100)) <= 0) {
                throw ApiException.badRequest("pricePct must be above -100");
            }
            if (i.unitCostPct() != null && i.unitCostPct().compareTo(BigDecimal.valueOf(-100)) <= 0) {
                throw ApiException.badRequest("unitCostPct must be above -100");
            }
            rate(i.discountPct(), "discountPct");
            rate(i.returnRatePct(), "returnRatePct");
            rate(i.feePct(), "feePct");
            rate(i.targetMarginPct(), "targetMarginPct");
            if (i.elasticity() != null && i.elasticity().abs().compareTo(BigDecimal.TEN) > 0) {
                throw ApiException.badRequest("elasticity must be between -10 and 10");
            }
            if (i.elasticity() != null && !List.of("entered", "estimated").contains(
                    i.elasticitySource() == null ? "entered" : i.elasticitySource())) {
                throw ApiException.badRequest("elasticitySource must be entered or estimated");
            }
            if (i.competitorPrice() != null && i.competitorPrice().signum() <= 0) {
                throw ApiException.badRequest("competitorPrice must be greater than 0");
            }
        }
        for (CrossEffect c : a.crossOrEmpty()) {
            if (c == null || c.fromProductId() == null || c.toProductId() == null || c.elasticity() == null
                    || !seen.contains(c.fromProductId()) || !seen.contains(c.toProductId())
                    || c.fromProductId().equals(c.toProductId())) {
                throw ApiException.badRequest("A cross effect needs two different products of the scenario and an"
                        + " elasticity");
            }
            if (c.elasticity().abs().compareTo(BigDecimal.TEN) > 0) {
                throw ApiException.badRequest("elasticity must be between -10 and 10");
            }
        }
    }

    private static void rate(BigDecimal v, String name) {
        if (v != null && (v.signum() < 0 || v.compareTo(BigDecimal.valueOf(100)) >= 0)) {
            throw ApiException.badRequest(name + " must be at least 0 and below 100");
        }
    }
}
