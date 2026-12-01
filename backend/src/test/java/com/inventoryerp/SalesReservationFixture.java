package com.inventoryerp;

import com.inventoryerp.inventory.application.StockReservationService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * K1 (F5) test helper: an active {@code sales_order_line} reservation at a cell, made through the engine API in a
 * tenant transaction (RLS), and its release, so a test ends with no reservation on a missing source.
 */
public final class SalesReservationFixture {

    private SalesReservationFixture() {}

    /** Reserve {@code qty} of {@code productId} at {@code locationId} for a sales-order line; returns its source id. */
    public static String reserve(StockReservationService reservations, PlatformTransactionManager txm, String org,
            String userId, String productId, String locationId, Object qty) {
        String source = "K1-SOL-" + UUID.randomUUID();
        TenantContext.run(TenantStore.user(org, userId), () -> new TransactionTemplate(txm).execute(st ->
                reservations.reserve(new StockReservationService.Reserve(productId, null, locationId,
                        new BigDecimal(String.valueOf(qty)), "sales_order_line", source, null))));
        return source;
    }

    /** Release the reservation of {@link #reserve}. */
    public static void release(JdbcClient jdbc, PlatformTransactionManager txm, String org, String userId,
            String source) {
        TenantContext.run(TenantStore.user(org, userId), () -> new TransactionTemplate(txm).execute(st ->
                jdbc.sql("UPDATE \"StockReservation\" SET status = 'released' WHERE \"organizationId\" = ? AND"
                        + " \"sourceId\" = ?").params(org, source).update()));
    }
}
