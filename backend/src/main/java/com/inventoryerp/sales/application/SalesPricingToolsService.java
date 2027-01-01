package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Promotions, price limits, the grid of quantity breaks, and price history (SG-6). */
@Service
public class SalesPricingToolsService {

    private static final Set<String> KINDS = Set.of("percent", "fixed_price", "amount_off", "buy_x_get_y");

    private final SalesDb db;
    private final AuditService audit;

    public SalesPricingToolsService(SalesDb db, AuditService audit) {
        this.db = db;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> promotions() {
        return db.rows("SELECT s.*, p.name AS \"productName\", pv.name AS \"variantName\", c.name AS \"categoryName\" FROM"
                + " \"SalesPromotion\" s LEFT JOIN \"Product\" p ON p.id = s.\"productId\" LEFT JOIN \"ProductVariant\" pv ON pv.id ="
                + " s.\"variantId\" LEFT JOIN \"ProductCategory\" c ON c.id = s.\"productCategoryId\" WHERE s.\"organizationId\" = ? ORDER BY"
                + " s.\"endDate\" DESC, s.name", org());
    }

    @Transactional
    public Map<String, Object> savePromotion(String id, Map<String, Object> in) {
        String name = str(in.get("name"));
        if (blank(name)) {
            throw ApiException.badRequest("name should not be empty");
        }
        String kind = str(in.get("kind"));
        if (kind == null || !KINDS.contains(kind)) {
            throw ApiException.badRequest("kind must be one of: amount_off, buy_x_get_y, fixed_price, percent");
        }
        BigDecimal value = dec(in.get("value"));
        if (value.signum() < 0 || "percent".equals(kind) && value.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw ApiException.badRequest("value is out of range");
        }
        BigDecimal buyQuantity = null;
        BigDecimal freeQuantity = null;
        if ("buy_x_get_y".equals(kind)) {
            buyQuantity = in.get("buyQuantity") == null ? null : dec(in.get("buyQuantity"));
            freeQuantity = in.get("freeQuantity") == null ? null : dec(in.get("freeQuantity"));
            if (buyQuantity == null || freeQuantity == null || buyQuantity.signum() <= 0 || freeQuantity.signum() <= 0) {
                throw ApiException.badRequest("A buy X get Y promotion needs a buy quantity and a free quantity above zero");
            }
            if (in.get("productId") == null || blank(str(in.get("productId")))) {
                throw ApiException.badRequest("A buy X get Y promotion must name its product");
            }
            value = BigDecimal.ZERO;
        }
        LocalDate start = SalesDb.date(str(in.get("startDate")));
        LocalDate end = SalesDb.date(str(in.get("endDate")));
        if (start == null || end == null || end.isBefore(start)) {
            throw ApiException.badRequest("Give a start date and an end date on or after it");
        }
        Map<String, Object> d = Obj.of("name", name, "kind", kind, "value", value, "startDate", start, "endDate", end,
                "minQuantity", dec(in.get("minQuantity")), "priority", in.get("priority") instanceof Number n ? n.intValue() : 0,
                "isActive", !Boolean.FALSE.equals(in.get("isActive")));
        d.put("buyQuantity", buyQuantity);
        d.put("freeQuantity", freeQuantity);
        for (String k : List.of("productId", "productCategoryId", "partnerCategoryId", "branchId")) {
            d.put(k, blank(str(in.get(k))) ? null : str(in.get(k)));
        }
        // P-1: a product promotion may name one variant of its product.
        d.put("variantId", d.get("productId") == null ? null : db.variantOf(in.get("variantId"), d.get("productId")));
        Map<String, Object> row;
        if (id == null) {
            d.put("createdById", user());
            row = db.insert("SalesPromotion", d);
        } else {
            if (!db.exists("SalesPromotion", id)) {
                throw ApiException.notFound("Promotion not found");
            }
            row = db.patch("SalesPromotion", id, d, true);
        }
        audit.recordWithCommand(AuditInput.of("SalesPromotion", str(row.get("id")), id == null ? "create" : "update", null, Obj.of("name", name,
                "kind", kind, "value", value)));
        return row;
    }

    @Transactional
    public Map<String, Object> deletePromotion(String id) {
        if (db.update("DELETE FROM \"SalesPromotion\" WHERE id = ? AND \"organizationId\" = ?", id, org()) == 0) {
            throw ApiException.notFound("Promotion not found");
        }
        audit.recordWithCommand(AuditInput.of("SalesPromotion", id, "delete"));
        return Obj.of("ok", true);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> limits() {
        return db.rows("SELECT l.*, p.name AS \"productName\", c.name AS \"categoryName\" FROM \"SalesPriceLimit\" l LEFT JOIN \"Product\" p ON p.id ="
                + " l.\"productId\" LEFT JOIN \"ProductCategory\" c ON c.id = l.\"productCategoryId\" WHERE l.\"organizationId\" = ? ORDER BY"
                + " p.name NULLS LAST, c.name", org());
    }

    /** Create or replace the limit of a product or category. */
    @Transactional
    public Map<String, Object> saveLimit(Map<String, Object> in) {
        String product = blank(str(in.get("productId"))) ? null : str(in.get("productId"));
        String category = product != null || blank(str(in.get("productCategoryId"))) ? null : str(in.get("productCategoryId"));
        if (product == null && category == null) {
            throw ApiException.badRequest("Give a product or a category");
        }
        BigDecimal min = in.get("minPrice") == null ? null : dec(in.get("minPrice"));
        BigDecimal max = in.get("maxPrice") == null ? null : dec(in.get("maxPrice"));
        if (min == null && max == null) {
            throw ApiException.badRequest("Give a minimum or a maximum price");
        }
        if (min != null && max != null && max.compareTo(min) < 0) {
            throw ApiException.badRequest("The maximum price cannot be below the minimum");
        }
        db.update("DELETE FROM \"SalesPriceLimit\" WHERE \"organizationId\" = ? AND \"productId\" IS NOT DISTINCT FROM ? AND"
                + " \"productCategoryId\" IS NOT DISTINCT FROM ?", org(), product, category);
        Map<String, Object> row = db.insert("SalesPriceLimit", Obj.of("productId", product, "productCategoryId", category, "minPrice",
                min, "maxPrice", max));
        audit.recordWithCommand(AuditInput.of("SalesPriceLimit", str(row.get("id")), "update", null, Obj.of("min", min, "max", max)));
        return row;
    }

    @Transactional
    public Map<String, Object> deleteLimit(String id) {
        if (db.update("DELETE FROM \"SalesPriceLimit\" WHERE id = ? AND \"organizationId\" = ?", id, org()) == 0) {
            throw ApiException.notFound("Price limit not found");
        }
        return Obj.of("ok", true);
    }

    /**
     * Why the given net unit price breaks an absolute limit, or null. The limits are in the company's currency; with a
     * {@code rate} the price is in {@code currency} and they are compared, and named, in that one.
     */
    String limitBreach(String productId, BigDecimal net, BigDecimal factor, String description, String currency,
            BigDecimal rate) {
        Map<String, Object> l = db.row("SELECT l.\"minPrice\", l.\"maxPrice\" FROM \"SalesPriceLimit\" l JOIN \"Product\" p ON p.id = ? WHERE"
                + " l.\"organizationId\" = ? AND (l.\"productId\" = p.id OR (l.\"productId\" IS NULL AND l.\"productCategoryId\" = p.\"categoryId\"))"
                + " ORDER BY l.\"productId\" NULLS LAST LIMIT 1", productId, org());
        if (l == null) {
            return null;
        }
        BigDecimal f = factor == null || factor.signum() <= 0 ? BigDecimal.ONE : factor;
        String unit = rate == null ? "" : " " + currency;
        BigDecimal min = l.get("minPrice") == null ? null : SalesPricingEngine.inDocument(dec(l.get("minPrice"))
                .multiply(f), rate);
        if (min != null && net.compareTo(min) < 0) {
            return "Price of " + description + " is below the minimum of " + min.stripTrailingZeros().toPlainString()
                    + unit;
        }
        BigDecimal max = l.get("maxPrice") == null ? null : SalesPricingEngine.inDocument(dec(l.get("maxPrice"))
                .multiply(f), rate);
        if (max != null && net.compareTo(max) > 0) {
            return "Price of " + description + " is above the maximum of " + max.stripTrailingZeros().toPlainString()
                    + unit;
        }
        return null;
    }

    /** Every quantity break for a product on any pricelist, for the tier grid. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> grid(String productId) {
        if (blank(productId)) {
            throw ApiException.badRequest("productId should not be empty");
        }
        return db.rows("""
                SELECT 'pricelist' AS system, l.id AS "listId", l.name AS "listName", l."isActive", i.id AS "itemId", i."minQuantity", i.compute,
                       i.value, u.code AS "uomCode", i."validFrom", i."validTo"
                  FROM "PricelistItem" i JOIN "Pricelist" l ON l.id = i."pricelistId" LEFT JOIN "UnitOfMeasure" u ON u.id = i."uomId"
                 WHERE i."organizationId" = ? AND i."productId" = ? AND l."deletedAt" IS NULL ORDER BY l.name, i."minQuantity\"""", org(), productId);
    }

    /**
     * The changes of selling prices, newest first: of the product, a variant, a pack ({@code system} product, variant, pack,
     * variant_pack) and of the rules of a pricelist. {@code oldValue} and {@code newValue} hold {@code price}, or the terms of
     * the rule; the person is null when nobody is known.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(Map<String, String> q) {
        List<Object> params = new ArrayList<>(List.of(org()));
        String where = "";
        for (String filter : List.of("productId", "variantId", "listId")) {
            if (!blank(q.get(filter))) {
                where += " AND h.\"" + filter + "\" = ?";
                params.add(q.get(filter));
            }
        }
        return db.rows("""
                SELECT h.id, h.system, h.action, h."listId", l.name AS "listName", h."productId", p.name AS "productName", h."variantId",
                       v.name AS "variantName", h."uomId", u.code AS "uomCode", h.currency, h."oldValue", h."newValue", h."changedAt",
                       h."userId", COALESCE(NULLIF(trim(concat_ws(' ', w."firstName", w."lastName")), ''), w.email) AS "userName"
                  FROM "SalesPriceHistory" h
                  LEFT JOIN "Pricelist" l ON l.id = h."listId" AND l."organizationId" = h."organizationId"
                  LEFT JOIN "Product" p ON p.id = h."productId" AND p."organizationId" = h."organizationId"
                  LEFT JOIN "ProductVariant" v ON v.id = h."variantId" AND v."organizationId" = h."organizationId"
                  LEFT JOIN "UnitOfMeasure" u ON u.id = h."uomId"
                  LEFT JOIN "User" w ON w.id = h."userId" AND w."organizationId" = h."organizationId"
                 WHERE h."organizationId" = ?""" + where + " ORDER BY h.\"changedAt\" DESC, h.id DESC LIMIT 300", params);
    }
}
