package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Aging;
import com.inventoryerp.decision.application.BusinessState.OpenItem;
import com.inventoryerp.decision.application.BusinessState.OpenSide;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.PlanningModel.CashFlowAssumptions;
import com.inventoryerp.decision.application.PlanningModel.Delay;
import com.inventoryerp.decision.application.PlanningModel.ExpansionAssumptions;
import com.inventoryerp.decision.application.PlanningModel.Item;
import com.inventoryerp.decision.application.PlanningModel.WorkingCapitalAssumptions;
import com.inventoryerp.decision.application.ScenarioModel.Assumptions;
import com.inventoryerp.decision.application.ScenarioModel.Driver;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Golden cases of the DC-2 planning engines (cash flow, working capital, expansion), each worked out by hand. */
class PlanningEnginesTest {

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    static AccountLine line(String id, String name, String section, String behaviour, String amount) {
        Map<String, BigDecimal> monthly = new TreeMap<>();
        for (String m : List.of("2026-01", "2026-02", "2026-03", "2026-04")) {
            monthly.put(m, d(amount));
        }
        return new AccountLine(id, id, name, section, behaviour, "direct", false, null, monthly);
    }

    static final Aging NO_AGING = new Aging(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
            BigDecimal.ZERO);

    static OpenItem item(String id, String due, String amount) {
        return new OpenItem(id, "invoice", "p", null, LocalDate.parse(due).minusDays(30), LocalDate.parse(due),
                d(amount));
    }

    /**
     * Revenue 1,000, cost of sales 400 (volume), rent 300 (fixed, cash), depreciation 50 (fixed, no cash), other
     * income 10 a month; as of 2026-04-15, so the base is January–March and May is the first month. Cash 1,500.
     * Receivables: 200 overdue 20 days, 100 overdue 100 days, 300 due 10 June. Payables: 150 overdue, 250 due 20 May.
     */
    static BusinessState company() {
        List<AccountLine> lines = List.of(
                line("R", "Sales", "revenue", "income", "1000"),
                line("G", "Cost of sales", "cogs", "variable_unit", "400"),
                line("F", "Rent", "operating_expense", "fixed", "300"),
                line("D", "Depreciation of equipment", "operating_expense", "fixed", "50"),
                line("O", "Interest received", "other_income", "income", "10"));
        OpenSide ar = new OpenSide(d("600"), NO_AGING, 3, List.of(item("a1", "2026-03-26", "200"),
                item("a2", "2026-01-05", "100"), item("a3", "2026-06-10", "300")));
        OpenSide ap = new OpenSide(d("400"), NO_AGING, 2, List.of(item("p1", "2026-04-01", "150"),
                item("p2", "2026-05-20", "250")));
        return new BusinessState(1, LocalDate.of(2026, 4, 15), "UTC", "UGX", List.of(),
                List.of("2026-01", "2026-02", "2026-03", "2026-04"), Map.of(), Map.of(), List.of(), lines,
                new BusinessState.Cash(d("1500"), List.of()), ar, ap, new BusinessState.Stock(d("0")));
    }

    static CashFlowAssumptions cash(Delay delay, List<Item> items) {
        return new CashFlowAssumptions(4, new Assumptions(null, "average", 3, List.of()), d("45"), d("30"), delay,
                null, null, d("450"), items);
    }

    static final List<Item> ITEMS = List.of(new Item("capex", "Oven", d("-500"), 1, null),
            new Item("loan_repayment", "Bank loan", d("-200"), 2, 3));

