package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-ACT-3/4 and DC-DEC-6 by hand. No Spring. */
class DcActionRulesTest {

    static DcInsightService.Insight insight(String rule, String severity, String impact) {
        return new DcInsightService.Insight(null, "leakage", rule, severity, "finance", "product", "p1", "Tea", null,
                null, null, impact == null ? null : new BigDecimal(impact), Map.of());
    }

    @Test
    @DisplayName("Impact: 3-month leak scaled to the horizon; one-off taken once; overdue customer once; none → null")
    void impact() {
        DcActionService.Rule margin = DcActionService.RULES.get("LOW_MARGIN_PRODUCT"); // horizon 6, window 3
        assertThat(DcActionService.impact(margin, insight("LOW_MARGIN_PRODUCT", "warning", "900")))
                .isEqualByComparingTo("1800.00");
        DcActionService.Rule cash = DcActionService.RULES.get("CASH_BELOW_MINIMUM");
        assertThat(DcActionService.impact(cash, insight("CASH_BELOW_MINIMUM", "critical", "6000")))
                .isEqualByComparingTo("6000.00");
        DcActionService.Rule cust = DcActionService.RULES.get("UNPROFITABLE_CUSTOMER"); // horizon 6, window 12
        assertThat(DcActionService.impact(cust, insight("UNPROFITABLE_CUSTOMER", "warning", "-1200")))
                .isEqualByComparingTo("600.00");
        assertThat(DcActionService.impact(cust, insight("UNPROFITABLE_CUSTOMER", "critical", "5000")))
                .isEqualByComparingTo("5000.00");
        assertThat(DcActionService.impact(DcActionService.RULES.get("STOCKOUT_RISK"), insight("STOCKOUT_RISK",
                "critical", null))).isNull();
    }

    @Test
    @DisplayName("Rank = urgency × confidence + 10 × log10(1 + impact)")
    void rank() {
        assertThat(DcActionService.rank("critical", "high", new BigDecimal("6000"))).isEqualByComparingTo("137.7822");
        assertThat(DcActionService.rank("warning", "medium", new BigDecimal("999"))).isEqualByComparingTo("65.0000");
        assertThat(DcActionService.rank("info", "low", null)).isEqualByComparingTo("4.0000");
    }

    @Test
    @DisplayName("Decision totals: lifts only over months with both figures")
    void totals() {
        List<DcDecisionService.Metric> m = List.of(
                new DcDecisionService.Metric("net_profit", "2026-01", new BigDecimal("2400"), new BigDecimal("2000"),
                        "s", new BigDecimal("2300"), true, new BigDecimal("-100"), new BigDecimal("300")),
                new DcDecisionService.Metric("net_profit", "2026-02", new BigDecimal("2400"), null, null, null, false,
                        null, null));
        DcDecisionService.Totals t = DcDecisionService.totals(m).getFirst();
        assertThat(t.expected()).isEqualByComparingTo("4800");
        assertThat(t.baseline()).isEqualByComparingTo("2000");
        assertThat(t.actual()).isEqualByComparingTo("2300");
        assertThat(t.monthsWithActual()).isEqualTo(1);
        assertThat(t.expectedLift()).isEqualByComparingTo("400");
        assertThat(t.actualLift()).isEqualByComparingTo("300");
    }
}
