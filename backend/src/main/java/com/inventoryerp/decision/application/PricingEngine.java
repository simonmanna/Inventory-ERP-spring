package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.PricingModel.Assumptions;
import com.inventoryerp.decision.application.PricingModel.CrossEffect;
import com.inventoryerp.decision.application.PricingModel.Inputs;
import com.inventoryerp.decision.application.PricingModel.Item;
import com.inventoryerp.decision.application.PricingModel.ProductFacts;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The pricing and profitability simulator (DC-PRC, ADR-S107 DC-1). Pure, like {@link ScenarioEngine}.
 *
 * <p>Per product and average month, with list price P, discount d, return rate r (share of units sold that come
 * back and are refunded), fee rate f (of net sales), unit cost c, tax rate t and units sold Q:
 * <pre>
 *   net sales     S = P × (1 − d) × Q × (1 − r)          (revenue, without tax)
 *   fees            = f × S
 *   cost            = c × Q × (1 − r)   when returns are restocked, else c × Q
 *   contribution    = S − fees − cost;  margin = contribution ÷ S
 *   tax             = t × S             (collected for the state, never revenue)
 * </pre>
 * Thresholds at the new discount, returns and fee: minimum profitable price (contribution 0), price for the target
 * margin, maximum discount that keeps the target margin at the new price; with an elasticity, the discount that
 * earns the most contribution (0–50 % in steps of 0.5 points).
 */
public final class PricingEngine {

    public static final String NAME = "pricing";
    public static final String VERSION = "pricing-1";

    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal MAX_DISCOUNT = new BigDecimal("0.5");
    private static final BigDecimal DISCOUNT_STEP = new BigDecimal("0.005");

    private PricingEngine() {}

    /** Unit economics of one side (today or the scenario), per average month. */
    public record Economics(BigDecimal listPrice, BigDecimal discountPct, BigDecimal pricePaid,
            BigDecimal priceWithTax, BigDecimal returnRatePct, BigDecimal feePct, BigDecimal unitCost,
            BigDecimal unitsSold, BigDecimal unitsKept, BigDecimal netSales, BigDecimal fees, BigDecimal cost,
            BigDecimal contribution, BigDecimal marginPct, BigDecimal tax, BigDecimal contributionPerUnit) {}

    public record Thresholds(BigDecimal minimumPrice, BigDecimal targetMarginPct, BigDecimal priceForTarget,
            BigDecimal maxDiscountPctForTarget, BigDecimal bestDiscountPct, BigDecimal bestDiscountContribution,
            BigDecimal bestDiscountUnits) {}

    public record ItemResult(String productId, String code, String name, Economics current, Economics scenario,
            BigDecimal contributionChange, BigDecimal elasticity, String elasticitySource, BigDecimal volumeFactor,
            BigDecimal competitorPrice, BigDecimal vsCompetitorPct, Thresholds thresholds, List<String> flags) {}

    public record Totals(BigDecimal currentNetSales, BigDecimal scenarioNetSales, BigDecimal currentContribution,
            BigDecimal scenarioContribution, BigDecimal contributionChange, BigDecimal currentMarginPct,
            BigDecimal scenarioMarginPct, BigDecimal currentTax, BigDecimal scenarioTax, BigDecimal currentUnits,
            BigDecimal scenarioUnits) {}

    public record Result(String kind, String engine, String engineVersion, String currency, String from, String to,
            int months, boolean returnsRestocked, List<ItemResult> items, Totals totals, List<String> warnings) {}

