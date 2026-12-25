package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.PlanningModel.ExpansionAssumptions;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/**
 * Expansion and investment appraisal (ADR-S107 DC-EXP): monthly revenue, contribution, fixed cost, profit, working
 * capital and cash of one project, with break-even month, payback month, largest cash need, return on investment,
 * NPV and IRR. Pure: no database, no clock. Before tax.
 */
public final class ExpansionEngine {

    public static final String NAME = "expansion";
    public static final String VERSION = "expansion-1";

    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private ExpansionEngine() {}

    public record MonthRow(int index, String month, BigDecimal revenue, BigDecimal contribution, BigDecimal fixedCost,
            BigDecimal profit, BigDecimal workingCapital, BigDecimal investment, BigDecimal cash,
            BigDecimal cumulative) {}

    public record Metrics(BigDecimal investment, BigDecimal totalRevenue, BigDecimal totalProfit, BigDecimal netCash,
            BigDecimal maxCashNeed, Integer breakEvenMonth, Integer paybackMonth, BigDecimal roiPct, BigDecimal npv,
            BigDecimal irrPct, BigDecimal discountRatePct, BigDecimal fullMonthProfit) {}

    public record Result(String kind, String engine, String engineVersion, String currency, String type, String label,
            String firstMonth, int horizonMonths, List<MonthRow> months, Metrics metrics, List<String> warnings) {}

    /**
     * DC-EXP-2: revenue of month i = monthlyRevenue × ramp × growth; ramp = 0 before {@code startMonth}, then
     * rampStart + (1 − rampStart) × k ÷ rampMonths for k = i − startMonth below rampMonths, then 1; growth =
     * (1 + g_m)^(k − rampMonths) after the ramp, g_m = (1 + growthPct)^(1/12) − 1.
     */
    static BigDecimal rampFactor(ExpansionAssumptions a, int i) {
        if (i < a.start()) {
            return BigDecimal.ZERO;
        }
        int k = i - a.start();
        int ramp = a.ramp();
        if (ramp == 0 || k >= ramp) {
            return BigDecimal.ONE;
        }
        BigDecimal rs = a.rampStartPct() == null ? BigDecimal.ZERO : a.rampStartPct().divide(HUNDRED, MC);
        return rs.add(BigDecimal.ONE.subtract(rs).multiply(BigDecimal.valueOf(k)).divide(BigDecimal.valueOf(ramp), MC));
    }

