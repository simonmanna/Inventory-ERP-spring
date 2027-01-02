package com.inventoryerp.sync.application;

import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * ADR-S119: whether the price in a {@code product.upsert} of a product that exists may be written. The op carries every
 * field of the product, so a phone with an old price that only corrects the name would put the old price back. The price
 * counts only when the phone is known to have had the present one: it says so ({@code salesPriceWas}), or, for phones that
 * do not, the present price is older than what the phone had read when it was used, or the phone set it itself.
 */
@Component
class SyncProductPrice {

    private final JdbcClient jdbc;
    private final SyncPolicyService policy;

    SyncProductPrice(JdbcClient jdbc, SyncPolicyService policy) {
        this.jdbc = jdbc;
        this.policy = policy;
    }

    /** True when the op's price is to be written (also when it is the present one). Locks the product. */
    boolean counts(SyncPushService.Device device, String origin, String productId, BigDecimal price, boolean saysWas,
            BigDecimal was, String occurredAt) {
        String org = TenantContext.organizationId();
        BigDecimal stored = (BigDecimal) SqlRows.one(jdbc.sql("SELECT \"salesPrice\" FROM \"Product\" WHERE id = ? AND"
                + " \"organizationId\" = ? FOR UPDATE").params(productId, org)).get("salesPrice");
        if (ProductVariantService.samePrice(stored, price)) {
            return true;
        }
        if (saysWas) {
            return ProductVariantService.samePrice(stored, was);
        }
        String till = device.relay() ? origin : device.id();
        Map<String, Object> last = SqlRows.one(jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"SyncAppliedOp\" o WHERE"
                + " o.\"organizationId\" = h.\"organizationId\" AND o.\"committedAt\" = h.\"changedAt\" AND o.\"opType\" IN"
                + " ('product.upsert', 'price.change') AND (o.\"deviceId\" = ?::text OR o.\"originChain\" @>"
                + " jsonb_build_array('device:' || ?::text))) AS own, h.\"changedAt\" <= d.\"lastPullAt\" AND"
                + " d.\"lastPullAt\" <= ?::timestamptz AT TIME ZONE 'UTC' AS read, h.\"changedAt\" <= ?::timestamptz AT TIME"
                + " ZONE 'UTC' - make_interval(hours => ?) AS old FROM \"SalesPriceHistory\" h LEFT JOIN \"PosDevice\" d ON"
                + " d.id = ?::text WHERE h.\"organizationId\" = ? AND h.\"productId\" = ? AND h.system = 'product' ORDER BY"
                + " h.\"changedAt\" DESC, h.id DESC LIMIT 1").params(till, till, at(occurredAt), at(occurredAt),
                        policy.offlineWindowHours(org, null), till, org, productId));
        if (last == null || Boolean.TRUE.equals(last.get("own"))) {
            return true; // never changed since it is recorded, or set by this phone
        }
        // Behind an inbox nobody here knows when the phone last read anything.
        return !device.relay() && (Boolean.TRUE.equals(last.get("read")) || Boolean.TRUE.equals(last.get("old")));
    }

    /** When the phone was used; its clock may be ahead, the op cannot be later than now. */
    private static String at(String occurredAt) {
        Instant now = Instant.now();
        Instant at = occurredAt == null ? now : SyncPushService.jsDate(occurredAt);
        return (at == null || at.isAfter(now) ? now : at).toString();
    }
}