    public static Result run(Inputs in, Assumptions a) {
        PricingModel.validate(a);
        Map<String, ProductFacts> facts = new LinkedHashMap<>();
        in.products().forEach(p -> facts.put(p.productId(), p));
        BigDecimal months = BigDecimal.valueOf(Math.max(1, in.months()));
        boolean restocked = a.restocked();
        BigDecimal defaultFee = rate(a.feePct() != null ? a.feePct() : in.defaultFeePct());

        Map<String, Side> now = new LinkedHashMap<>();
        Map<String, Side> next = new LinkedHashMap<>();
        Map<String, BigDecimal> volume = new LinkedHashMap<>();
        for (Item i : a.itemsOrEmpty()) {
            ProductFacts p = facts.get(i.productId());
            if (p == null) {
                throw ApiException.badRequest("Product " + i.productId() + " is not in the pricing inputs");
            }
            Side c = current(p, months, defaultFee);
            now.put(p.productId(), c);
            BigDecimal price = i.newPrice() != null ? i.newPrice()
                    : i.pricePct() != null ? c.price.multiply(BigDecimal.ONE.add(i.pricePct().divide(HUNDRED, MC)), MC)
                    : c.price;
            BigDecimal disc = i.discountPct() != null ? rate(i.discountPct()) : c.discount;
            BigDecimal ret = i.returnRatePct() != null ? rate(i.returnRatePct()) : c.returns;
            BigDecimal fee = i.feePct() != null ? rate(i.feePct()) : defaultFee;
            BigDecimal cost = i.unitCostPct() == null ? c.cost
                    : c.cost.multiply(BigDecimal.ONE.add(i.unitCostPct().divide(HUNDRED, MC)), MC);
            Side s = new Side(price, disc, ret, fee, cost, c.tax, c.units);
            next.put(p.productId(), s);
            BigDecimal factor = BigDecimal.ONE;
            if (i.elasticity() != null && c.paid().signum() > 0) {
                factor = ScenarioEngine.pow(s.paid().divide(c.paid(), MC), i.elasticity());
            }
            volume.put(p.productId(), factor);
        }
        for (CrossEffect x : a.crossOrEmpty()) {
            Side c = now.get(x.fromProductId());
            Side s = next.get(x.fromProductId());
            if (c.paid().signum() > 0) {
                volume.merge(x.toProductId(), ScenarioEngine.pow(s.paid().divide(c.paid(), MC), x.elasticity()),
                        (u, v) -> u.multiply(v, MC));
            }
        }

        List<ItemResult> items = new ArrayList<>();
        BigDecimal[] t = new BigDecimal[10];
        java.util.Arrays.fill(t, BigDecimal.ZERO);
        List<String> warnings = new ArrayList<>();
        for (Item i : a.itemsOrEmpty()) {
            ProductFacts p = facts.get(i.productId());
            Side c = now.get(p.productId());
            Side s0 = next.get(p.productId());
            BigDecimal factor = volume.get(p.productId());
            Side s = new Side(s0.price, s0.discount, s0.returns, s0.fee, s0.cost, s0.tax, c.units.multiply(factor, MC));
            Economics ec = econ(c, restocked);
            Economics es = econ(s, restocked);
            BigDecimal target = i.targetMarginPct() != null ? i.targetMarginPct() : a.targetMarginPct();
            Thresholds th = thresholds(s, c, restocked, target == null ? null : rate(target), i.elasticity());
            List<String> flags = new ArrayList<>();
            if (p.soldQty().signum() <= 0) {
                flags.add("NO_SALES");
            }
            if (!p.actualCost()) {
                flags.add("ESTIMATED_COST");
            }
            if (i.elasticity() == null) {
                flags.add("VOLUME_HELD");
            }
            if (th.minimumPrice() != null && s.price.compareTo(th.minimumPrice()) < 0) {
                flags.add("BELOW_MINIMUM_PRICE");
            }
            if (target != null && th.priceForTarget() == null) {
                flags.add("TARGET_NOT_REACHABLE");
            }
            BigDecimal vsComp = null;
            if (i.competitorPrice() != null) {
                vsComp = s.price.subtract(i.competitorPrice()).multiply(HUNDRED)
                        .divide(i.competitorPrice(), 1, RoundingMode.HALF_UP);
                if (vsComp.signum() > 0) {
                    flags.add("ABOVE_COMPETITOR");
                }
            }
            items.add(new ItemResult(p.productId(), p.code(), p.name(), ec, es,
                    es.contribution().subtract(ec.contribution()), i.elasticity(),
                    i.elasticity() == null ? null : i.elasticitySource() == null ? "entered" : i.elasticitySource(),
                    factor.setScale(6, RoundingMode.HALF_UP), i.competitorPrice(), vsComp, th, flags));
            BigDecimal[] add = {ec.netSales(), es.netSales(), ec.contribution(), es.contribution(), ec.tax(), es.tax(),
                ec.unitsSold(), es.unitsSold()};
            for (int k = 0; k < add.length; k++) {
                t[k] = t[k].add(add[k]);
            }
        }
        if (!a.crossOrEmpty().isEmpty()) {
            warnings.add("CROSS_EFFECTS_ENTERED");
        }
        Totals totals = new Totals(m(t[0]), m(t[1]), m(t[2]), m(t[3]), m(t[3].subtract(t[2])), pct(t[2], t[0]),
                pct(t[3], t[1]), m(t[4]), m(t[5]), q(t[6]), q(t[7]));
        return new Result("simulated", NAME, VERSION, in.currency(), in.from(), in.to(), in.months(), restocked, items,
                totals, warnings);
    }

    /** One side of a product: rates as fractions, amounts per unit, units per month. */
    record Side(BigDecimal price, BigDecimal discount, BigDecimal returns, BigDecimal fee, BigDecimal cost,
            BigDecimal tax, BigDecimal units) {

        BigDecimal paid() {
            return price.multiply(BigDecimal.ONE.subtract(discount), MC);
        }
    }

