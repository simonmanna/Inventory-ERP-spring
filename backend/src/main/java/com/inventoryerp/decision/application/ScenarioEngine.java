package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.ScenarioModel.Assumptions;
import com.inventoryerp.decision.application.ScenarioModel.Driver;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The business scenario engine (DC-SCN, ADR-S107 DC-1). Pure: the same frozen {@link BusinessState} and the same
 * {@link Assumptions} always give the same {@link Result}, so a run can be verified by running it again.
 *
 * <p>Each projected month starts from the base amount of every income-statement account (the profile) and moves it
 * by the drivers through the account's cost behaviour (DC-COST-1):
 * <ul>
 *   <li>revenue: × volume × price;</li>
 *   <li>{@code variable_unit}: × volume × unit cost;</li>
 *   <li>{@code variable_revenue} (incl. deductions from revenue): × volume × price;</li>
 *   <li>{@code fixed}: × fixed-cost factor;</li>
 *   <li>{@code step_fixed}: × fixed-cost factor × steps needed ÷ steps today, steps = ⌈100 × volume ÷ capacity⌉;</li>
 *   <li>other income: unchanged;</li>
 * </ul>
 * then by account drivers. Deductions in points add a line of −points % × projected revenue; a new fixed cost or
 * income adds a line. Volume includes the effect of a price change when the user entered an elasticity.
 */
public final class ScenarioEngine {

    public static final String NAME = "scenario";
    public static final String VERSION = "scenario-1";

    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private ScenarioEngine() {}

    public record MonthRow(String month, Pnl baseline, Pnl scenario) {}

    public record Totals(Pnl baseline, Pnl scenario, Pnl change, BigDecimal netProfitChangePct) {}

    public record BehaviourRow(String behaviour, BigDecimal baseline, BigDecimal scenario, BigDecimal change) {}

    public record AccountRow(String accountId, String code, String name, String section, String behaviour,
            BigDecimal baseline, BigDecimal scenario, BigDecimal change) {}

    public record ExtraLine(String type, String label, String section, BigDecimal total) {}

    /**
     * Break-even net revenue of an average projected month: (fixed costs − other income) ÷ contribution ratio, with
     * the margin of safety; null where the contribution ratio is not positive.
     */
    public record BreakEven(BigDecimal baselineNetRevenue, BigDecimal scenarioNetRevenue,
            BigDecimal baselineMarginOfSafetyPct, BigDecimal scenarioMarginOfSafetyPct) {}

    public record Result(String kind, String engine, String engineVersion, String currency, String firstMonth,
            int horizonMonths, String profile, List<String> baseMonths, List<MonthRow> months, Totals totals,
            List<BehaviourRow> behaviours, List<AccountRow> accounts, List<ExtraLine> extraLines, BreakEven breakEven,
            List<String> warnings) {}

    /** The months of the history that are complete at {@code asOf} (the month of asOf only on its last day). */
    static List<String> completeMonths(BusinessState s) {
        List<String> out = new ArrayList<>(s.months());
        LocalDate asOf = s.asOf();
        if (!out.isEmpty() && asOf.getDayOfMonth() != asOf.lengthOfMonth()) {
            out.removeLast();
        }
        return out;
    }

    /**
     * DC-SCN-5: complete months from the first month with any income-statement movement on, so a young company's
     * empty months before its first posting do not pull the average down.
     */
    static List<String> activeCompleteMonths(BusinessState s) {
        List<String> complete = completeMonths(s);
        String first = null;
        for (AccountLine l : s.accounts()) {
            for (Map.Entry<String, BigDecimal> e : l.monthly().entrySet()) {
                if (e.getValue().signum() != 0 && (first == null || e.getKey().compareTo(first) < 0)) {
                    first = e.getKey();
                }
            }
        }
        String from = first;
        return from == null ? List.of() : complete.stream().filter(m -> m.compareTo(from) >= 0).toList();
    }

    /** The months a projection starts from (DC-SCN-3). */
    record BaseSelection(List<String> complete, List<String> base, String profile) {}

    static BaseSelection select(BusinessState s, Assumptions a, List<String> warnings) {
        List<String> complete = activeCompleteMonths(s);
        if (complete.isEmpty()) {
            throw com.inventoryerp.shared.web.ApiException.badRequest(
                    "The baseline has no complete month to project from");
        }
        int n = Math.min(a.base(), complete.size());
        List<String> base = complete.subList(complete.size() - n, complete.size());
        if (n < a.base()) {
            warnings.add("FEW_BASE_MONTHS");
        }
        String profile = a.profileOrDefault();
        if (profile.equals("last_year") && complete.size() < 12) {
            warnings.add("PROFILE_FALLBACK");
            profile = "average";
        }
        return new BaseSelection(complete, List.copyOf(base), profile);
    }

