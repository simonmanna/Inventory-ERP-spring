package com.inventoryerp.procurement.application;

import static com.inventoryerp.procurement.application.ProcurementSql.org;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiShare;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The purchasing figures of the performance module (docs/spec/performance.md section 8). An order and its receipts belong
 * to the person who created the order.
 */
@Component
class ProcurementKpiSource implements KpiSource {

    static final String PROCESSING = "purchasing.order_processing_time";
    static final String ON_TIME = "purchasing.supplier_on_time";

    private final JdbcClient jdbc;

    ProcurementKpiSource(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        Set<KpiFilter> branch = Set.of(KpiFilter.BRANCH);
        Set<String> read = Set.of(Permissions.PROCUREMENT__PURCHASE_ORDER__READ);
        return List.of(
                new KpiDescriptor(PROCESSING, "purchasing", "Order processing time", "Calendar days from the approval of the"
                        + " purchase request to sending the order. When no sending date is recorded, the day of its"
                        + " approval counts, or the day it was raised if it needed none. Orders without a request are left"
                        + " out.", KpiMethod.AVERAGE, KpiUnit.DAYS, true, true, true,
                        branch, Set.of(), "week", read, "Purchase orders", "/procurement/purchase-orders"),
                new KpiDescriptor(ON_TIME, "purchasing", "Supplier on time", "Receipts on or before the expected date as a"
                        + " share of all receipts whose order has one.", KpiMethod.RATIO, KpiUnit.PERCENT, false, true,
                        true, branch, Set.of(), "week", read, "Supplier Performance", "/procurement/supplier-performance"));
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        String sql = switch (q.key()) {
            case PROCESSING -> """
                    SELECT po."createdBy", sum(GREATEST(company_day(COALESCE(po."sentAt", po."approvedAt", po."createdAt"))
                                                        - company_day(pr."approvedAt"), 0)), count(*)
                      FROM "PurchaseOrder" po
                      JOIN "PurchaseRequest" pr ON pr.id = po."requestId" AND pr."organizationId" = po."organizationId"
                     WHERE po."organizationId" = :org AND po."deletedAt" IS NULL AND pr."approvedAt" IS NOT NULL
                       AND po.status::text NOT IN ('draft', 'cancelled')
                       AND company_between(COALESCE(po."sentAt", po."approvedAt", po."createdAt"), :from, :until)""";
            case ON_TIME -> "SELECT po.\"createdBy\", " + SupplierPerformanceService.ON_TIME + ", "
                    + SupplierPerformanceService.DATED + SupplierPerformanceService.RECEIPTS
                    + " AND company_between(r.\"receivedAt\", :from, :until)";
            default -> throw new IllegalArgumentException("Unknown purchasing KPI " + q.key());
        };
        List<KpiShare> shares = jdbc.sql(sql + " AND (:branch::text IS NULL OR po.\"branchId\" = :branch) GROUP BY 1")
                .param("org", org()).param("from", q.from()).param("until", q.to().plusDays(1))
                .param("branch", q.filter(KpiFilter.BRANCH))
                .query((rs, n) -> new KpiShare(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3))).list();
        return KpiShare.perOwner(q.owners(), shares, true);
    }
}
