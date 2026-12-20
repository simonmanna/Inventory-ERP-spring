package com.inventoryerp.reporting.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiUnit;
import com.inventoryerp.reporting.application.OpenItems.Item;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.reporting.spi.ReportPeriod;
import com.inventoryerp.reporting.spi.ReportRequest;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Overdue debt for the performance module (docs/spec/performance.md section 8): the customer documents of the ageing
 * report that are past their due date on the last day, in base currency.
 */
@Component
class ReceivableKpiSource implements KpiSource {

    static final String OVERDUE = "finance.overdue_debt";

    private final JdbcClient jdbc;
    private final OpenItems open;

    ReceivableKpiSource(JdbcClient jdbc, OpenItems open) {
        this.jdbc = jdbc;
        this.open = open;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        return List.of(new KpiDescriptor(OVERDUE, "finance", "Overdue debt", "Customer invoices past their due date that"
                + " are still open on the last day. An invoice without a due date is due on its own date, as in the ageing"
                + " report.", KpiMethod.CLOSING, KpiUnit.MONEY, true, true, true, Set.of(KpiFilter.BRANCH), Set.of(), "week",
                Set.of(Permissions.REPORT__AR), "AR Aging Summary", "/reports/library/ar.aging-summary"));
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        String branch = q.filter(KpiFilter.BRANCH);
        ReportRequest request = branch == null ? ReportRequest.empty()
                : ReportRequest.empty().withBranches(List.of(branch));
        ReportContext ctx = new ReportContext(TenantContext.organizationId(), null, request, BusinessZone.get(),
                new ReportPeriod("current", q.to().toString(), q.to(), q.to()), List.of(), false, false, false, BusinessZone.today(), q.to());
        List<Item> overdue = open.at(ctx, "AR", q.to()).stream()
                .filter(i -> ReceivablesPayablesReports.days(i, q.to(), "DUE_DATE") > 0).toList();
        Map<String, String> salespeople = salespeople(overdue);
        Map<String, KpiParts> out = new LinkedHashMap<>();
        for (KpiOwner o : q.owners()) {
            // a salesperson without a login is stored by their employee id
            Set<String> own = new HashSet<>(o.userIds());
            own.addAll(o.employeeIds());
            out.put(o.key(), KpiParts.of(overdue.stream()
                    .filter(i -> o.wholeCompany() || own.contains(salespeople.get(i.id()))).map(Item::baseResidual)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)));
        }
        return out;
    }

    /** Who each document belongs to, as in the sales figures: its salesperson, its order's owner, the customer's. */
    private Map<String, String> salespeople(List<Item> items) {
        Map<String, String> out = new HashMap<>();
        String[] ids = items.stream().map(Item::id).toArray(String[]::new);
        String org = TenantContext.organizationId();
        jdbc.sql("""
                        SELECT d.id, COALESCE(d."salespersonId", so."ownerId", rso."ownerId", p."salespersonId") AS sp
                          FROM "Document" d
                          LEFT JOIN "Partner" p ON p.id = d."partnerId"
                          LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
                          LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
                          LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
                         WHERE d.id = ANY(?) AND d."organizationId" = ?
                        UNION ALL
                        SELECT v.id, COALESCE(u.id, p."salespersonId")
                          FROM "Invoice" v
                          LEFT JOIN "Partner" p ON p.id = v."partnerId"
                          LEFT JOIN "User" u ON u.id = v."waiterId"
                         WHERE v.id = ANY(?) AND v."organizationId" = ?""").params(ids, org, ids, org)
                .query((rs, n) -> out.put(rs.getString("id"), rs.getString("sp"))).list();
        return out;
    }
}
