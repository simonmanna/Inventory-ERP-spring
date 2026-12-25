package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.inventoryerp.decision.application.PricingModel.Assumptions;
import com.inventoryerp.decision.application.PricingModel.CrossEffect;
import com.inventoryerp.decision.application.PricingModel.Inputs;
import com.inventoryerp.decision.application.PricingModel.Item;
import com.inventoryerp.decision.application.PricingModel.PricePoint;
import com.inventoryerp.decision.application.PricingModel.ProductFacts;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Golden cases of the pricing simulator (DC-PRC), worked out by hand. Product A over three months: 300 units, list
 * 10, discount 10 % (gross 3,000, revenue 2,700), 5 % of units returned, unit cost 6, VAT 18 %; fees 2 % of net sales.
 * Per month: 100 units, 95 kept, net sales 855, fees 17.10, cost 570, contribution 267.90.
 */
class PricingEngineTest {

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    static ProductFacts a() {
        return new ProductFacts("A", "A1", "Product A", null, d("300"), d("2700"), d("300"), d("486"), d("1800"),
                d("15"), d("135"), d("10"), d("6"), true, List.of());
    }

    static ProductFacts b() {
        return new ProductFacts("B", "B1", "Product B", null, d("100"), d("500"), d("0"), d("0"), d("300"), d("0"),
                d("0"), d("5"), d("3"), true, List.of());
    }

    static ProductFacts unsold() {
        return new ProductFacts("N", "N1", "New product", null, d("0"), d("0"), d("0"), d("0"), d("0"), d("0"),
                d("0"), d("20"), d("12"), false, List.of());
    }

    static Inputs inputs() {
        return new Inputs("UGX", "2026-09-01", "2026-11-30", 3, d("2"), List.of(a(), b(), unsold()));
    }

    static Item price(String product, String newPrice, String elasticity, String target) {
        return new Item(product, newPrice == null ? null : d(newPrice), null, null, null, null, null,
                elasticity == null ? null : d(elasticity), null, null, target == null ? null : d(target));
    }

    static Assumptions of(Item... items) {
        return new Assumptions(3, null, null, null, List.of(items), null);
    }

    @Test
    @DisplayName("DC-PRC-2: today's unit economics from the sales of the window")
    void current() {
        PricingEngine.ItemResult r = PricingEngine.run(inputs(), of(price("A", null, null, null))).items().getFirst();
        PricingEngine.Economics c = r.current();
        assertThat(c.listPrice()).isEqualByComparingTo("10.00");
        assertThat(c.discountPct()).isEqualByComparingTo("10.00");
        assertThat(c.pricePaid()).isEqualByComparingTo("9.00");
        assertThat(c.priceWithTax()).isEqualByComparingTo("10.62");
        assertThat(c.returnRatePct()).isEqualByComparingTo("5.00");
        assertThat(c.unitsSold()).isEqualByComparingTo("100");
        assertThat(c.unitsKept()).isEqualByComparingTo("95");
        assertThat(c.netSales()).isEqualByComparingTo("855.00");
        assertThat(c.fees()).isEqualByComparingTo("17.10");
        assertThat(c.cost()).isEqualByComparingTo("570.00");
        assertThat(c.contribution()).isEqualByComparingTo("267.90");
        assertThat(c.marginPct()).isEqualByComparingTo("31.3");
        assertThat(c.tax()).isEqualByComparingTo("153.90");
        assertThat(c.contributionPerUnit()).isEqualByComparingTo("2.82");
        assertThat(r.scenario().contribution()).isEqualByComparingTo("267.90");
        assertThat(r.flags()).containsExactly("VOLUME_HELD");
    }

    @Test
    @DisplayName("DC-PRC-3: new price 11 with volume held; minimum price, price for 40 %, maximum discount for 40 %")
    void thresholds() {
        PricingEngine.ItemResult r = PricingEngine.run(inputs(), of(price("A", "11", null, "40"))).items().getFirst();
        assertThat(r.scenario().netSales()).isEqualByComparingTo("940.50");
        assertThat(r.scenario().fees()).isEqualByComparingTo("18.81");
        assertThat(r.scenario().contribution()).isEqualByComparingTo("351.69");
        assertThat(r.contributionChange()).isEqualByComparingTo("83.79");
        // cost per unit sold 5.70 ÷ (0.9 × 0.95 × 0.98) = 6.80
        assertThat(r.thresholds().minimumPrice()).isEqualByComparingTo("6.80");
        // net sales per unit sold 5.70 ÷ (1 − 0.02 − 0.40) = 9.8276; ÷ (0.9 × 0.95) = 11.49
        assertThat(r.thresholds().priceForTarget()).isEqualByComparingTo("11.49");
        // 1 − 9.8276 ÷ (11 × 0.95) = 5.96 %
        assertThat(r.thresholds().maxDiscountPctForTarget()).isEqualByComparingTo("5.96");
        assertThat(r.thresholds().bestDiscountPct()).isNull();
    }