    public static Result run(BusinessState s, ExpansionAssumptions a, BigDecimal companyDiscountRate) {
        PlanningModel.validate(a);
        List<String> warnings = new ArrayList<>();
        int h = a.horizon();
        BigDecimal rate = a.discountRatePct() != null ? a.discountRatePct().divide(HUNDRED, MC)
                : companyDiscountRate == null ? BigDecimal.ZERO : companyDiscountRate;
        BigDecimal gm = a.grossMarginPct().divide(HUNDRED, MC);
        BigDecimal wcPct = a.workingCapitalPct() == null ? BigDecimal.ZERO : a.workingCapitalPct().divide(HUNDRED, MC);
        BigDecimal fixed = a.monthlyFixedCost() == null ? BigDecimal.ZERO : a.monthlyFixedCost();
        BigDecimal residual = a.residualValue() == null ? BigDecimal.ZERO : a.residualValue();
        BigDecimal growthMonthly = a.growthPct() == null || a.growthPct().signum() == 0 ? BigDecimal.ZERO
                : ScenarioEngine.pow(BigDecimal.ONE.add(a.growthPct().divide(HUNDRED, MC)),
                        BigDecimal.ONE.divide(BigDecimal.valueOf(12), MC)).subtract(BigDecimal.ONE);
        YearMonth first = YearMonth.from(s.asOf()).plusMonths(1);

        List<MonthRow> rows = new ArrayList<>();
        BigDecimal prevWc = BigDecimal.ZERO;
        BigDecimal cumulative = BigDecimal.ZERO;
        BigDecimal low = BigDecimal.ZERO;
        BigDecimal totalRevenue = BigDecimal.ZERO;
        BigDecimal totalProfit = BigDecimal.ZERO;
        BigDecimal[] cash = new BigDecimal[h + 1];
        for (int i = 1; i <= h; i++) {
            BigDecimal f = rampFactor(a, i);
            int afterRamp = i - a.start() - a.ramp();
            if (f.signum() > 0 && afterRamp > 0 && growthMonthly.signum() != 0) {
                f = f.multiply(BigDecimal.ONE.add(growthMonthly).pow(afterRamp, MC), MC);
            }
            BigDecimal revenue = m(a.monthlyRevenue().multiply(f, MC));
            BigDecimal contribution = m(revenue.multiply(gm, MC));
            BigDecimal fx = i >= a.start() ? m(fixed) : m(BigDecimal.ZERO);
            BigDecimal profit = contribution.subtract(fx);
            BigDecimal wc = m(revenue.multiply(wcPct, MC));
            BigDecimal invest = i == a.investAt() ? m(a.investment()) : m(BigDecimal.ZERO);
            BigDecimal c = profit.subtract(wc.subtract(prevWc)).subtract(invest);
            if (i == h) {
                c = c.add(m(residual)).add(wc);
            }
            prevWc = wc;
            cumulative = cumulative.add(c);
            low = low.min(cumulative);
            totalRevenue = totalRevenue.add(revenue);
            totalProfit = totalProfit.add(profit);
            cash[i] = c;
            rows.add(new MonthRow(i, first.plusMonths(i - 1L).toString(), revenue, contribution, fx, profit, wc,
                    invest, c, cumulative));
        }

        Integer breakEven = null;
        for (int i = h; i >= a.start(); i--) {
            if (rows.get(i - 1).profit().signum() < 0) {
                break;
            }
            breakEven = i;
        }
        Integer payback = null;
        boolean wasNegative = false;
        for (MonthRow r : rows) {
            if (r.cumulative().signum() < 0) {
                wasNegative = true;
                payback = null;
            } else if (wasNegative && payback == null) {
                payback = r.index();
            }
        }
        if (breakEven == null) {
            warnings.add("NO_BREAK_EVEN");
        }
        if (payback == null && a.investment().signum() > 0) {
            warnings.add("NO_PAYBACK");
        }
        BigDecimal invest = m(a.investment());
        BigDecimal roi = invest.signum() == 0 ? null
                : cumulative.multiply(HUNDRED).divide(invest, 1, RoundingMode.HALF_UP);
        BigDecimal rm = monthlyRate(rate);
        BigDecimal npv = m(npv(cash, a.investAt(), invest, rm));
        BigDecimal irr = irr(cash, a.investAt(), invest);
        if (irr == null) {
            warnings.add("NO_IRR");
        }
        BigDecimal full = m(a.monthlyRevenue().multiply(gm, MC).subtract(fixed));
        Metrics metrics = new Metrics(invest, totalRevenue, totalProfit, cumulative, low.negate().max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP), breakEven, payback, roi, npv, irr,
                rate.multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP), full);
        return new Result("simulated", NAME, VERSION, s.currency(), a.type(), a.label(), first.toString(), h, rows,
                metrics, warnings);
    }

    /** (1 + annual)^(1/12) − 1. */
    static BigDecimal monthlyRate(BigDecimal annual) {
        if (annual.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return ScenarioEngine.pow(BigDecimal.ONE.add(annual), BigDecimal.ONE.divide(BigDecimal.valueOf(12), MC))
                .subtract(BigDecimal.ONE);
    }

    /**
     * DC-EXP-3: the investment is paid at the start of its month (t = month − 1), every other flow at the end of its
     * month (t = month).
     */
    static BigDecimal npv(BigDecimal[] cash, int investAt, BigDecimal investment, BigDecimal rm) {
        BigDecimal base = BigDecimal.ONE.add(rm);
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = 1; i < cash.length; i++) {
            BigDecimal operating = i == investAt ? cash[i].add(investment) : cash[i];
            sum = sum.add(operating.divide(base.pow(i, MC), MC));
        }
        return sum.subtract(investment.divide(base.pow(investAt - 1, MC), MC));
    }

    /**
     * DC-EXP-4: monthly IRR by bisection between −99 % and +100 % a month (60 halvings), annualised as (1 + r)^12 − 1
     * to 0.1 %; null when the NPV does not change sign in that range.
     */
    static BigDecimal irr(BigDecimal[] cash, int investAt, BigDecimal investment) {
        double lo = -0.99;
        double hi = 1.0;
        double flo = npvDouble(cash, investAt, investment.doubleValue(), lo);
        double fhi = npvDouble(cash, investAt, investment.doubleValue(), hi);
        if (Double.isNaN(flo) || Double.isNaN(fhi) || flo * fhi > 0) {
            return null;
        }
        for (int k = 0; k < 60; k++) {
            double mid = (lo + hi) / 2;
            double fm = npvDouble(cash, investAt, investment.doubleValue(), mid);
            if (fm == 0) {
                lo = mid;
                hi = mid;
                break;
            }
            if (flo * fm < 0) {
                hi = mid;
            } else {
                lo = mid;
                flo = fm;
            }
        }
        double r = (lo + hi) / 2;
        double annual = StrictMath.pow(1 + r, 12) - 1;
        if (Double.isInfinite(annual) || Double.isNaN(annual)) {
            return null;
        }
        return BigDecimal.valueOf(annual * 100).setScale(1, RoundingMode.HALF_UP);
    }

    private static double npvDouble(BigDecimal[] cash, int investAt, double investment, double r) {
        double sum = 0;
        for (int i = 1; i < cash.length; i++) {
            double operating = i == investAt ? cash[i].doubleValue() + investment : cash[i].doubleValue();
            sum += operating / StrictMath.pow(1 + r, i);
        }
        return sum - investment / StrictMath.pow(1 + r, investAt - 1);
    }

    static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
