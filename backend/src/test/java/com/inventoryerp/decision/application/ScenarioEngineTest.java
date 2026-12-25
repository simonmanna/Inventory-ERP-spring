package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.ScenarioModel.Assumptions;
import com.inventoryerp.decision.application.ScenarioModel.Driver;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Golden cases of the business scenario engine (DC-SCN), each worked out by hand. The company: revenue 1,000 a month,
 * deductions −50 (moves with revenue), cost of sales 400 (moves with volume), rent 300 (fixed), a shift 100 (fixed up
 * to 120 % of today's volume), card fees 20 (move with revenue), other income 10. Net profit 140 a month.
 */
class ScenarioEngineTest {

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    static AccountLine line(String id, String section, String behaviour, String amount, BigDecimal capacity) {
        Map<String, BigDecimal> monthly = new TreeMap<>();
        for (String m : List.of("2026-01", "2026-02", "2026-03", "2026-04")) {
            monthly.put(m, d(amount));
        }
        return new AccountLine(id, id, id, section, behaviour, "direct", false, capacity, monthly);
    }

    static BusinessState company() {
        List<AccountLine> lines = List.of(
                line("R", "revenue", "income", "1000", null),
                line("C", "contra_revenue", "variable_revenue", "-50", null),
                line("G", "cogs", "variable_unit", "400", null),
                line("F", "operating_expense", "fixed", "300", null),
                line("S", "operating_expense", "step_fixed", "100", d("120")),
                line("P", "operating_expense", "variable_revenue", "20", null),
                line("O", "other_income", "income", "10", null));
        return new BusinessState(1, LocalDate.of(2026, 4, 15), "UTC", "UGX", List.of(),
                List.of("2026-01", "2026-02", "2026-03", "2026-04"), Map.of(), Map.of(), List.of(), lines, null, null,
                null, null);
    }

    static Driver drv(String type, String value) {
        return new Driver(type, d(value), 1, 0, null, null, null);
    }

    static Assumptions of(int horizon, Driver... drivers) {
        return new Assumptions(horizon, "average", 3, List.of(drivers));
    }

    @Test
    @DisplayName("DC-SCN-5/6: no drivers → the baseline; projection starts the month after asOf; base = complete months")
    void baseline() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), of(2));
        assertThat(r.firstMonth()).isEqualTo("2026-05");
        assertThat(r.baseMonths()).containsExactly("2026-01", "2026-02", "2026-03");
        assertThat(r.kind()).isEqualTo("simulated");
        BusinessState.Pnl m = r.months().getFirst().scenario();
        assertThat(m.netRevenue()).isEqualByComparingTo("950");
        assertThat(m.grossProfit()).isEqualByComparingTo("550");
        assertThat(m.operatingExpense()).isEqualByComparingTo("420");
        assertThat(m.netProfit()).isEqualByComparingTo("140");
        assertThat(r.totals().change().netProfit()).isEqualByComparingTo("0");
        // break-even: fixed 400 − other income 10 = 390 ÷ (1 − 420/950) = 699.06; safety 26.4 %
        assertThat(r.breakEven().baselineNetRevenue()).isEqualByComparingTo("699.06");
        assertThat(r.breakEven().baselineMarginOfSafetyPct()).isEqualByComparingTo("26.4");
    }

    @Test
    @DisplayName("DC-SCN-6: volume +10 %, price +5 %, unit cost +2 %, fixed +10 %: each cost by its behaviour")
    void behaviours() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), of(2, drv("volume_pct", "10"), drv("price_pct", "5"),
                drv("unit_cost_pct", "2"), drv("fixed_cost_pct", "10")));
        BusinessState.Pnl m = r.months().getFirst().scenario();
        assertThat(m.revenue()).isEqualByComparingTo("1155.00"); // 1000 × 1.1 × 1.05
        assertThat(m.contraRevenue()).isEqualByComparingTo("-57.75"); // −50 × 1.155
        assertThat(m.cogs()).isEqualByComparingTo("448.80"); // 400 × 1.1 × 1.02
        // rent 330 + shift 110 (one step still covers 110 %) + fees 23.10
        assertThat(m.operatingExpense()).isEqualByComparingTo("463.10");
        assertThat(m.netProfit()).isEqualByComparingTo("195.35");
        assertThat(r.totals().scenario().netProfit()).isEqualByComparingTo("390.70");
        assertThat(r.totals().baseline().netProfit()).isEqualByComparingTo("280.00");
        assertThat(r.totals().change().netProfit()).isEqualByComparingTo("110.70");
        assertThat(r.totals().netProfitChangePct()).isEqualByComparingTo("39.5");
        assertThat(r.accounts()).filteredOn(a -> a.accountId().equals("S")).first()
                .satisfies(a -> assertThat(a.scenario()).isEqualByComparingTo("220.00"));
    }

    @Test
    @DisplayName("DC-SCN-6: a step cost doubles once volume passes its capacity (130 % > 120 %)")
    void stepFixed() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), of(1, drv("volume_pct", "30")));
        assertThat(r.accounts()).filteredOn(a -> a.accountId().equals("S")).first()
                .satisfies(a -> assertThat(a.scenario()).isEqualByComparingTo("200.00"));
        assertThat(r.accounts()).filteredOn(a -> a.accountId().equals("F")).first()
                .satisfies(a -> assertThat(a.scenario()).isEqualByComparingTo("300.00"));
    }

    @Test
    @DisplayName("DC-SCN-2: start month and ramp: half the volume change in month 1, all of it from month 2")
    void ramp() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), of(3,
                new Driver("volume_pct", d("10"), 1, 2, null, null, null),
                new Driver("new_fixed_cost", d("50"), 3, 0, null, "Second van", null)));
        assertThat(r.months().get(0).scenario().revenue()).isEqualByComparingTo("1050.00");
        assertThat(r.months().get(1).scenario().revenue()).isEqualByComparingTo("1100.00");
        assertThat(r.months().get(1).scenario().operatingExpense()).isEqualByComparingTo("422.00"); // 300 + 100 + fees 22
        assertThat(r.months().get(2).scenario().operatingExpense()).isEqualByComparingTo("472.00");
        assertThat(r.extraLines()).singleElement().satisfies(e -> {
            assertThat(e.label()).isEqualTo("Second van");
            assertThat(e.total()).isEqualByComparingTo("50.00");
        });
    }

    @Test
    @DisplayName("DC-SCN-3: an entered elasticity moves volume with price: +10 % price at −2 → volume × 1.1^−2")
    void elasticity() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), of(1,
                new Driver("price_pct", d("10"), 1, 0, null, null, d("-2"))));
        // 1000 × 1.1^-2 × 1.1 = 909.09
        assertThat(r.months().getFirst().scenario().revenue()).isEqualByComparingTo("909.09");
        assertThat(r.months().getFirst().scenario().cogs()).isEqualByComparingTo("330.58"); // 400 × 0.826446
    }

    @Test
    @DisplayName("DC-SCN-2: deductions in points, account drivers and new income")
    void accountsAndDeductions() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), of(1, drv("deductions_pts", "2"),
                new Driver("account_pct", d("-50"), 1, 0, "F", null, null),
                new Driver("account_amount", d("5"), 1, 0, "P", null, null),
                new Driver("new_income", d("30"), 1, 0, null, "Sublet", null)));
        BusinessState.Pnl m = r.months().getFirst().scenario();
        assertThat(m.contraRevenue()).isEqualByComparingTo("-70.00");
        assertThat(m.operatingExpense()).isEqualByComparingTo("275.00"); // 150 + 100 + 25
        assertThat(m.otherIncome()).isEqualByComparingTo("40.00");
        assertThat(m.netProfit()).isEqualByComparingTo("295.00"); // 930 − 400 + 40 − 275
    }

    @Test
    @DisplayName("DC-SCN-5: last_year needs 12 complete months, else the average with a warning")
    void profileFallback() {
        ScenarioEngine.Result r = ScenarioEngine.run(company(), new Assumptions(1, "last_year", 12, List.of()));
        assertThat(r.profile()).isEqualTo("average");
        assertThat(r.warnings()).contains("PROFILE_FALLBACK", "FEW_BASE_MONTHS");
    }

    @Test
    @DisplayName("DC-SCN-5: last_year takes the same calendar month a year back (seasonal)")
    void lastYear() {
        Map<String, BigDecimal> monthly = new TreeMap<>();
        for (int i = 1; i <= 12; i++) {
            monthly.put(String.format("2025-%02d", i), d(String.valueOf(i * 100)));
        }
        List<String> months = new ArrayList<>(monthly.keySet());
        months.add("2026-01");
        AccountLine rev = new AccountLine("R", "R", "R", "revenue", "income", "direct", false, null, monthly);
        BusinessState s = new BusinessState(1, LocalDate.of(2026, 1, 10), "UTC", "UGX", List.of(), months, Map.of(),
                Map.of(), List.of(), List.of(rev), null, null, null, null);
        ScenarioEngine.Result r = ScenarioEngine.run(s, new Assumptions(3, "last_year", 12, List.of()));
        assertThat(r.months()).extracting(mr -> mr.scenario().revenue().toPlainString())
                .containsExactly("200.00", "300.00", "400.00"); // Feb, Mar, Apr 2026 ← 2025
    }

    @Test
    @DisplayName("DC-SCN-1: assumptions the engine cannot run are refused")
    void validation() {
        BusinessState s = company();
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(61))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(1, drv("magic", "1")))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(1, drv("volume_pct", "-100"))))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(1, new Driver("account_pct", d("5"), 1, 0, "nope", null,
                null)))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(1, new Driver("new_fixed_cost", d("5"), 1, 0, null, " ",
                null)))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(2, new Driver("volume_pct", d("5"), 3, 0, null, null,
                null)))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> ScenarioEngine.run(s, of(1, new Driver("volume_pct", d("5"), 1, 0, null, null,
                d("-1"))))).isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("DC-RULE-3: the same state and assumptions give the same canonical result")
    void deterministic() {
        Assumptions a = of(12, drv("volume_pct", "7"), new Driver("price_pct", d("3"), 2, 3, null, null, d("-1.3")));
        String one = DcHash.sha256(DcHash.canonical(ScenarioEngine.run(company(), a)));
        String two = DcHash.sha256(DcHash.canonical(ScenarioEngine.run(company(), a)));
        assertThat(one).isEqualTo(two);
        ScenarioEngine.Result back = DcHash.read(DcHash.canonical(ScenarioEngine.run(company(), a)),
                ScenarioEngine.Result.class);
        assertThat(DcHash.sha256(DcHash.canonical(back))).isEqualTo(one);
    }

    @Test
    @DisplayName("DC-SCN-9: a 60-month run on 300 accounts with 50 drivers stays well inside the 1 s budget")
    void timeBudget() {
        List<AccountLine> lines = new ArrayList<>();
        String[][] kinds = {{"revenue", "income"}, {"cogs", "variable_unit"}, {"operating_expense", "fixed"},
            {"operating_expense", "step_fixed"}, {"contra_revenue", "variable_revenue"}};
        Map<String, BigDecimal> monthly = new TreeMap<>();
        List<String> months = new ArrayList<>();
        for (int y = 2024; y <= 2025; y++) {
            for (int mo = 1; mo <= 12; mo++) {
                String key = String.format("%d-%02d", y, mo);
                months.add(key);
                monthly.put(key, d("123.45"));
            }
        }
        for (int i = 0; i < 300; i++) {
            String[] k = kinds[i % kinds.length];
            lines.add(new AccountLine("a" + i, "c" + i, "n" + i, k[0], k[1], "direct", false,
                    k[1].equals("step_fixed") ? d("110") : null, monthly));
        }
        BusinessState s = new BusinessState(1, LocalDate.of(2025, 12, 31), "UTC", "UGX", List.of(), months, Map.of(),
                Map.of(), List.of(), lines, null, null, null, null);
        List<Driver> drivers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            drivers.add(new Driver(i % 2 == 0 ? "volume_pct" : "fixed_cost_pct", d("1"), 1 + i % 10, i % 6, null, null,
                    null));
        }
        long t0 = System.nanoTime();
        ScenarioEngine.Result r = ScenarioEngine.run(s, new Assumptions(60, "average", 12, drivers));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(r.months()).hasSize(60);
        assertThat(ms).isLessThan(1000);
    }
}