    @Test
    @DisplayName("DC-PRC-4: with an elasticity the volume follows the price paid; best discount found by scan")
    void elasticity() {
        PricingEngine.ItemResult r = PricingEngine.run(inputs(), of(price("A", "11", "-1.5", null))).items()
                .getFirst();
        assertThat(r.volumeFactor()).isEqualByComparingTo("0.866784"); // 1.1^-1.5
        assertThat(r.scenario().contribution().doubleValue()).isCloseTo(304.84, within(0.01));
        // thin margin: every discount loses more margin than it wins volume
        assertThat(r.thresholds().bestDiscountPct()).isEqualByComparingTo("0.00");

        PricingEngine.ItemResult elastic = PricingEngine.run(inputs(), of(price("A", "11", "-4", null))).items()
                .getFirst();
        // optimum where 11 × (1 − d) = 8.163: d ≈ 25.8 %, on the 0.5-point grid
        assertThat(elastic.thresholds().bestDiscountPct().doubleValue()).isBetween(25.0, 26.5);
    }

    @Test
    @DisplayName("DC-PRC-4: a cross effect moves the other product's volume; unsold products use list and cost price")
    void crossAndUnsold() {
        Assumptions a = new Assumptions(3, null, null, null, List.of(price("A", "11", null, null),
                price("B", null, null, null), price("N", "18", null, null)),
                List.of(new CrossEffect("A", "B", d("0.5"))));
        PricingEngine.Result r = PricingEngine.run(inputs(), a);
        assertThat(r.items().get(1).volumeFactor()).isEqualByComparingTo("1.048809"); // 1.1^0.5
        PricingEngine.ItemResult n = r.items().get(2);
        assertThat(n.current().listPrice()).isEqualByComparingTo("20.00");
        assertThat(n.current().unitsSold()).isEqualByComparingTo("0");
        assertThat(n.flags()).contains("NO_SALES", "ESTIMATED_COST", "VOLUME_HELD");
        assertThat(n.thresholds().minimumPrice()).isEqualByComparingTo("12.24"); // 12 ÷ 0.98
        assertThat(r.warnings()).contains("CROSS_EFFECTS_ENTERED");
        assertThat(r.totals().currentNetSales()).isEqualByComparingTo("1021.67"); // 855 + 166.67
    }

    @Test
    @DisplayName("DC-PRC-3: below minimum price, unreachable target and above competitor are flagged")
    void flags() {
        Item low = new Item("A", d("6"), null, null, null, null, null, null, null, d("5.5"), d("99"));
        PricingEngine.ItemResult r = PricingEngine.run(inputs(), of(low)).items().getFirst();
        assertThat(r.flags()).contains("BELOW_MINIMUM_PRICE", "TARGET_NOT_REACHABLE", "ABOVE_COMPETITOR");
        assertThat(r.vsCompetitorPct()).isEqualByComparingTo("9.1");
    }

    @Test
    @DisplayName("DC-PRC-1: assumptions the simulator cannot price are refused")
    void validation() {
        assertThatThrownBy(() -> PricingEngine.run(inputs(), of(new Item("A", d("11"), d("5"), null, null, null, null,
                null, null, null, null)))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PricingEngine.run(inputs(), of(price("A", null, null, null),
                price("A", null, null, null)))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PricingEngine.run(inputs(), of(price("Z", null, null, null))))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PricingEngine.run(inputs(), new Assumptions(3, null, null, null, List.of(), null)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PricingEngine.run(inputs(), of(new Item("A", null, null, d("100"), null, null, null,
                null, null, null, null)))).isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("DC-PRC-5: elasticity is offered only when the fit holds; reasons otherwise")
    void estimator() {
        List<PricePoint> good = new ArrayList<>();
        double[] prices = {8, 9, 10, 11, 12, 9.5, 10.5, 11.5, 8.5, 12.5};
        for (int i = 0; i < prices.length; i++) {
            double q = 1000 * Math.pow(prices[i], -1.8);
            good.add(new PricePoint("2026-" + String.format("%02d", i + 1), BigDecimal.valueOf(q),
                    BigDecimal.valueOf(prices[i])));
        }
        ElasticityEstimator.Estimate e = ElasticityEstimator.estimate(good);
        assertThat(e.accepted()).isTrue();
        assertThat(e.elasticity().doubleValue()).isCloseTo(-1.8, within(0.001));
        assertThat(e.r2().doubleValue()).isCloseTo(1.0, within(0.001));

        assertThat(ElasticityEstimator.estimate(good.subList(0, 5)).reason()).isEqualTo("TOO_FEW_MONTHS");
        List<PricePoint> stable = good.stream().map(p -> new PricePoint(p.month(), p.qty(), d("10"))).toList();
        assertThat(ElasticityEstimator.estimate(stable).reason()).isEqualTo("PRICE_TOO_STABLE");
        List<PricePoint> rising = good.stream().map(p -> new PricePoint(p.month(), p.price(), p.price())).toList();
        assertThat(ElasticityEstimator.estimate(rising).reason()).isEqualTo("NOT_NEGATIVE");
        assertThat(ElasticityEstimator.estimate(List.of()).accepted()).isFalse();
    }
}