    @Test
    @DisplayName("DC-CF-2..9: open items by due date, sales collected 45 days later, purchases paid 30 days later")
    void cashFlow() {
        CashFlowEngine.Result r = CashFlowEngine.run(company(), cash(null, ITEMS), null);
        assertThat(r.firstMonth()).isEqualTo("2026-05");
        List<CashFlowEngine.MonthRow> m = r.months();
        // May: in 200 (overdue 20 days) + 10; out 400 open payables + 300 rent; oven −500 → −990, closing 510
        assertThat(m.get(0).collectionsOpen()).isEqualByComparingTo("200");
        assertThat(m.get(0).collectionsNew()).isEqualByComparingTo("0");
        assertThat(m.get(0).paymentsOpen()).isEqualByComparingTo("400");
        assertThat(m.get(0).purchases()).isEqualByComparingTo("0");
        assertThat(m.get(0).operating()).isEqualByComparingTo("300");
        assertThat(m.get(0).net()).isEqualByComparingTo("-990");
        assertThat(m.get(0).closing()).isEqualByComparingTo("510");
        // June: 300 due + half of May's sales 500 + 10; purchases 400 (May's cost), rent 300, loan −200 → −90
        assertThat(m.get(1).collectionsOpen()).isEqualByComparingTo("300");
        assertThat(m.get(1).collectionsNew()).isEqualByComparingTo("500");
        assertThat(m.get(1).purchases()).isEqualByComparingTo("400");
        assertThat(m.get(1).closing()).isEqualByComparingTo("420");
        assertThat(m.get(1).belowMinimum()).isTrue();
        // July: 1,000 of sales + 10 − 700 − 200 = +110; August: +310
        assertThat(m.get(2).collectionsNew()).isEqualByComparingTo("1000");
        assertThat(m.get(2).closing()).isEqualByComparingTo("530");
        assertThat(m.get(3).closing()).isEqualByComparingTo("840");
        CashFlowEngine.Summary s = r.summary();
        assertThat(s.minimumBalance()).isEqualByComparingTo("420");
        assertThat(s.minimumMonth()).isEqualTo("2026-06");
        assertThat(s.deficitMonths()).isEqualTo(1);
        assertThat(s.firstDeficitMonth()).isEqualTo("2026-06");
        assertThat(s.recoveryMonth()).isEqualTo("2026-07");
        // after August: July's second half 500, August's 1,000 of sales; August's purchases 400
        assertThat(s.collectionsAfterHorizon()).isEqualByComparingTo("1500");
        assertThat(s.paymentsAfterHorizon()).isEqualByComparingTo("400");
        assertThat(s.doubtfulReceivables()).isEqualByComparingTo("100");
        assertThat(s.nonCashCosts()).isEqualByComparingTo("200");
        assertThat(r.warnings()).contains("DOUBTFUL_EXCLUDED");
        assertThat(s.nonCashIncome()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("ADR-S108: an old balance without a due date is counted as due now, never as doubtful")
    void oldBalanceWithoutDueDate() {
        BusinessState base = company();
        List<OpenItem> ar = new java.util.ArrayList<>(base.receivables().items());
        // the old invoice of 1 January 2025 would be more than 90 days overdue if its own date counted
        ar.add(new OpenItem("old", "document", "p", null, LocalDate.of(2025, 1, 1), null, d("400")));
        BusinessState s = new BusinessState(1, base.asOf(), "UTC", "UGX", List.of(), base.months(), Map.of(),
                Map.of(), List.of(), base.accounts(), base.cash(), new OpenSide(d("1000"), NO_AGING, 4, ar),
                base.payables(), base.stock());
        CashFlowEngine.Result r = CashFlowEngine.run(s, cash(null, ITEMS), null);
        assertThat(r.months().get(0).collectionsOpen()).isEqualByComparingTo("600");
        assertThat(r.summary().doubtfulReceivables()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("DC-CF-5: stock count gains, absorbed overhead and exchange results are book entries without cash")
    void bookEntriesWithoutCash() {
        BusinessState base = company();
        List<AccountLine> lines = new java.util.ArrayList<>(base.accounts());
        lines.add(line("SA", "Stock Adjustment Income", "other_income", "income", "5000"));
        lines.add(line("FX", "Foreign Exchange Gain", "other_income", "income", "70"));
        lines.add(line("SX", "Stock Adjustment Expense", "operating_expense", "fixed", "40"));
        lines.add(line("MA", "Manufacturing Overhead Absorbed", "operating_expense", "fixed", "-30"));
        BusinessState s = new BusinessState(1, base.asOf(), "UTC", "UGX", List.of(), base.months(), Map.of(),
                Map.of(), List.of(), lines, base.cash(), base.receivables(), base.payables(), base.stock());
        CashFlowEngine.Result with = CashFlowEngine.run(s, cash(null, ITEMS), null);
        CashFlowEngine.Result without = CashFlowEngine.run(company(), cash(null, ITEMS), null);
        // the four lines move no cash: every month is the same as without them
        for (int i = 0; i < 4; i++) {
            assertThat(with.months().get(i).closing()).isEqualByComparingTo(without.months().get(i).closing());
            assertThat(with.months().get(i).otherIncome()).isEqualByComparingTo("10");
            assertThat(with.months().get(i).operating()).isEqualByComparingTo("300");
        }
        // reported apart over the four months: income 4 × 5,070; costs 4 × (50 + 40 − 30)
        assertThat(with.summary().nonCashIncome()).isEqualByComparingTo("20280");
        assertThat(with.summary().nonCashCosts()).isEqualByComparingTo("240");
    }

    @Test
    @DisplayName("DC-CF-6: half of every collection 30 days late")
    void delayShock() {
        CashFlowEngine.Result r = CashFlowEngine.run(company(), cash(new Delay(d("50"), 30), ITEMS), null);
        List<CashFlowEngine.MonthRow> m = r.months();
        // open: 200 overdue → 100 May, 100 June; 300 due June → 150 June, 150 July
        assertThat(m.get(0).collectionsOpen()).isEqualByComparingTo("100");
        assertThat(m.get(1).collectionsOpen()).isEqualByComparingTo("250");
        assertThat(m.get(2).collectionsOpen()).isEqualByComparingTo("150");
        // sales: on time half at 45 days (250 + 250), late half at 75 days (250 two and three months later)
        assertThat(m.get(1).collectionsNew()).isEqualByComparingTo("250");
        assertThat(m.get(2).collectionsNew()).isEqualByComparingTo("750");
        assertThat(m.get(3).collectionsNew()).isEqualByComparingTo("1000");
        assertThat(r.summary().minimumBalance()).isLessThan(d("420"));
    }

    @Test
    @DisplayName("DC-CF-3: the cash flow follows business drivers through the same projection as the scenario")
    void followsDrivers() {
        Assumptions grow = new Assumptions(4, "average", 3, List.of(new Driver("volume_pct", d("10"), 1, 0, null,
                null, null)));
        ScenarioEngine.Projection p = ScenarioEngine.project(company(), grow);
        ScenarioEngine.Result run = ScenarioEngine.run(company(), grow);
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        p.accounts().forEach((id, v) -> totals.put(id, java.util.Arrays.stream(v).reduce(BigDecimal.ZERO,
                BigDecimal::add)));
        for (ScenarioEngine.AccountRow a : run.accounts()) {
            assertThat(totals.get(a.accountId()).setScale(2, java.math.RoundingMode.HALF_UP))
                    .as(a.accountId()).isEqualByComparingTo(a.scenario());
        }
        CashFlowAssumptions a = new CashFlowAssumptions(4, grow, d("0"), d("0"), null, null, null, null, List.of());
        CashFlowEngine.Result r = CashFlowEngine.run(company(), a, d("0"));
        // lag 0: sales 1,100 and purchases 440 in the same month
        assertThat(r.months().get(1).collectionsNew()).isEqualByComparingTo("1100");
        assertThat(r.months().get(1).purchases()).isEqualByComparingTo("440");
    }

    @Test
    @DisplayName("DC-CF-1: cash-flow assumptions are checked")
    void cashValidation() {
        BusinessState s = company();
        assertThatThrownBy(() -> PlanningModel.validate(new CashFlowAssumptions(25, null, null, null, null, null, null,
                null, null), s)).isInstanceOf(ApiException.class).hasMessage("horizonMonths must be between 1 and 24");
        assertThatThrownBy(() -> PlanningModel.validate(new CashFlowAssumptions(3, null, d("800"), null, null, null,
                null, null, null), s)).hasMessage("collectionDays must be between 0 and 730 days");
        assertThatThrownBy(() -> PlanningModel.validate(new CashFlowAssumptions(3, null, null, null,
                new Delay(d("20"), 0), null, null, null, null), s)).hasMessage("delay.days must be between 1 and 365");
        assertThatThrownBy(() -> PlanningModel.validate(new CashFlowAssumptions(3, null, null, null, null, null, null,
                null, List.of(new Item("gift", "X", d("1"), 1, null))), s)).hasMessageStartingWith("item type");
        assertThatThrownBy(() -> PlanningModel.validate(new CashFlowAssumptions(3, null, null, null, null, null, null,
                null, List.of(new Item("capex", "X", d("1"), 2, 1))), s))
                .hasMessage("item endMonth must be between month and 3");
    }

    // ------------------------------------------------------------------------------------------ working capital

    /**
     * October–December 2026 as of 31 December (92 days): net revenue 9,200, cost of sales 4,600; ledger receivables
     * 3,000, inventory 1,500, payables 1,000.
     */
    static BusinessState trading() {
        Map<String, Pnl> pnl = new TreeMap<>();
        BigDecimal z = BigDecimal.ZERO;
        for (String[] m : new String[][] {{"2026-10", "3000", "1500"}, {"2026-11", "3000", "1500"},
            {"2026-12", "3200", "1600"}}) {
            pnl.put(m[0], new Pnl(d(m[1]), z, d(m[1]), z, d(m[2]), z, z, z, z));
        }
        Map<String, BigDecimal> monthly = new TreeMap<>(Map.of("2026-10", d("3000"), "2026-11", d("3000"), "2026-12",
                d("3200")));
        List<AccountLine> lines = List.of(new AccountLine("R", "4000", "Sales", "revenue", "income", "direct", false,
                null, monthly));
        return new BusinessState(1, LocalDate.of(2026, 12, 31), "UTC", "UGX", List.of(),
                List.of("2025-12", "2026-01", "2026-10", "2026-11", "2026-12"), pnl, Map.of(), List.of(), lines,
                new BusinessState.Cash(d("0"), List.of()), new OpenSide(d("2800"), NO_AGING, 0, List.of()),
                new OpenSide(d("900"), NO_AGING, 0, List.of()), new BusinessState.Stock(d("1500")),
                new BusinessState.Ledger(d("3000"), d("1000")));
    }

    @Test
    @DisplayName("DC-WC-1: DSO / DIO / DPO / CCC as mgmt.ratios computes them, from the first month with postings")
    void ratios() {
        WorkingCapitalEngine.Ratios r = WorkingCapitalEngine.ratios(trading(), 12);
        assertThat(r.from()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(r.days()).isEqualTo(92);
        assertThat(r.netRevenue()).isEqualByComparingTo("9200");
        assertThat(r.costOfSales()).isEqualByComparingTo("4600");
        assertThat(r.receivable()).isEqualByComparingTo("3000"); // the ledger, not the open items (2,800)
        assertThat(r.dso()).isEqualByComparingTo("30.0");
        assertThat(r.dio()).isEqualByComparingTo("30.0");
        assertThat(r.dpo()).isEqualByComparingTo("20.0");
        assertThat(r.ccc()).isEqualByComparingTo("40.0");
        assertThat(r.tiedUp()).isEqualByComparingTo("3500");
        assertThat(WorkingCapitalEngine.ratios(trading(), 2).from()).isEqualTo(LocalDate.of(2026, 11, 1));
    }

    @Test
    @DisplayName("DC-WC-2: collect in 20 instead of 30 days and pay in 30 instead of 20 → 1,500 released over 3 months")
    void targets() {
        WorkingCapitalEngine.Result r = WorkingCapitalEngine.run(trading(),
                new WorkingCapitalAssumptions(12, d("20"), null, d("30"), 3, 6), d("0.15"));
        assertThat(r.levers().get(0).targetBalance()).isEqualByComparingTo("2000");
        assertThat(r.levers().get(0).released()).isEqualByComparingTo("1000");
        assertThat(r.levers().get(1).released()).isEqualByComparingTo("0");
        assertThat(r.levers().get(2).targetBalance()).isEqualByComparingTo("1500");
        assertThat(r.levers().get(2).released()).isEqualByComparingTo("500");
        assertThat(r.released()).isEqualByComparingTo("1500");
        assertThat(r.annualCarryingValue()).isEqualByComparingTo("225");
        assertThat(r.months()).hasSize(6);
        assertThat(r.months().get(0).receivable()).isEqualByComparingTo("333.33");
        assertThat(r.months().get(2).receivable()).isEqualByComparingTo("333.34");
        assertThat(r.months().get(2).payable()).isEqualByComparingTo("166.66");
        assertThat(r.months().get(2).cumulative()).isEqualByComparingTo("1500");
        assertThat(r.months().get(5).total()).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------------------------------------ expansion

    static ExpansionAssumptions project(int horizon, String rate) {
        return new ExpansionAssumptions("branch", "Second shop", d("12000"), 1, horizon, d("5000"), d("40"),
                d("1200"), 1, 2, d("50"), null, null, null, rate == null ? null : d(rate));
    }

    @Test
    @DisplayName("DC-EXP-2: ramp 50 % → 75 % → 100 %; break-even month 2; payback month 17; ROI 47.5 %")
    void expansion() {
        ExpansionEngine.Result r = ExpansionEngine.run(trading(), project(24, "0"), null);
        List<ExpansionEngine.MonthRow> m = r.months();
        assertThat(m.get(0).revenue()).isEqualByComparingTo("2500");
        assertThat(m.get(0).profit()).isEqualByComparingTo("-200");
        assertThat(m.get(0).cash()).isEqualByComparingTo("-12200");
        assertThat(m.get(1).revenue()).isEqualByComparingTo("3750");
        assertThat(m.get(1).profit()).isEqualByComparingTo("300");
        assertThat(m.get(2).profit()).isEqualByComparingTo("800");
        ExpansionEngine.Metrics x = r.metrics();
        assertThat(x.breakEvenMonth()).isEqualTo(2);
        assertThat(x.paybackMonth()).isEqualTo(17);
        assertThat(x.maxCashNeed()).isEqualByComparingTo("12200");
        assertThat(x.totalProfit()).isEqualByComparingTo("17700");
        assertThat(x.netCash()).isEqualByComparingTo("5700");
        assertThat(x.roiPct()).isEqualByComparingTo("47.5");
        assertThat(x.npv()).isEqualByComparingTo("5700"); // at 0 % the NPV is the net cash
        assertThat(x.fullMonthProfit()).isEqualByComparingTo("800");
        // IRR: the NPV at the IRR is (about) zero
        BigDecimal[] cash = new BigDecimal[25];
        for (ExpansionEngine.MonthRow row : m) {
            cash[row.index()] = row.cash();
        }
        BigDecimal rm = ExpansionEngine.monthlyRate(x.irrPct().movePointLeft(2));
        assertThat(ExpansionEngine.npv(cash, 1, d("12000"), rm).abs()).isLessThan(d("25"));
        assertThat(ExpansionEngine.run(trading(), project(12, "0"), null).metrics().paybackMonth()).isNull();
    }

    @Test
    @DisplayName("DC-EXP-3/4: 1,000 now and 1,120 a year later at 12 % a year: NPV 0, IRR 12.0 %")
    void npvTiming() {
        ExpansionAssumptions a = new ExpansionAssumptions("equipment", "Mixer", d("1000"), 1, 12, d("0"), d("0"),
                null, 1, 0, null, null, null, d("1120"), d("12"));
        ExpansionEngine.Metrics x = ExpansionEngine.run(trading(), a, null).metrics();
        assertThat(x.npv()).isEqualByComparingTo("0.00");
        assertThat(x.irrPct()).isEqualByComparingTo("12.0");
        assertThat(x.paybackMonth()).isEqualTo(12);
        // the company's discount rate is used when the project gives none
        ExpansionAssumptions b = new ExpansionAssumptions("equipment", "Mixer", d("1000"), 1, 12, d("0"), d("0"),
                null, 1, 0, null, null, null, d("1120"), null);
        assertThat(ExpansionEngine.run(trading(), b, d("0.12")).metrics().npv()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("DC-EXP-2: growth after the ramp compounds monthly; working capital is tied up and released")
    void growthAndWorkingCapital() {
        // (1.01)^12 − 1 = 12.682503013197 % a year → 1 % a month
        ExpansionAssumptions a = new ExpansionAssumptions("product", "New line", d("0"), 1, 6, d("1000"), d("50"),
                null, 1, 0, null, d("12.682503013197"), d("100"), null, d("0"));
        ExpansionEngine.Result r = ExpansionEngine.run(trading(), a, null);
        assertThat(r.months().get(0).revenue()).isEqualByComparingTo("1000");
        assertThat(r.months().get(1).revenue()).isEqualByComparingTo("1010.00");
        assertThat(r.months().get(2).revenue()).isEqualByComparingTo("1020.10");
        // month 1: profit 500 − working capital 1,000 tied up = −500; last month gets the working capital back
        assertThat(r.months().get(0).cash()).isEqualByComparingTo("-500");
        ExpansionEngine.MonthRow last = r.months().get(5);
        assertThat(last.cash()).isEqualByComparingTo(last.profit().add(last.workingCapital())
                .subtract(last.workingCapital().subtract(r.months().get(4).workingCapital())));
    }

    @Test
    @DisplayName("DC-EXP-1: expansion assumptions are checked")
    void expansionValidation() {
        assertThatThrownBy(() -> PlanningModel.validate(new ExpansionAssumptions("castle", "X", d("1"), null, null,
                d("1"), d("10"), null, null, null, null, null, null, null, null))).hasMessageStartingWith("type");
        assertThatThrownBy(() -> PlanningModel.validate(new ExpansionAssumptions("branch", "X", d("1"), null, 3,
                d("1"), d("10"), null, null, null, null, null, null, null, null)))
                .hasMessage("horizonMonths must be between 6 and 120");
        assertThatThrownBy(() -> PlanningModel.validate(new ExpansionAssumptions("branch", "X", d("1"), 70, null,
                d("1"), d("10"), null, null, null, null, null, null, null, null)))
                .hasMessage("investmentMonth must be between 1 and 60");
        assertThatThrownBy(() -> PlanningModel.validate(new ExpansionAssumptions("branch", "X", d("1"), null, null,
                d("1"), null, null, null, null, null, null, null, null, null)))
                .hasMessage("grossMarginPct must be between -100 and 100");
    }
}
