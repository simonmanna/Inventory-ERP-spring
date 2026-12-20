package com.inventoryerp.inventory.application;

import com.inventoryerp.accounting.application.InventoryValuationService;
import com.inventoryerp.accounting.application.InventoryValuationService.Turnover;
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
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The stock figures of the performance module (docs/spec/performance.md section 8). Stock belongs to nobody, so both
 * measure the company, a branch or a category.
 */
@Component
class InventoryKpiSource implements KpiSource {

    static final String TURNOVER = "stock.turnover";
    static final String COUNTS = "stock.count_accuracy";

    private static final Set<KpiFilter> FILTERS = Set.of(KpiFilter.BRANCH, KpiFilter.CATEGORY);

    private final JdbcClient jdbc;
    private final InventoryValuationService valuation;

    InventoryKpiSource(JdbcClient jdbc, InventoryValuationService valuation) {
        this.jdbc = jdbc;
        this.valuation = valuation;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        return List.of(
                new KpiDescriptor(TURNOVER, "stock", "Stock turnover", "Cost of the goods issued for sale and production,"
                        + " less what came back, divided by the average of the opening and the closing stock value.",
                        KpiMethod.RATIO, KpiUnit.TIMES, false, false, true, FILTERS, Set.of(), "month",
                        Set.of(Permissions.INVENTORY_VALUATION__READ), "Inventory Valuation", "/inventory-valuation"),
                new KpiDescriptor(COUNTS, "stock", "Count accuracy", "Lines counted without a difference as a share of all"
                        + " lines counted, in submitted stock counts. Opening counts are left out.", KpiMethod.RATIO,
                        KpiUnit.PERCENT, false, false, true, FILTERS, Set.of(), "week",
                        Set.of(Permissions.INVENTORY_COUNT__READ), "Stock counts", "/inventory/count"));
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        KpiParts parts = switch (q.key()) {
            case TURNOVER -> turnover(q);
            case COUNTS -> counts(q);
            default -> throw new IllegalArgumentException("Unknown stock KPI " + q.key());
        };
        return parts == null ? Map.of() : q.owners().stream().collect(Collectors.toMap(KpiOwner::key, o -> parts));
    }

    /** Without stock at either end there is nothing that could have been turned over: no data. */
    private KpiParts turnover(KpiQuery q) {
        Turnover t = valuation.turnover(q.from(), q.to(), q.filter(KpiFilter.BRANCH), q.filter(KpiFilter.CATEGORY));
        BigDecimal average = t.opening().add(t.closing()).divide(BigDecimal.TWO);
        return average.signum() <= 0 ? null : KpiParts.of(t.issued(), average);
    }

    /**
     * A line is wrong when its count posted a difference. The difference stored on the line compares with the stock at
     * the start of the count, so it would also call a line wrong whose goods were sold while the count was going on.
     */
    private KpiParts counts(KpiQuery q) {
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE NOT EXISTS (
                                   SELECT 1 FROM "StockAdjustmentItem" a
                                    WHERE a."adjId" = s."adjustmentId" AND a."organizationId" = s."organizationId"
                                      AND a."productId" = l."productId" AND a."variantId" IS NOT DISTINCT FROM l."variantId"
                                      AND a."batchNumber" IS NOT DISTINCT FROM l."batchNumber" AND a."qtyDiff" <> 0)),
                               count(*)
                          FROM "InventoryCountSession" s
                          JOIN "InventoryCountLine" l ON l."sessionId" = s.id AND l."organizationId" = s."organizationId"
                          JOIN "InventoryLocation" w ON w.id = s."locationId"
                          JOIN "Product" p ON p.id = l."productId"
                         WHERE s."organizationId" = :org AND s."deletedAt" IS NULL AND s.status = 'submitted'
                           AND s."countType" <> 'opening' AND company_between(s."submittedAt", :from, :until)
                           AND l."countedQty" IS NOT NULL AND (:branch::text IS NULL OR w."branchId" = :branch)
                           AND (:category::text IS NULL OR p."categoryId" = :category)""")
                .param("org", TenantContext.organizationId()).param("from", q.from()).param("until", q.to().plusDays(1))
                .param("branch", q.filter(KpiFilter.BRANCH)).param("category", q.filter(KpiFilter.CATEGORY))
                .query((rs, n) -> KpiParts.of(rs.getBigDecimal(1), rs.getBigDecimal(2))).single();
    }
}
