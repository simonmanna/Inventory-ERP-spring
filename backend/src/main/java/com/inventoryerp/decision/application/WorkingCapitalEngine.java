package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.PlanningModel.WorkingCapitalAssumptions;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Working capital (ADR-S107 DC-WC): receivable, inventory and payable days as {@code mgmt.ratios} computes them, the
 * money tied up, and what reaching target days releases month by month. Pure: no database, no clock.
 */
public final class WorkingCapitalEngine {

    public static final String NAME = "working-capital";
    public static final String VERSION = "working-capital-1";

    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);

    private WorkingCapitalEngine() {}

    /**
     * DC-WC-1: the ratios over {@code from} – {@code to} (the as-of date), with the ledger's balances at {@code to}.
     * DSO = receivables × days ÷ net revenue; DIO = inventory × days ÷ cost of sales; DPO = payables × days ÷ cost of
     * sales; CCC = DSO + DIO − DPO; each to one decimal HALF_UP, null when the divisor is zero.
     */
    public record Ratios(LocalDate from, LocalDate to, long days, BigDecimal netRevenue, BigDecimal costOfSales,
            BigDecimal receivable, BigDecimal inventory, BigDecimal payable, BigDecimal tiedUp, BigDecimal dso,
            BigDecimal dio, BigDecimal dpo, BigDecimal ccc) {}

    public record Lever(String lever, BigDecimal currentDays, BigDecimal targetDays, BigDecimal currentBalance,
            BigDecimal targetBalance, BigDecimal released) {}

    public record MonthRow(String month, BigDecimal receivable, BigDecimal inventory, BigDecimal payable,
            BigDecimal total, BigDecimal cumulative) {}

    public record Result(String kind, String engine, String engineVersion, String currency, Ratios ratios,
            BusinessState.Aging receivablesAging, BusinessState.Aging payablesAging, List<Lever> levers,
            BigDecimal released, BigDecimal annualCarryingValue, BigDecimal discountRate, List<MonthRow> months,
            List<String> warnings) {}

    /** DC-WC-1: the first day of the period: {@code lookback} months back, never before the first month with postings. */
    static LocalDate periodStart(BusinessState s, int lookback) {
        YearMonth asOf = YearMonth.from(s.asOf());
        YearMonth start = asOf.minusMonths(lookback - 1L);
        for (String m : s.months()) {
            YearMonth ym = YearMonth.parse(m);
            if (ym.isBefore(start)) {
                continue;
            }
            if (active(s, m)) {
                return ym.atDay(1);
            }
        }
        return asOf.atDay(1);
    }

    private static boolean active(BusinessState s, String month) {
        for (BusinessState.AccountLine l : s.accounts()) {
            BigDecimal v = l.monthly().get(month);
            if (v != null && v.signum() != 0) {
                return true;
            }
        }
        return false;
    }

    public static Ratios ratios(BusinessState s, int lookback) {
        LocalDate from = periodStart(s, lookback);
        LocalDate to = s.asOf();
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal cogs = BigDecimal.ZERO;
        for (Map.Entry<String, Pnl> e : s.pnl().entrySet()) {
            YearMonth ym = YearMonth.parse(e.getKey());
            if (!ym.isBefore(YearMonth.from(from)) && !ym.isAfter(YearMonth.from(to))) {
                revenue = revenue.add(e.getValue().netRevenue());
                cogs = cogs.add(e.getValue().cogs());
            }
        }
        BigDecimal ar = s.ledger() == null ? s.receivables().total() : s.ledger().receivable();
        BigDecimal ap = s.ledger() == null ? s.payables().total() : s.ledger().payable();
        BigDecimal inv = s.stock().value();
        BigDecimal d = BigDecimal.valueOf(days);
        BigDecimal dso = div(ar.multiply(d), revenue);
        BigDecimal dio = div(inv.multiply(d), cogs);
        BigDecimal dpo = div(ap.multiply(d), cogs);
        BigDecimal ccc = dso == null || dio == null || dpo == null ? null : dso.add(dio).subtract(dpo);
        return new Ratios(from, to, days, m(revenue), m(cogs), m(ar), m(inv), m(ap), m(ar.add(inv).subtract(ap)), dso,
                dio, dpo, ccc);
    }

    private static BigDecimal div(BigDecimal a, BigDecimal b) {
        return b == null || b.signum() == 0 ? null : a.divide(b, 1, RoundingMode.HALF_UP);
    }

    /**
     * DC-WC-2: target balance = daily flow × target days (receivables on net revenue, inventory and payables on cost of
     * sales); released = current − target for receivables and inventory, target − current for payables (positive =
     * cash freed). Reached linearly over {@code rampMonths}; the carrying value is the released cash × the company's
     * discount rate, a year.
     */
    public static Result run(BusinessState s, WorkingCapitalAssumptions a, BigDecimal discountRate) {
        PlanningModel.validate(a);
        List<String> warnings = new ArrayList<>();
        Ratios r = ratios(s, a.lookback());
        if (s.ledger() == null) {
            warnings.add("OPEN_ITEMS_NOT_LEDGER");
        }
        BigDecimal d = BigDecimal.valueOf(r.days());
        BigDecimal dailySales = r.netRevenue().signum() == 0 ? null : r.netRevenue().divide(d, MC);
        BigDecimal dailyCost = r.costOfSales().signum() == 0 ? null : r.costOfSales().divide(d, MC);
        if (dailySales == null) {
            warnings.add("NO_REVENUE");
        }
        if (dailyCost == null) {
            warnings.add("NO_COST_OF_SALES");
        }
        List<Lever> levers = new ArrayList<>();
        BigDecimal[] released = {
            lever(levers, "receivables", r.dso(), a.targetDso(), r.receivable(), dailySales, false),
            lever(levers, "inventory", r.dio(), a.targetDio(), r.inventory(), dailyCost, false),
            lever(levers, "payables", r.dpo(), a.targetDpo(), r.payable(), dailyCost, true)
        };
        BigDecimal total = released[0].add(released[1]).add(released[2]);

        List<MonthRow> months = new ArrayList<>();
        YearMonth first = YearMonth.from(s.asOf()).plusMonths(1);
        int ramp = a.ramp();
        BigDecimal cumulative = BigDecimal.ZERO;
        for (int i = 1; i <= a.horizon(); i++) {
            BigDecimal w = ramp == 0 ? (i == 1 ? BigDecimal.ONE : BigDecimal.ZERO)
                    : (i <= ramp ? BigDecimal.ONE.divide(BigDecimal.valueOf(ramp), MC) : BigDecimal.ZERO);
            BigDecimal ar = m(released[0].multiply(w, MC));
            BigDecimal inv = m(released[1].multiply(w, MC));
            BigDecimal ap = m(released[2].multiply(w, MC));
            if (i == Math.max(ramp, 1)) {
                // the last ramp month takes the rounding rest, so the months add up to the released totals
                ar = released[0].subtract(sum(months, 0));
                inv = released[1].subtract(sum(months, 1));
                ap = released[2].subtract(sum(months, 2));
            }
            BigDecimal t = ar.add(inv).add(ap);
            cumulative = cumulative.add(t);
            months.add(new MonthRow(first.plusMonths(i - 1L).toString(), ar, inv, ap, t, cumulative));
        }
        BigDecimal rate = discountRate == null ? BigDecimal.ZERO : discountRate;
        return new Result("simulated", NAME, VERSION, s.currency(), r, s.receivables().aging(),
                s.payables().aging(), levers, m(total), m(total.multiply(rate, MC)), rate, months, warnings);
    }

    private static BigDecimal lever(List<Lever> out, String name, BigDecimal days, BigDecimal target,
            BigDecimal balance, BigDecimal daily, boolean payable) {
        if (target == null || daily == null) {
            out.add(new Lever(name, days, target == null ? days : target, balance, balance, m(BigDecimal.ZERO)));
            return m(BigDecimal.ZERO);
        }
        BigDecimal targetBalance = m(daily.multiply(target, MC));
        BigDecimal released = payable ? targetBalance.subtract(balance) : balance.subtract(targetBalance);
        out.add(new Lever(name, days, target, balance, targetBalance, m(released)));
        return m(released);
    }

    private static BigDecimal sum(List<MonthRow> rows, int k) {
        BigDecimal s = BigDecimal.ZERO;
        for (MonthRow r : rows) {
            s = s.add(k == 0 ? r.receivable() : k == 1 ? r.inventory() : r.payable());
        }
        return s;
    }

    static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
