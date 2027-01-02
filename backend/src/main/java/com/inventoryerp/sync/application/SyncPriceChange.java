package com.inventoryerp.sync.application;

import com.inventoryerp.core.application.ProductListPrices;
import com.inventoryerp.core.application.ProductService;
import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code price.change} (ADR-S119): one selling price, changed on a phone. {@code was} is the price the person saw; when
 * the stored one is another by now, nothing is written and a person decides (the dead letter). The prices themselves are
 * those of ADR-S115 and are written by its services, so audit and price history are the same as from the product page.
 */
@Component
class SyncPriceChange {

    static final Set<String> MEMBERS = Set.of("productId", "pricelistId", "variantId", "uomId", "price", "was");
    private static final Pattern AMOUNT = Pattern.compile("\\d{1,12}(\\.\\d{1,6})?");

    /** An update that names no column of the product but, when it is a present key, the sales price (public: EntityPatch reads it). */
    public record SalesPrice(BigDecimal salesPrice) {}

    private final JdbcClient jdbc;
    private final ProductService products;
    private final ProductListPrices lists;

    SyncPriceChange(JdbcClient jdbc, ProductService products, ProductListPrices lists) {
        this.jdbc = jdbc;
        this.products = products;
        this.lists = lists;
    }

    /** Applies it in the caller's transaction; the answer is the op's result. */
    @Transactional(propagation = Propagation.MANDATORY)
    Map<String, Object> apply(Map<String, Object> payload) {
        for (String key : payload.keySet()) {
            if (!MEMBERS.contains(key)) {
                throw ApiException.badRequest("price.change does not know " + key);
            }
        }
        String productId = id(payload, "productId");
        if (productId == null) {
            throw ApiException.badRequest("price.change requires a productId");
        }
        BigDecimal price = amount(payload, "price");
        BigDecimal was = amount(payload, "was");
        String listId = id(payload, "pricelistId");
        String variantId = id(payload, "variantId");
        String right = listId == null ? Permissions.PRODUCT__UPDATE : Permissions.SALES__PRICING_MANAGE;
        if (!TenantContext.has(right)) {
            throw ApiException.forbidden("Missing required permission(s): " + right);
        }
        String org = TenantContext.organizationId();
        // The product's row first: every change of one of its prices from a device waits for the one before it.
        Map<String, Object> product = SqlRows.one(jdbc.sql("SELECT name, \"uomId\", \"salesUomId\", \"salesPrice\" FROM"
                + " \"Product\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL FOR UPDATE")
                .params(productId, org));
        if (product == null) {
            throw ApiException.notFound("Product not found");
        }
        String name = (String) product.get("name");
        String uomId = id(payload, "uomId");
        if (uomId != null && uomId.equals(product.get("uomId"))) {
            uomId = null;
        }
        List<Map<String, Object>> packs = SqlRows.list(jdbc.sql("SELECT pu.\"uomId\", u.code, pu.factor,"
                + " pu.\"isPurchase\", pu.\"isSales\", pu.\"salePrice\", pu.\"purchasePrice\", pu.\"isActive\" FROM"
                + " \"ProductUom\" pu JOIN \"UnitOfMeasure\" u ON u.id = pu.\"uomId\" WHERE pu.\"productId\" = ? AND"
                + " pu.\"organizationId\" = ? ORDER BY pu.id FOR UPDATE OF pu").params(productId, org));
        Map<String, Object> pack = null;
        if (uomId != null) {
            for (Map<String, Object> p : packs) {
                pack = uomId.equals(p.get("uomId")) ? p : pack;
            }
            if (pack == null && (listId == null || !uomId.equals(product.get("salesUomId")))) {
                throw ApiException.badRequest("The price of " + name + " is for a unit that is no pack of this product");
            }
            name += pack == null ? "" : " (" + pack.get("code") + ")";
        }
        Map<String, Object> variant = null;
        if (variantId != null) {
            variant = SqlRows.one(jdbc.sql("SELECT name, \"salesPrice\" FROM \"ProductVariant\" WHERE id = ? AND"
                    + " \"productId\" = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL FOR UPDATE")
                    .params(variantId, productId, org));
            if (variant == null) {
                throw ApiException.notFound("Variant not found");
            }
            name += " " + variant.get("name");
        }
        if (listId != null) {
            String list = jdbc.sql("SELECT name FROM \"Pricelist\" WHERE id = ? AND \"organizationId\" = ? AND"
                    + " \"deletedAt\" IS NULL").params(listId, org).query(String.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Pricelist not found"));
            if (same(name + " on " + list, lists.own(productId, listId, variantId, uomId), was, price)) {
                return state("unchanged");
            }
            lists.save(productId, List.of(new ProductListPrices.ListPrice(listId, variantId, uomId, price, was)));
        } else if (variant != null) {
            BigDecimal stored = uomId == null ? (BigDecimal) variant.get("salesPrice")
                    : jdbc.sql("SELECT \"salePrice\" FROM \"ProductVariantUomPrice\" WHERE \"variantId\" = ? AND"
                            + " \"uomId\" = ? AND \"organizationId\" = ? FOR UPDATE").params(variantId, uomId, org)
                            .query(BigDecimal.class).optional().orElse(null);
            if (same(name, stored, was, price)) {
                return state("unchanged");
            }
            ProductService.Prices change = new ProductService.Prices(null, List.of(
                    new ProductVariantService.VariantPrice(variantId, uomId, price, was)));
            EntityPatch.withPresentKeys(Set.of(), () -> products.update(productId, new SalesPrice(null), null, null,
                    change));
        } else if (pack != null) {
            if (same(name, (BigDecimal) pack.get("salePrice"), was, price)) {
                return state("unchanged");
            }
            String changed = uomId;
            List<ProductService.Unit> units = packs.stream().map(p -> new ProductService.Unit((String) p.get("uomId"),
                    (BigDecimal) p.get("factor"), (Boolean) p.get("isPurchase"), (Boolean) p.get("isSales"),
                    changed.equals(p.get("uomId")) ? price : (BigDecimal) p.get("salePrice"),
                    (BigDecimal) p.get("purchasePrice"), (Boolean) p.get("isActive"))).toList();
            EntityPatch.withPresentKeys(Set.of(), () -> products.update(productId, new SalesPrice(null), null, units));
        } else {
            if (same(name, (BigDecimal) product.get("salesPrice"), was, price)) {
                return state("unchanged");
            }
            EntityPatch.withPresentKeys(Set.of("salesPrice"), () -> products.update(productId, new SalesPrice(price),
                    null));
        }
        return state("changed");
    }

    /** True when the stored price already is the wanted one; 409 when it is neither that nor the one that was seen. */
    private static boolean same(String name, BigDecimal stored, BigDecimal was, BigDecimal price) {
        if (ProductVariantService.samePrice(stored, price)) {
            return true;
        }
        if (!ProductVariantService.samePrice(stored, was)) {
            throw ApiException.conflict("The price of " + name + " was changed to " + text(stored) + " meanwhile ("
                    + text(was) + " was expected, " + text(price) + " was asked for). Nothing was changed.");
        }
        return false;
    }

    private static String text(BigDecimal v) {
        if (v == null) {
            return "no price";
        }
        BigDecimal plain = v.stripTrailingZeros();
        return (plain.scale() < 2 ? plain.setScale(2) : plain).toPlainString();
    }

    private static Map<String, Object> state(String state) {
        return Obj.of("outcome", Obj.of("state", state));
    }

    private static String id(Map<String, Object> payload, String key) {
        Object v = payload.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof String s) || s.isBlank()) {
            throw ApiException.badRequest(key + " must be an id or null");
        }
        return s;
    }

    private static BigDecimal amount(Map<String, Object> payload, String key) {
        if (!payload.containsKey(key)) {
            throw ApiException.badRequest("price.change requires " + key + " (null: no price)");
        }
        Object v = payload.get(key);
        if (v == null) {
            return null;
        }
        try {
            if (v instanceof String || v instanceof Number) {
                BigDecimal d = new BigDecimal(String.valueOf(v));
                if (Math.abs((long) d.scale()) <= 40 && d.precision() <= 40) {
                    d = d.signum() == 0 ? BigDecimal.ZERO : d.stripTrailingZeros();
                    if (AMOUNT.matcher(d.toPlainString()).matches()) {
                        return d;
                    }
                }
            }
        } catch (NumberFormatException e) {
            // refused below
        }
        throw ApiException.badRequest(key + " must be an amount of 0 or more with at most 6 decimals, or null");
    }
}
