package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Aging;
import com.inventoryerp.decision.application.BusinessState.Cash;
import com.inventoryerp.decision.application.BusinessState.OpenSide;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.BusinessState.Stock;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-OV rules by hand-calculated cases. */
class OverviewMathTest {

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    static Pnl np(String netRevenue, String netProfit) {
        BigDecimal z = BigDecimal.ZERO;
        return new Pnl(d(netRevenue), z, d(netRevenue), z, z, d(netRevenue), z, z, d(netProfit));
    }

    static BusinessState state(List<String> months, List<Pnl> pnls, String cash, List<AccountLine> accounts) {
        TreeMap<String, Pnl> pnl = new TreeMap<>();
        for (int i = 0; i < months.size(); i++) {
            pnl.put(months.get(i), pnls.get(i));
        }
        BigDecimal z = BigDecimal.ZERO;
        OpenSide side = new OpenSide(z, new Aging(z, z, z, z, z), 0, List.of());
        return new BusinessState(1, LocalDate.of(2026, 12, 22), "Africa/Kampala", "UGX", List.of(), months, pnl,
                new TreeMap<>(), List.of(), accounts, new Cash(d(cash), List.of()), side, side, new Stock(z));
    }

    @Test
    @DisplayName("DC-OV-2: change in % of the comparison, one decimal; null on a zero base")
    void change() {
        assertThat(OverviewService.change(d("110"), d("100"))).isEqualByComparingTo("10.0");
        assertThat(OverviewService.change(d("-50"), d("-100"))).isEqualByComparingTo("50.0");
        assertThat(OverviewService.change(d("1"), BigDecimal.ZERO)).isNull();
        assertThat(OverviewService.change(null, d("1"))).isNull();
        assertThat(OverviewService.pct(d("30"), d("120"))).isEqualByComparingTo("25.0");
        assertThat(OverviewService.pct(d("1"), BigDecimal.ZERO)).isNull();
    }

    @Test
    @DisplayName("DC-OV-4: runway = cash / average net loss of the last three complete months")
    void runway() {
        List<String> months = List.of("2026-08", "2026-09", "2026-10", "2026-11", "2026-12");
        // complete months 09, 10, 11: losses 100, 200, 300 → average 200; cash 1000 → 5.0 months
        BusinessState loss = state(months, List.of(np("0", "0"), np("0", "-100"), np("0", "-200"), np("0", "-300"),
                np("0", "999")), "1000", List.of());
        assertThat(OverviewService.runway(loss)).isEqualByComparingTo("5.0");
        BusinessState profit = state(months, List.of(np("0", "0"), np("0", "100"), np("0", "-50"), np("0", "10"),
                np("0", "0")), "1000", List.of());
        assertThat(OverviewService.runway(profit)).isNull();
        BusinessState shortHistory = state(months.subList(0, 3), List.of(np("0", "-1"), np("0", "-1"), np("0",
                "-1")), "1000", List.of());
        assertThat(OverviewService.runway(shortHistory)).isNull();
    }

    @Test
    @DisplayName("DC-OV-6: movers are the five largest absolute changes, ties by code")
    void movers() {
        List<AccountLine> lines = new ArrayList<>();
        int[][] amounts = {{100, 150}, {100, 40}, {10, 10}, {0, 70}, {80, 0}, {5, 6}, {1, 30}};
        for (int i = 0; i < amounts.length; i++) {
            lines.add(new AccountLine("a" + i, "60" + i, "Acc " + i, "operating_expense", "fixed", "indirect", false, null,
                    new TreeMap<>(Map.of("2026-10", d("" + amounts[i][0]), "2026-11", d("" + amounts[i][1])))));
        }
        BusinessState s = state(List.of("2026-10", "2026-11", "2026-12"), List.of(np("0", "0"), np("0", "0"),
                np("0", "0")), "0", lines);
        List<OverviewService.Mover> m = OverviewService.movers(s, "2026-11", "2026-10");
        // changes: 600 +50, 601 -60, 602 0 (left out), 603 +70, 604 -80, 605 +1, 606 +29
        assertThat(m).extracting(OverviewService.Mover::code).containsExactly("604", "603", "601", "600", "606");
        assertThat(m.getFirst().change()).isEqualByComparingTo("-80");
    }
}
