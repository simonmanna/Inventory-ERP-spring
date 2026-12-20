package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.application.BudgetService.ExpenseUse;
import com.inventoryerp.accounting.application.BudgetService.Plan;
import com.inventoryerp.accounting.application.FinancialReportsService.Pnl;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiTarget;
import com.inventoryerp.performance.spi.KpiTargetQuery;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The ledger figures of the performance module (docs/spec/performance.md section 8). The ledger knows no salesperson, so
 * they measure the whole company, one cost centre with everything below it, or one budget.
 */
@Component
class FinanceKpiSource implements KpiSource {

    static final String REVENUE = "finance.revenue";
    static final String EXPENSES = "finance.expenses";
    static final String NET_PROFIT = "finance.net_profit";
    static final String BUDGET_VARIANCE = "finance.budget_variance";
    static final String BUDGET_USED = "finance.budget_used";

    private final FinancialReportsService reports;
    private final CostCenterReportService costCenters;
    private final BudgetService budgets;

    FinanceKpiSource(FinancialReportsService reports, CostCenterReportService costCenters, BudgetService budgets) {
        this.reports = reports;
        this.costCenters = costCenters;
        this.budgets = budgets;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        return List.of(
                ledger(REVENUE, "Revenue", "Net revenue in the ledger.", KpiMethod.SUM, false),
                ledger(EXPENSES, "Expenses", "Operating expenses in the ledger.", KpiMethod.SUM, true),
                ledger(NET_PROFIT, "Net profit", "All income less all costs in the ledger.", KpiMethod.DIFFERENCE, false),
                budget(BUDGET_VARIANCE, "Budget variance", "Budget less actual on the expense accounts of a budget. With"
                        + " target 0 it is met or not; use \"Budget used\" for a graded result.", KpiMethod.DIFFERENCE,
                        KpiUnit.MONEY, false),
                budget(BUDGET_USED, "Budget used", "Actual as a share of the budget on its expense accounts. The target is"
                        + " usually 100%.", KpiMethod.RATIO, KpiUnit.PERCENT, true));
    }

    private static KpiDescriptor ledger(String key, String name, String description, KpiMethod method, boolean lower) {
        return new KpiDescriptor(key, "finance", name, description, method, KpiUnit.MONEY, lower, false, true,
                Set.of(KpiFilter.COST_CENTRE), Set.of(), "week", Set.of(Permissions.REPORT__ACCOUNTING), "Profit & Loss",
                "/profit-and-loss");
    }

    private static KpiDescriptor budget(String key, String name, String description, KpiMethod method, KpiUnit unit,
            boolean lower) {
        Set<KpiFilter> filter = Set.of(KpiFilter.BUDGET);
        return new KpiDescriptor(key, "finance", name, description, method, unit, lower, false, true, filter, filter,
                "month", Set.of(Permissions.BUDGET__READ), "Budget vs Actual", "/budgets");
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        KpiParts parts = switch (q.key()) {
            case REVENUE -> KpiParts.of(sections(q).netRevenue());
            case EXPENSES -> KpiParts.of(sections(q).expense());
            case NET_PROFIT -> {
                Pnl p = sections(q);
                yield KpiParts.of(p.netRevenue().add(p.otherIncome()), p.cogs().add(p.expense()).add(p.otherExpense()));
            }
            case BUDGET_VARIANCE, BUDGET_USED -> {
                ExpenseUse use = budgets.expenseUse(q.filter(KpiFilter.BUDGET), q.from(), q.to());
                yield use == null ? null : BUDGET_VARIANCE.equals(q.key()) ? KpiParts.of(use.budget(), use.actual())
                        : KpiParts.of(use.actual(), use.budget());
            }
            default -> throw new IllegalArgumentException("Unknown finance KPI " + q.key());
        };
        Map<String, KpiParts> out = new LinkedHashMap<>();
        if (parts != null) {
            q.owners().stream().map(KpiOwner::key).forEach(k -> out.put(k, parts));
        }
        return out;
    }

    /** LIF-11: what an approved budget plans for the same months, with the same cost centre, in the sections of the KPI. */
    @Override
    public List<KpiTarget> targets(KpiTargetQuery q) {
        boolean wholeMonths = q.from().getDayOfMonth() == 1 && q.to().plusDays(1).getDayOfMonth() == 1;
        if (!wholeMonths || !Set.of(REVENUE, EXPENSES, NET_PROFIT).contains(q.key())) {
            return List.of();
        }
        return budgets.approvedPlans(YearMonth.from(q.from()), YearMonth.from(q.to()), q.filter(KpiFilter.COST_CENTRE))
                .stream().map(p -> new KpiTarget(KpiTarget.BUDGET, p.id(), p.name(), planned(q.key(), p),
                        Permissions.BUDGET__READ))
                .filter(t -> t.amount().signum() != 0).toList();
    }

    private static BigDecimal planned(String key, Plan p) {
        BigDecimal revenue = p.section("revenue").subtract(p.section("contra_revenue"));
        return switch (key) {
            case REVENUE -> revenue;
            case EXPENSES -> p.section("operating_expense");
            default -> revenue.add(p.section("other_income")).subtract(p.section("cogs"))
                    .subtract(p.section("operating_expense")).subtract(p.section("other_expense"));
        };
    }

    private Pnl sections(KpiQuery q) {
        String costCentre = q.filter(KpiFilter.COST_CENTRE);
        return costCentre == null ? reports.sections(q.from().toString(), q.to().toString())
                : costCenters.sections(q.from(), q.to(), costCentre);
    }
}
