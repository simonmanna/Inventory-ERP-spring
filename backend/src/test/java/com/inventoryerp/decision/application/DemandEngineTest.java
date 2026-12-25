package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.decision.application.DemandEngine.Input;
import com.inventoryerp.decision.application.DemandEngine.Result;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-DEM-1..5 hand-worked cases. No Spring. */
class DemandEngineTest {

    static final LocalDate AS_OF = LocalDate.of(2026, 12, 22);

    static BigDecimal d(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    static Result run(String onHand, String reserved, String units90, String units180, String min, String max,
            String reorderQty, Integer lead) {
        return DemandEngine.run(new Input("p", d(onHand), d(reserved), d(units90), d(units180), d(min), d(max),
                d(reorderQty), lead, AS_OF));
    }

    @Test
    @DisplayName("No rule, enough stock: 180 units in 90 days → 2 a day; 90 available last 45 days; ok")
    void enoughStock() {
        Result r = run("100", "10", "180", "300", null, null, null, null);
        assertThat(r.dailyVelocity()).isEqualByComparingTo("2");
        assertThat(r.available()).isEqualByComparingTo("90");
        assertThat(r.coverDays()).isEqualByComparingTo("45.0");
        assertThat(r.stockOutDate()).isEqualTo(AS_OF.plusDays(45));
        assertThat(r.leadTimeDays()).isEqualTo(14);
        assertThat(r.reorderPoint()).isEqualByComparingTo("42"); // 2 × (14 + 7)
        assertThat(r.suggestedQty()).isEqualByComparingTo("0");
        assertThat(r.status()).isEqualTo("ok");
    }

    @Test
    @DisplayName("No rule, 10 days left inside a 14-day lead time: stock-out risk, order up to 2 × (14 + 30)")
    void stockoutRisk() {
        Result r = run("20", "0", "180", "300", null, null, null, null);
        assertThat(r.coverDays()).isEqualByComparingTo("10.0");
        assertThat(r.stockOutDate()).isEqualTo(AS_OF.plusDays(10));
        assertThat(r.suggestedQty()).isEqualByComparingTo("68"); // 88 − 20
        assertThat(r.status()).isEqualTo("stockout_risk");
    }

    @Test
    @DisplayName("Nothing left: stock-out today, suggestion rounded up to whole units")
    void outToday() {
        Result r = run("0", "0", "45", "45", null, null, null, null);
        assertThat(r.dailyVelocity()).isEqualByComparingTo("0.5");
        assertThat(r.stockOutDate()).isEqualTo(AS_OF);
        assertThat(r.suggestedQty()).isEqualByComparingTo("22"); // 0.5 × 44
        assertThat(r.status()).isEqualTo("stockout_risk");
    }

    @Test
    @DisplayName("Replenishment rule: the inventory module's own suggestion (max − available) and its lead time")
    void rule() {
        Result r = run("40", "0", "90", "180", "50", "120", null, 5);
        assertThat(r.hasRule()).isTrue();
        assertThat(r.leadTimeDays()).isEqualTo(5);
        assertThat(r.reorderPoint()).isEqualByComparingTo("50");
        assertThat(r.suggestedQty()).isEqualByComparingTo("80");
        assertThat(r.status()).isEqualTo("reorder");
    }

    @Test
    @DisplayName("Dead: stock and no sale in 180 days")
    void dead() {
        Result r = run("30", "0", "0", "0", null, null, null, null);
        assertThat(r.coverDays()).isNull();
        assertThat(r.stockOutDate()).isNull();
        assertThat(r.status()).isEqualTo("dead");
    }

    @Test
    @DisplayName("Overstock above the rule's maximum; slow when cover is over 180 days")
    void overstockAndSlow() {
        assertThat(run("50", "0", "9", "9", "5", "20", null, 3).status()).isEqualTo("overstock");
        Result slow = run("200", "0", "90", "120", null, null, null, null);
        assertThat(slow.coverDays()).isEqualByComparingTo("200.0");
        assertThat(slow.status()).isEqualTo("slow");
        assertThat(run("400", "0", "90", "120", null, null, null, null).status()).isEqualTo("overstock");
    }
}