    /**
     * The scenario month by month and account by account, unrounded: {@code accounts} maps an account id to its value
     * in each month (income positive, cost positive, contra revenue negative, as the baseline carries them); the
     * extra lines of the drivers are given per month. Used by the cash-flow projection (DC-CF-3) and by "adopt as
     * budget" (DC-BUD-1); {@link #run} gives the same figures summed and rounded.
     */
    public record Projection(List<String> months, List<String> baseMonths, String profile,
            Map<String, BigDecimal[]> accounts, BigDecimal[] deductions, BigDecimal[] newFixed, BigDecimal[] newIncome,
            List<String> warnings) {}

    public static Projection project(BusinessState s, Assumptions a) {
        ScenarioModel.validate(a, s);
        List<String> warnings = new ArrayList<>();
        BaseSelection sel = select(s, a, warnings);
        YearMonth first = YearMonth.from(s.asOf()).plusMonths(1);
        int h = a.horizon();
        List<String> months = new ArrayList<>();
        Map<String, BigDecimal[]> accounts = new LinkedHashMap<>();
        BigDecimal[] deductions = zeros(h);
        BigDecimal[] newFixed = zeros(h);
        BigDecimal[] newIncome = zeros(h);
        for (int i = 1; i <= h; i++) {
            YearMonth ym = first.plusMonths(i - 1);
            months.add(ym.toString());
            Factors f = factors(a.driversOrEmpty(), i);
            BigDecimal revenue = BigDecimal.ZERO;
            for (AccountLine l : s.accounts()) {
                BigDecimal moved = move(l, baseAmount(l, sel.base(), sel.profile(), ym, sel.complete()), f);
                accounts.computeIfAbsent(l.id(), k -> zeros(h))[i - 1] = moved;
                if (l.section().equals("revenue")) {
                    revenue = revenue.add(moved);
                }
            }
            if (f.deductionPts.signum() != 0) {
                deductions[i - 1] = revenue.multiply(f.deductionPts, MC).divide(HUNDRED, MC).negate();
            }
            for (BigDecimal v : f.newFixed.values()) {
                newFixed[i - 1] = newFixed[i - 1].add(v);
            }
            for (BigDecimal v : f.newIncome.values()) {
                newIncome[i - 1] = newIncome[i - 1].add(v);
            }
        }
        return new Projection(List.copyOf(months), sel.base(), sel.profile(), accounts, deductions, newFixed,
                newIncome, warnings);
    }

    private static BigDecimal[] zeros(int n) {
        BigDecimal[] z = new BigDecimal[n];
        java.util.Arrays.fill(z, BigDecimal.ZERO);
        return z;
    }

    public static Result run(BusinessState s, Assumptions a) {
        ScenarioModel.validate(a, s);
        List<String> warnings = new ArrayList<>();
        BaseSelection sel = select(s, a, warnings);
        List<String> complete = sel.complete();
        List<String> base = sel.base();
        String profile = sel.profile();

        YearMonth first = YearMonth.from(s.asOf()).plusMonths(1);
        int h = a.horizon();
        List<MonthRow> months = new ArrayList<>();
        Map<String, BigDecimal[]> byAccount = new LinkedHashMap<>();
        Map<String, BigDecimal[]> byBehaviour = new TreeMap<>();
        Map<String, BigDecimal> extras = new LinkedHashMap<>();
        Map<String, String[]> extraInfo = new LinkedHashMap<>();
        BigDecimal[] sumBase = new BigDecimal[9];
        BigDecimal[] sumScn = new BigDecimal[9];
        java.util.Arrays.fill(sumBase, BigDecimal.ZERO);
        java.util.Arrays.fill(sumScn, BigDecimal.ZERO);
        BigDecimal[] beBase = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        BigDecimal[] beScn = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};

