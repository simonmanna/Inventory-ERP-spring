package com.inventoryerp.expenses.application;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Department spending for the performance module (docs/spec/performance.md section 8). */
@Component
class ExpenseKpiSource implements KpiSource {

    static final String SPENDING = "finance.department_spending";

    private final ExpenseReportService reports;

    ExpenseKpiSource(ExpenseReportService reports) {
        this.reports = reports;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        Set<KpiFilter> department = Set.of(KpiFilter.DEPARTMENT);
        return List.of(new KpiDescriptor(SPENDING, "finance", "Department spending", "Expenses recorded for a department,"
                + " tax included.", KpiMethod.SUM, KpiUnit.MONEY, true, false, true, department, department, "week",
                Set.of(Permissions.EXPENSE__READ), "Expense Analysis by department", "/expenses/reports"));
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        KpiParts spent = KpiParts.of(reports.departmentSpending(q.filter(KpiFilter.DEPARTMENT), q.from(), q.to()));
        return q.owners().stream().collect(Collectors.toMap(KpiOwner::key, o -> spent));
    }
}
