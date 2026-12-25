package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.reporting.application.LedgerAggregator.AccountInfo;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Decision Center overview (DC-OV-1..7): where the business stands, from the books only. Every figure is an
 * actual ({@code kind = actual}); comparisons use complete months, never the running month against a whole one.
 * Financial blocks need {@code decision:finance}; without it only data quality and structure are sent (DC-SEC-2).
 */
@Service
public class OverviewService {

    /** A figure with its comparison values; {@code change} is in % of the comparison, null when it is zero. */
    public record Kpi(String key, String label, String unit, BigDecimal value, BigDecimal previous,
            BigDecimal changePct, BigDecimal lastYear, BigDecimal changeVsLastYearPct) {}

    /** One month of the trend. */
    public record TrendPoint(String month, boolean partial, BigDecimal netRevenue, BigDecimal grossProfit,
            BigDecimal netProfit) {}

    /** One branch in the last complete month. */
    public record BranchRow(String branchId, String name, BigDecimal netRevenue, BigDecimal netProfit,
            BigDecimal netMarginPct) {}

    /** Actual against the budget of the last complete month, null without a budget. */
    public record BudgetBlock(String budgetId, String budgetName, String month, BigDecimal actualNetRevenue,
            BigDecimal budgetNetRevenue, BigDecimal actualExpenses, BigDecimal budgetExpenses,
            BigDecimal actualNetProfit, BigDecimal budgetNetProfit) {}

    /** An account that moved most between the two last complete months. */
    public record Mover(String accountId, String code, String name, String section, BigDecimal previous,
            BigDecimal current, BigDecimal change) {}

    public record Overview(String kind, LocalDate asOf, String currency, String lastCompleteMonth,
            String priorMonth, boolean financeVisible, List<Kpi> kpis, List<Kpi> balances, List<TrendPoint> trend,
            List<BranchRow> branches, BudgetBlock budget, List<Mover> movers, DataQuality dataQuality) {}

    private final BaselineService baselines;
    private final DataQualityService quality;
    private final DcSettingsService settings;
    private final LedgerFacts facts;

    OverviewService(BaselineService baselines, DataQualityService quality, DcSettingsService settings,
            LedgerFacts facts) {
        this.baselines = baselines;
        this.quality = quality;
        this.settings = settings;
        this.facts = facts;
    }

    @Transactional(readOnly = true)
    public Overview overview() {
        DcSettingsService.Settings set = settings.get();
        BusinessState s = baselines.build(null, set.historyMonths(), List.of());
        DataQuality q = quality.evaluate(s, s.asOf(), set.staleDays());
        List<String> months = s.months();
        String last = months.size() >= 2 ? months.get(months.size() - 2) : null;
        String prior = months.size() >= 3 ? months.get(months.size() - 3) : null;
        if (!TenantContext.has(Permissions.DECISION__FINANCE)) {
            return new Overview("actual", s.asOf(), s.currency(), last, prior, false, List.of(), List.of(),
                    List.of(), List.of(), null, List.of(), q);
        }
        String lastYear = last == null ? null : LocalDate.parse(last + "-01").minusYears(1).toString().substring(0, 7);
        Pnl cur = last == null ? LedgerFacts.emptyPnl() : s.pnl().get(last);
        Pnl prev = prior == null ? null : s.pnl().get(prior);
        Pnl ly = lastYear == null ? null : s.pnl().get(lastYear);

        List<Kpi> kpis = new ArrayList<>();
        kpis.add(kpi("netRevenue", "Net revenue", "money", cur.netRevenue(), v(prev, Pnl::netRevenue), v(ly,
                Pnl::netRevenue)));
        kpis.add(kpi("grossProfit", "Gross profit", "money", cur.grossProfit(), v(prev, Pnl::grossProfit), v(ly,
                Pnl::grossProfit)));
        kpis.add(kpi("grossMargin", "Gross margin", "percent", pct(cur.grossProfit(), cur.netRevenue()),
                prev == null ? null : pct(prev.grossProfit(), prev.netRevenue()), ly == null ? null
                        : pct(ly.grossProfit(), ly.netRevenue())));
        kpis.add(kpi("operatingExpense", "Operating expenses", "money", cur.operatingExpense(), v(prev,
                Pnl::operatingExpense), v(ly, Pnl::operatingExpense)));
        kpis.add(kpi("netProfit", "Net profit", "money", cur.netProfit(), v(prev, Pnl::netProfit), v(ly,
                Pnl::netProfit)));
        kpis.add(kpi("netMargin", "Net margin", "percent", pct(cur.netProfit(), cur.netRevenue()), prev == null
                ? null : pct(prev.netProfit(), prev.netRevenue()), ly == null ? null : pct(ly.netProfit(),
                ly.netRevenue())));

        List<Kpi> balances = new ArrayList<>();
        balances.add(kpi("cash", "Cash and bank", "money", s.cash().balance(), null, null));
        balances.add(kpi("receivables", "Receivables", "money", s.receivables().total(), null, null));
        BigDecimal overdue = s.receivables().aging().days1to30().add(s.receivables().aging().days31to60())
                .add(s.receivables().aging().days61to90()).add(s.receivables().aging().over90());
        balances.add(kpi("overdueReceivables", "Overdue receivables", "money", overdue, null, null));
        balances.add(kpi("payables", "Payables", "money", s.payables().total(), null, null));
        balances.add(kpi("stockValue", "Stock value", "money", s.stock().value(), null, null));
        balances.add(kpi("runwayMonths", "Cash runway (months)", "months", runway(s), null, null));

        List<TrendPoint> trend = new ArrayList<>();
        for (int i = 0; i < months.size(); i++) {
            Pnl p = s.pnl().get(months.get(i));
            trend.add(new TrendPoint(months.get(i), i == months.size() - 1, p.netRevenue(), p.grossProfit(),
                    p.netProfit()));
        }

        List<BranchRow> branches = new ArrayList<>();
        if (last != null) {
            Map<String, String> names = new java.util.HashMap<>();
            s.branches().forEach(b -> names.put(b.id(), b.name()));
            for (Map.Entry<String, Map<String, Pnl>> e : s.pnlByBranch().entrySet()) {
                Pnl p = e.getValue().get(last);
                if (p == null) {
                    continue;
                }
                branches.add(new BranchRow(e.getKey().isEmpty() ? null : e.getKey(), e.getKey().isEmpty()
                        ? "No branch" : names.getOrDefault(e.getKey(), e.getKey()), p.netRevenue(), p.netProfit(),
                        pct(p.netProfit(), p.netRevenue())));
            }
            branches.sort(Comparator.comparing(BranchRow::netRevenue).reversed());
        }

        return new Overview("actual", s.asOf(), s.currency(), last, prior, true, kpis, balances, trend, branches,
                last == null ? null : budget(s, last), last == null || prior == null ? List.of() : movers(s, last,
                prior), q);
    }