        for (int i = 1; i <= h; i++) {
            YearMonth ym = first.plusMonths(i - 1);
            Factors f = factors(a.driversOrEmpty(), i);
            Sections b = new Sections();
            Sections c = new Sections();
            for (AccountLine l : s.accounts()) {
                BigDecimal amount = baseAmount(l, base, profile, ym, complete);
                BigDecimal moved = move(l, amount, f);
                b.add(l.section(), amount);
                c.add(l.section(), moved);
                byAccount.computeIfAbsent(l.id(), k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
                byAccount.get(l.id())[0] = byAccount.get(l.id())[0].add(amount);
                byAccount.get(l.id())[1] = byAccount.get(l.id())[1].add(moved);
                if (CostClasses.COST_SECTIONS.contains(l.section()) && !l.section().equals("contra_revenue")) {
                    String beh = l.behaviour();
                    byBehaviour.computeIfAbsent(beh, k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
                    byBehaviour.get(beh)[0] = byBehaviour.get(beh)[0].add(amount);
                    byBehaviour.get(beh)[1] = byBehaviour.get(beh)[1].add(moved);
                    boolean variable = beh.startsWith("variable");
                    beBase[variable ? 1 : 2] = beBase[variable ? 1 : 2].add(amount);
                    beScn[variable ? 1 : 2] = beScn[variable ? 1 : 2].add(moved);
                }
            }
            if (f.deductionPts.signum() != 0) {
                BigDecimal extra = c.revenue.multiply(f.deductionPts, MC).divide(HUNDRED, MC).negate();
                c.add("contra_revenue", extra);
                addExtra(extras, extraInfo, "deductions_pts", "Additional deductions from revenue", "contra_revenue",
                        extra);
            }
            for (Map.Entry<String, BigDecimal> e : f.newFixed.entrySet()) {
                c.add("operating_expense", e.getValue());
                beScn[2] = beScn[2].add(e.getValue());
                addExtra(extras, extraInfo, "new_fixed_cost", e.getKey(), "operating_expense", e.getValue());
            }
            for (Map.Entry<String, BigDecimal> e : f.newIncome.entrySet()) {
                c.add("other_income", e.getValue());
                addExtra(extras, extraInfo, "new_income", e.getKey(), "other_income", e.getValue());
            }
            Pnl pb = round(b.pnl());
            Pnl pc = round(c.pnl());
            months.add(new MonthRow(ym.toString(), pb, pc));
            accumulate(sumBase, pb);
            accumulate(sumScn, pc);
            beBase[0] = beBase[0].add(pb.netRevenue());
            beScn[0] = beScn[0].add(pc.netRevenue());
            beBase[3] = beBase[3].add(pb.otherIncome());
            beScn[3] = beScn[3].add(pc.otherIncome());
        }

        Pnl tb = fromArray(sumBase);
        Pnl ts = fromArray(sumScn);
        Pnl change = diff(ts, tb);
        BigDecimal pct = tb.netProfit().signum() == 0 ? null
                : change.netProfit().multiply(HUNDRED).divide(tb.netProfit().abs(), 1, RoundingMode.HALF_UP);

        List<AccountRow> accountRows = new ArrayList<>();
        for (AccountLine l : s.accounts()) {
            BigDecimal[] v = byAccount.get(l.id());
            accountRows.add(new AccountRow(l.id(), l.code(), l.name(), l.section(), l.behaviour(), m(v[0]), m(v[1]),
                    m(v[1].subtract(v[0]))));
        }
        List<BehaviourRow> behaviours = new ArrayList<>();
        byBehaviour.forEach((k, v) -> behaviours.add(new BehaviourRow(k, m(v[0]), m(v[1]), m(v[1].subtract(v[0])))));
        List<ExtraLine> extraLines = new ArrayList<>();
        extras.forEach((k, v) -> extraLines.add(new ExtraLine(extraInfo.get(k)[0], extraInfo.get(k)[1],
                extraInfo.get(k)[2], m(v))));

        BreakEven be = new BreakEven(perMonth(breakEven(beBase), h), perMonth(breakEven(beScn), h), safety(beBase),
                safety(beScn));
        return new Result("simulated", NAME, VERSION, s.currency(), first.toString(), h, profile, List.copyOf(base),
                months, new Totals(tb, ts, change, pct), behaviours, accountRows, extraLines, be, warnings);
    }

    private static void addExtra(Map<String, BigDecimal> extras, Map<String, String[]> info, String type, String label,
            String section, BigDecimal v) {
        String key = type + "|" + label;
        extras.merge(key, v, BigDecimal::add);
        info.putIfAbsent(key, new String[] {type, label, section});
    }

    /** be = [net revenue, variable costs, fixed costs, other income] summed over the horizon. */
    private static BigDecimal breakEven(BigDecimal[] be) {
        if (be[0].signum() <= 0) {
            return null;
        }
        BigDecimal ratio = BigDecimal.ONE.subtract(be[1].divide(be[0], MC));
        if (ratio.signum() <= 0) {
            return null;
        }
        return be[2].subtract(be[3]).max(BigDecimal.ZERO).divide(ratio, MC);
    }

    private static BigDecimal perMonth(BigDecimal total, int months) {
        return total == null ? null : m(total.divide(BigDecimal.valueOf(months), MC));
    }

    private static BigDecimal safety(BigDecimal[] be) {
        BigDecimal total = breakEven(be);
        if (total == null) {
            return null;
        }
        return be[0].subtract(total).multiply(HUNDRED).divide(be[0], 1, RoundingMode.HALF_UP);
    }

    /** DC-SCN-5: the base amount of an account for projected month {@code ym}. */
    static BigDecimal baseAmount(AccountLine l, List<String> base, String profile, YearMonth ym,
            List<String> complete) {
        if (profile.equals("last_year")) {
            YearMonth same = ym.minusYears(1);
            while (!complete.contains(same.toString()) && same.isAfter(YearMonth.parse(complete.getFirst()))) {
                same = same.minusYears(1);
            }
            return l.monthly().getOrDefault(same.toString(), BigDecimal.ZERO);
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (String mth : base) {
            sum = sum.add(l.monthly().getOrDefault(mth, BigDecimal.ZERO));
        }
        return sum.divide(BigDecimal.valueOf(base.size()), MC);
    }

    /** DC-SCN-6: one account's amount moved by the month's factors. */
    static BigDecimal move(AccountLine l, BigDecimal amount, Factors f) {
        BigDecimal v = switch (l.section()) {
            case "revenue" -> amount.multiply(f.volume, MC).multiply(f.price, MC);
            case "other_income" -> amount;
            default -> switch (l.behaviour()) {
                case "variable_unit" -> amount.multiply(f.volume, MC).multiply(f.unitCost, MC);
                case "variable_revenue" -> amount.multiply(f.volume, MC).multiply(f.price, MC);
                case "step_fixed" -> stepped(amount, l.stepCapacity(), f);
                default -> amount.multiply(f.fixed, MC);
            };
        };
        BigDecimal pct = f.accountPct.get(l.id());
        if (pct != null) {
            v = v.multiply(pct, MC);
        }
        BigDecimal add = f.accountAmount.get(l.id());
        if (add != null) {
            v = v.add(add);
        }
        return v;
    }

    private static BigDecimal stepped(BigDecimal amount, BigDecimal capacity, Factors f) {
        BigDecimal fixed = amount.multiply(f.fixed, MC);
        if (capacity == null || capacity.signum() <= 0) {
            return fixed;
        }
        BigDecimal today = HUNDRED.divide(capacity, 0, RoundingMode.CEILING).max(BigDecimal.ONE);
        BigDecimal needed = HUNDRED.multiply(f.volume, MC).divide(capacity, 0, RoundingMode.CEILING)
                .max(BigDecimal.ONE);
        return fixed.multiply(needed, MC).divide(today, MC);
    }

    /** The drivers' combined factors in projected month {@code i} (1-based). */
    static final class Factors {
        BigDecimal volume = BigDecimal.ONE;
        BigDecimal price = BigDecimal.ONE;
        BigDecimal unitCost = BigDecimal.ONE;
        BigDecimal fixed = BigDecimal.ONE;
        BigDecimal deductionPts = BigDecimal.ZERO;
        final Map<String, BigDecimal> accountPct = new LinkedHashMap<>();
        final Map<String, BigDecimal> accountAmount = new LinkedHashMap<>();
        final Map<String, BigDecimal> newFixed = new LinkedHashMap<>();
        final Map<String, BigDecimal> newIncome = new LinkedHashMap<>();
    }

    /** DC-SCN-2: weight of a driver in month i: 0 before its start, then linear over its ramp, then 1. */
    static BigDecimal weight(Driver d, int i) {
        if (i < d.start()) {
            return BigDecimal.ZERO;
        }
        if (d.ramp() <= 0) {
            return BigDecimal.ONE;
        }
        int step = i - d.start() + 1;
        return step >= d.ramp() ? BigDecimal.ONE
                : BigDecimal.valueOf(step).divide(BigDecimal.valueOf(d.ramp()), MC);
    }

    static Factors factors(List<Driver> drivers, int i) {
        Factors f = new Factors();
        for (Driver d : drivers) {
            BigDecimal w = weight(d, i);
            if (w.signum() == 0) {
                continue;
            }
            BigDecimal factor = BigDecimal.ONE.add(w.multiply(d.value(), MC).divide(HUNDRED, MC));
            BigDecimal amount = w.multiply(d.value(), MC);
            switch (d.type()) {
                case "volume_pct" -> f.volume = f.volume.multiply(factor, MC);
                case "price_pct" -> {
                    f.price = f.price.multiply(factor, MC);
                    if (d.elasticity() != null) {
                        f.volume = f.volume.multiply(pow(factor, d.elasticity()), MC);
                    }
                }
                case "unit_cost_pct" -> f.unitCost = f.unitCost.multiply(factor, MC);
                case "fixed_cost_pct" -> f.fixed = f.fixed.multiply(factor, MC);
                case "deductions_pts" -> f.deductionPts = f.deductionPts.add(amount);
                case "account_pct" -> f.accountPct.merge(d.accountId(), factor, (x, y) -> x.multiply(y, MC));
                case "account_amount" -> f.accountAmount.merge(d.accountId(), amount, BigDecimal::add);
                case "new_fixed_cost" -> f.newFixed.merge(d.label().trim(), amount, BigDecimal::add);
                case "new_income" -> f.newIncome.merge(d.label().trim(), amount, BigDecimal::add);
                default -> throw new IllegalStateException(d.type());
            }
        }
        return f;
    }

    /**
     * x^e for a positive x, reproducible on every platform ({@link StrictMath}), to 12 significant digits. Shared with
     * the pricing engine.
     */
    static BigDecimal pow(BigDecimal x, BigDecimal e) {
        if (x.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        double r = StrictMath.pow(x.doubleValue(), e.doubleValue());
        return new BigDecimal(r, new MathContext(12, RoundingMode.HALF_UP));
    }

    private static final class Sections {
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal contra = BigDecimal.ZERO;
        BigDecimal otherIncome = BigDecimal.ZERO;
        BigDecimal cogs = BigDecimal.ZERO;
        BigDecimal opex = BigDecimal.ZERO;
        BigDecimal otherExpense = BigDecimal.ZERO;

        void add(String section, BigDecimal v) {
            switch (section) {
                case "revenue" -> revenue = revenue.add(v);
                case "contra_revenue" -> contra = contra.add(v);
                case "other_income" -> otherIncome = otherIncome.add(v);
                case "cogs" -> cogs = cogs.add(v);
                case "operating_expense" -> opex = opex.add(v);
                default -> otherExpense = otherExpense.add(v);
            }
        }

        Pnl pnl() {
            BigDecimal net = revenue.add(contra);
            BigDecimal gp = net.subtract(cogs);
            BigDecimal np = gp.add(otherIncome).subtract(opex).subtract(otherExpense);
            return new Pnl(revenue, contra, net, otherIncome, cogs, gp, opex, otherExpense, np);
        }
    }

    private static void accumulate(BigDecimal[] sum, Pnl p) {
        BigDecimal[] v = toArray(p);
        for (int k = 0; k < v.length; k++) {
            sum[k] = sum[k].add(v[k]);
        }
    }

    private static BigDecimal[] toArray(Pnl p) {
        return new BigDecimal[] {p.revenue(), p.contraRevenue(), p.netRevenue(), p.otherIncome(), p.cogs(),
            p.grossProfit(), p.operatingExpense(), p.otherExpense(), p.netProfit()};
    }

    private static Pnl fromArray(BigDecimal[] v) {
        return new Pnl(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8]);
    }

    private static Pnl diff(Pnl a, Pnl b) {
        BigDecimal[] x = toArray(a);
        BigDecimal[] y = toArray(b);
        BigDecimal[] out = new BigDecimal[x.length];
        for (int k = 0; k < x.length; k++) {
            out[k] = x[k].subtract(y[k]);
        }
        return fromArray(out);
    }

    /**
     * Rounds every section to cents; net revenue, gross and net profit are recomputed from the rounded parts so a
     * statement always adds up.
     */
    static Pnl round(Pnl p) {
        BigDecimal rev = m(p.revenue());
        BigDecimal contra = m(p.contraRevenue());
        BigDecimal oi = m(p.otherIncome());
        BigDecimal cogs = m(p.cogs());
        BigDecimal opex = m(p.operatingExpense());
        BigDecimal oe = m(p.otherExpense());
        BigDecimal net = rev.add(contra);
        BigDecimal gp = net.subtract(cogs);
        return new Pnl(rev, contra, net, oi, cogs, gp, opex, oe, gp.add(oi).subtract(opex).subtract(oe));
    }

    static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
