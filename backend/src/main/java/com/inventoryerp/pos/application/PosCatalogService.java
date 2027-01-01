package com.inventoryerp.pos.application;

import com.inventoryerp.core.application.ProductLifecycleGuard;
import com.inventoryerp.core.application.ProductService;
import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.shared.web.PageQuery;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * POS terminals readiness W4: what a till may read of the product catalogue. A cashier or waiter sells with
 * {@code pos:read} and holds none of the back-office read permissions ({@code product:read},
 * {@code product_category:read}), so the retail till reads its tiles, category strip, barcode lookup and variant
 * picker here. The rows are those of the back-office routes cut down to the fields in the allow-lists below:
 * what a sale needs, and no cost price, purchase unit, supplier or ledger account.
 */
@Service
public class PosCatalogService {

    /** Product fields a till may see. Anything not listed (cost, purchase, supplier, accounts) is left out. */
    public static final Set<String> PRODUCT_FIELDS = Set.of(
            "id", "code", "sku", "barcode", "name", "description", "image", "productType", "categoryId", "category",
            "brandId", "uomId", "uom", "salesUomId", "salesUom", "allowFractionalSale", "minSaleQty", "maxSaleQty",
            "taxId", "tax", "salesPrice", "trackInventory", "batchTracking", "expiryTracking", "serialTracking",
            "hasVariants", "station", "stockPolicy", "taxInclusive", "measurementMethod", "containerVolumeMl",
            "standardPourMl", "doublePourMl", "allowPartialBottle", "weight", "volume", "isRentable", "isActive",
            "packagings", "units", "askUnitAtTill", "createdAt", "updatedAt", "deletedAt");

    /** Fields of one extra selling unit ({@code units[]}); the purchase price and purchase flag are left out. */
    static final Set<String> UNIT_FIELDS = Set.of("id", "productId", "uomId", "uom", "factor", "isSales", "salePrice",
            "isActive");

    /**
     * On each of {@code units[]}: full ones of it have the pack price, because the company switched that on (ADR-S115).
     * The key and its meaning are those of the synced units ({@code SyncPullService}, scope {@code uomConversions}).
     */
    public static final String PACK = "pack";

    private static final Set<String> CATEGORY_FIELDS = Set.of("id", "name");

    private static final Set<String> VARIANT_FIELDS = Set.of("id", "productId", "productCode", "productName", "name",
            "displayName", "sku", "barcode", "salesPrice", "length", "width", "height", "description");

    /**
     * Set to {@code true} on a product the lifecycle policy does not let the till sell (ADR-S086 §6: not released
     * yet, or obsolete). The key is absent on every other product. The till hides such a tile; the order routes
     * still refuse the product ({@code LIFECYCLE_BLOCKED}).
     */
    public static final String SALE_BLOCKED = "saleBlocked";

    private final ProductService products;
    private final ProductVariantService variants;
    private final JdbcClient jdbc;
    private final ObjectProvider<ProductLifecycleGuard> lifecycleGuard;

    public PosCatalogService(ProductService products, ProductVariantService variants, JdbcClient jdbc,
            ObjectProvider<ProductLifecycleGuard> lifecycleGuard) {
        this.products = products;
        this.variants = variants;
        this.jdbc = jdbc;
        this.lifecycleGuard = lifecycleGuard;
    }

    /** {@code GET /pos/catalog/products}: the active products, paged and searched as {@code GET /products}. */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> products(PageQuery query, String categoryId) {
        PageResult<Map<String, Object>> page = products.list(query, categoryId, null);
        List<Map<String, Object>> rows = page.data().stream().map(PosCatalogService::tillProduct).toList();
        markPacks(rows);
        markSaleBlocked(rows);
        return new PageResult<>(rows, page.meta());
    }

    /** {@code GET /pos/catalog/categories}: every product category of the organisation, by name. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> categories() {
        return SqlRows.list(jdbc.sql("SELECT id, name, \"parentId\" FROM \"ProductCategory\" WHERE \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL ORDER BY name ASC, id ASC").param(PosSql.org()));
    }

    /**
     * {@code GET /pos/catalog/resolve-barcode}: a scanned code as {@code GET /products/resolve-barcode} resolves it
     * (product, variant or packaging barcode); {@code null} when nothing matches.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> resolveBarcode(String code) {
        Map<String, Object> hit = products.resolveBarcode(code);
        if (hit == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>(hit);
        if (hit.get("product") instanceof Map<?, ?> product) {
            Map<String, Object> row = tillProduct(product);
            markPacks(List.of(row));
            markSaleBlocked(List.of(row));
            out.put("product", row);
        }
        return out;
    }

    /** {@code GET /pos/catalog/variants}: the active variants of one product, for the till's variant picker. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> variants(String productId) {
        if (productId == null || productId.isBlank()) {
            return List.of();
        }
        return variants.search(Map.of("productId", productId, "limit", "500")).stream()
                .map(v -> pick(v, VARIANT_FIELDS)).toList();
    }

    /** Says of each selling unit whether full ones of it have the pack price ({@link #PACK}). */
    private void markPacks(List<Map<String, Object>> rows) {
        if (rows.stream().allMatch(r -> !(r.get("units") instanceof List<?> units) || units.isEmpty())) {
            return;
        }
        boolean on = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"PricingPolicy\" WHERE \"organizationId\" = ?"
                + " AND \"packPricing\")").param(PosSql.org()).query(Boolean.class).single();
        for (Map<String, Object> row : rows) {
            if (row.get("units") instanceof List<?> units) {
                for (Object u : units) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> unit = (Map<String, Object>) u;
                    unit.put(PACK, on && PosSql.dec(unit.get("factor")).compareTo(BigDecimal.ONE) > 0);
                }
            }
        }
    }

    /** Flags the rows the lifecycle policy blocks for the till; without PLM nothing is flagged. */
    private void markSaleBlocked(List<Map<String, Object>> rows) {
        ProductLifecycleGuard guard = lifecycleGuard.getIfAvailable();
        if (guard == null || rows.isEmpty()) {
            return;
        }
        List<String> ids = rows.stream().map(r -> r.get("id")).filter(String.class::isInstance)
                .map(String.class::cast).toList();
        Set<String> blocked = guard.blocked(ProductLifecycleGuard.POS, ids);
        if (blocked == null || blocked.isEmpty()) {
            return;
        }
        for (Map<String, Object> row : rows) {
            if (blocked.contains(row.get("id"))) {
                row.put(SALE_BLOCKED, true);
            }
        }
    }

    // ------------------------------------------------------------------ projection

    static Map<String, Object> tillProduct(Map<?, ?> row) {
        Map<String, Object> out = pick(row, PRODUCT_FIELDS);
        if (out.get("category") instanceof Map<?, ?> category) {
            out.put("category", pick(category, CATEGORY_FIELDS));
        }
        if (out.get("units") instanceof List<?> units) {
            List<Map<String, Object>> selling = new ArrayList<>();
            for (Object u : units) {
                // a unit the product is only bought in is of no use to a till
                if (u instanceof Map<?, ?> unit && !Boolean.FALSE.equals(unit.get("isSales"))) {
                    selling.add(pick(unit, UNIT_FIELDS));
                }
            }
            out.put("units", selling);
        }
        return out;
    }

    private static Map<String, Object> pick(Map<?, ?> row, Set<String> fields) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            if (k instanceof String key && fields.contains(key)) {
                out.put(key, v);
            }
        });
        return out;
    }
}