    /** DC-OV-5: actual against the budget of one month, through the statements' budget figures. */
    private BudgetBlock budget(BusinessState s, String month) {
        LocalDate from = LocalDate.parse(month + "-01");
        LocalDate to = from.plusMonths(1).minusDays(1);
        Map<String, Object> b = facts.budgetOf(from, to, s.branchScope());
        if (b == null) {
            return null;
        }
        Map<String, AccountInfo> accounts = facts.accounts(DcDb.org());
        Pnl budget = LedgerFacts.pnl(facts.budget(from, to, s.branchScope(), accounts), accounts);
        Pnl actual = s.pnl().get(month);
        return new BudgetBlock((String) b.get("id"), (String) b.get("name"), month, actual.netRevenue(),
                budget.netRevenue(), expenses(actual), expenses(budget), actual.netProfit(), budget.netProfit());
    }

    private static BigDecimal expenses(Pnl p) {
        return p.cogs().add(p.operatingExpense()).add(p.otherExpense());
    }

    /** DC-OV-6: the five accounts whose amount changed most between the two last complete months. */
    static List<Mover> movers(BusinessState s, String last, String prior) {
        List<Mover> out = new ArrayList<>();
        for (AccountLine a : s.accounts()) {
            BigDecimal c = a.monthly().getOrDefault(last, BigDecimal.ZERO);
            BigDecimal p = a.monthly().getOrDefault(prior, BigDecimal.ZERO);
            BigDecimal d = c.subtract(p);
            if (d.signum() != 0) {
                out.add(new Mover(a.id(), a.code(), a.name(), a.section(), LedgerFacts.m(p), LedgerFacts.m(c),
                        LedgerFacts.m(d)));
            }
        }
        out.sort(Comparator.comparing((Mover m) -> m.change().abs()).reversed().thenComparing(Mover::code));
        return out.size() > 5 ? List.copyOf(out.subList(0, 5)) : out;
    }

    /**
     * DC-OV-4: months the cash would last at the average net loss of the last three complete months; null when the
     * business made a profit on average (no burn) or there is no history. A proxy based on profit, not on cash flow.
     */
    static BigDecimal runway(BusinessState s) {
        List<String> months = s.months();
        if (months.size() < 4) {
            return null;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (String m : months.subList(months.size() - 4, months.size() - 1)) {
            sum = sum.add(s.pnl().get(m).netProfit());
        }
        BigDecimal avg = sum.divide(BigDecimal.valueOf(3), 6, RoundingMode.HALF_UP);
        if (avg.signum() >= 0 || s.cash().balance().signum() <= 0) {
            return null;
        }
        return s.cash().balance().divide(avg.negate(), 1, RoundingMode.HALF_UP);
    }

    static Kpi kpi(String key, String label, String unit, BigDecimal value, BigDecimal previous,
            BigDecimal lastYear) {
        return new Kpi(key, label, unit, value, previous, change(value, previous), lastYear, change(value, lastYear));
    }

    /** % change from {@code base} to {@code value}; null when either is missing or the base is zero. */
    static BigDecimal change(BigDecimal value, BigDecimal base) {
        if (value == null || base == null || base.signum() == 0) {
            return null;
        }
        return value.subtract(base).multiply(BigDecimal.valueOf(100)).divide(base.abs(), 1, RoundingMode.HALF_UP);
    }

    static BigDecimal pct(BigDecimal part, BigDecimal whole) {
        if (part == null || whole == null || whole.signum() == 0) {
            return null;
        }
        return part.multiply(BigDecimal.valueOf(100)).divide(whole, 1, RoundingMode.HALF_UP);
    }

    private static BigDecimal v(Pnl p, java.util.function.Function<Pnl, BigDecimal> f) {
        return p == null ? null : f.apply(p);
    }
}
