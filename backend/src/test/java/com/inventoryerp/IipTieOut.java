package com.inventoryerp;

import com.inventoryerp.accounting.application.InventoryValuationService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * IIP J4 test helper: the per-product gap between a product's stock ledger value and its stamped stock-account GL
 * (what {@code valuation_vs_gl_by_product} compares). Tests take it before and after a flow: a flow whose journal
 * follows its ledger leaves the gap unchanged to the ledger's 6 decimals. Read in a tenant transaction (RLS).
 */
public final class IipTieOut {

    private IipTieOut() {}

    /** Σ signed ledger value (no valuation components) − Σ stamped GL (base debit − credit) of {@code productId}. */
    public static BigDecimal drift(JdbcClient jdbc, PlatformTransactionManager txm, String org, String userId,
            String productId) {
        return TenantContext.run(TenantStore.user(org, userId), () -> new TransactionTemplate(txm).execute(st -> {
            BigDecimal ledger = jdbc.sql("SELECT COALESCE(SUM(CASE WHEN \"quantityChange\" >= 0 THEN"
                            + " COALESCE(\"totalValue\", 0) ELSE -COALESCE(\"totalValue\", 0) END), 0) FROM"
                            + " \"InventoryLedger\" WHERE \"organizationId\" = ? AND \"productId\" = ? AND"
                            + " \"valuationComponent\" IS NULL")
                    .params(org, productId).query(BigDecimal.class).single();
            BigDecimal gl = jdbc.sql("SELECT COALESCE(SUM(jl.\"baseDebit\" - jl.\"baseCredit\"), 0) FROM \"JournalLine\" jl"
                            + " JOIN \"JournalEntry\" e ON e.id = jl.\"journalEntryId\" WHERE e.\"organizationId\" = ? AND"
                            + " e.status::text <> 'draft' AND jl.dimensions ->> ? = ?")
                    .params(org, InventoryValuationService.PRODUCT_DIMENSION, productId).query(BigDecimal.class)
                    .single();
            return ledger.subtract(gl);
        }));
    }
}