    /** DC-PRC-2: today's figures of a product from its sales in the window. */
    static Side current(ProductFacts p, BigDecimal months, BigDecimal fee) {
        BigDecimal sold = p.soldQty();
        if (sold.signum() <= 0) {
            BigDecimal list = p.listPrice() == null ? BigDecimal.ZERO : p.listPrice();
            BigDecimal cost = p.costPrice() == null ? BigDecimal.ZERO : p.costPrice();
            return new Side(list, BigDecimal.ZERO, BigDecimal.ZERO, fee, cost, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        BigDecimal gross = p.revenue().add(p.discount());
        BigDecimal price = gross.divide(sold, MC);
        BigDecimal disc = gross.signum() == 0 ? BigDecimal.ZERO : p.discount().divide(gross, MC);
        BigDecimal ret = p.returnQty().divide(sold, MC).max(BigDecimal.ZERO).min(new BigDecimal("0.99"));
        BigDecimal cost = p.cost().divide(sold, MC);
        BigDecimal tax = p.revenue().signum() == 0 ? BigDecimal.ZERO : p.tax().divide(p.revenue(), MC);
        return new Side(price, disc, ret, fee, cost, tax, sold.divide(months, MC));
    }

    static Economics econ(Side s, boolean restocked) {
        BigDecimal kept = BigDecimal.ONE.subtract(s.returns);
        BigDecimal paid = s.paid();
        BigDecimal unitsKept = s.units.multiply(kept, MC);
        BigDecimal net = paid.multiply(unitsKept, MC);
        BigDecimal fees = net.multiply(s.fee, MC);
        BigDecimal cost = s.cost.multiply(restocked ? unitsKept : s.units, MC);
        BigDecimal contribution = net.subtract(fees).subtract(cost);
        BigDecimal perUnit = unitsKept.signum() == 0 ? null : m(contribution.divide(unitsKept, MC));
        return new Economics(m(s.price), pctOf(s.discount), m(paid), m(paid.multiply(BigDecimal.ONE.add(s.tax), MC)),
                pctOf(s.returns), pctOf(s.fee), m(s.cost), q(s.units), q(unitsKept), m(net), m(fees), m(cost),
                m(contribution), pct(contribution, net), m(net.multiply(s.tax, MC)), perUnit);
    }

    /** DC-PRC-3: price and discount thresholds at the scenario's discount, returns, fee and cost. */
    static Thresholds thresholds(Side s, Side current, boolean restocked, BigDecimal target, BigDecimal elasticity) {
        BigDecimal kept = BigDecimal.ONE.subtract(s.returns);
        BigDecimal costPerSold = s.cost.multiply(restocked ? kept : BigDecimal.ONE, MC);
        BigDecimal perPrice = BigDecimal.ONE.subtract(s.discount).multiply(kept, MC);
        BigDecimal min = null;
        BigDecimal denom = perPrice.multiply(BigDecimal.ONE.subtract(s.fee), MC);
        if (denom.signum() > 0) {
            min = m(costPerSold.divide(denom, MC));
        }
        BigDecimal forTarget = null;
        BigDecimal maxDisc = null;
        if (target != null) {
            BigDecimal room = BigDecimal.ONE.subtract(s.fee).subtract(target);
            if (room.signum() > 0 && perPrice.signum() > 0) {
                BigDecimal salesPerUnit = costPerSold.divide(room, MC);
                forTarget = m(salesPerUnit.divide(perPrice, MC));
                if (s.price.signum() > 0 && kept.signum() > 0) {
                    BigDecimal d = BigDecimal.ONE.subtract(salesPerUnit.divide(s.price.multiply(kept, MC), MC));
                    maxDisc = d.signum() < 0 ? null : pctOf(d.min(BigDecimal.ONE));
                }
            }
        }
        BigDecimal bestD = null;
        BigDecimal bestC = null;
        BigDecimal bestU = null;
        if (elasticity != null && current.paid().signum() > 0 && current.units.signum() > 0) {
            for (BigDecimal d = BigDecimal.ZERO; d.compareTo(MAX_DISCOUNT) <= 0; d = d.add(DISCOUNT_STEP)) {
                Side x = new Side(s.price, d, s.returns, s.fee, s.cost, s.tax, BigDecimal.ONE);
                BigDecimal units = current.units.multiply(ScenarioEngine.pow(x.paid().divide(current.paid(), MC),
                        elasticity), MC);
                Economics e = econ(new Side(s.price, d, s.returns, s.fee, s.cost, s.tax, units), restocked);
                if (bestC == null || e.contribution().compareTo(bestC) > 0) {
                    bestC = e.contribution();
                    bestD = pctOf(d);
                    bestU = q(units);
                }
            }
        }
        return new Thresholds(min, target == null ? null : pctOf(target), forTarget, maxDisc, bestD, bestC, bestU);
    }

    private static BigDecimal rate(BigDecimal pct) {
        return pct == null ? BigDecimal.ZERO : pct.divide(HUNDRED, MC);
    }

    private static BigDecimal pctOf(BigDecimal fraction) {
        return fraction.multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal pct(BigDecimal part, BigDecimal whole) {
        return whole.signum() == 0 ? null : part.multiply(HUNDRED).divide(whole, 1, RoundingMode.HALF_UP);
    }

    static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal q(BigDecimal v) {
        return v.setScale(3, RoundingMode.HALF_UP);
    }
}
