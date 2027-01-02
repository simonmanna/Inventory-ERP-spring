package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.core.application.ProductListPrices;
import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The price table of one product (ADR-S115, step 5): its units are the rows, the pricelists the columns. A product's own
 * price on a list is a plain rule: a fixed price for this product, one unit and every customer, place, day and quantity.
 * Everything else a list says about the product is shown beside the table and kept with the rules of the list.
 */
@Service
public class SalesProductPricesService implements ProductListPrices {

    /** SQL: a rule {@code i} that is a product's own price, and no special one. */
    private static final String PLAIN = "i.scope = 'product' AND i.compute = 'fixed' AND i.\"minQuantity\" = 0"
            + " AND i.\"partnerId\" IS NULL AND i.\"partnerCategoryId\" IS NULL AND i.\"branchId\" IS NULL"
            + " AND i.\"siteZone\" IS NULL AND i.\"validFrom\" IS NULL AND i.\"validTo\" IS NULL";

    private final SalesDb db;
    private final SalesPricingEngine engine;
    private final SalesPricelistService lists;
    private final UomConversionService uoms;

    public SalesProductPricesService(SalesDb db, SalesPricingEngine engine, SalesPricelistService lists,
            UomConversionService uoms) {
        this.db = db;
        this.engine = engine;
        this.lists = lists;
        this.uoms = uoms;
    }

    // ------------------------------------------------------------------ reading

    /**
     * {@code GET /sales/pricing/product-prices}: what one unit of the product (or of one variant) costs today on every
     * pricelist in use, for nobody in particular. Without a product (a new one) the lists alone. The normal prices are not
     * here but on the product; the default list only when it has rules of its own, because otherwise it says the same.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> table(String productId, String variantId) {
        Map<String, Object> product = blank(productId) ? null : product(productId);
        String variant = product == null ? null : db.variantOf(variantId, productId);
        List<Map<String, Object>> units = product == null ? List.of() : units(product);
        List<Map<String, Object>> levels = new ArrayList<>();
        for (Map<String, Object> l : db.rows("""
                SELECT p.id, p.code, p.name, p.type, p."currencyCode", p."isDefault", p."basePricelistId" IS NOT NULL AS "onList",
                       b.name AS "branchName"
                  FROM "Pricelist" p LEFT JOIN "Branch" b ON b.id = p."branchId" AND b."organizationId" = p."organizationId"
                 WHERE p."organizationId" = ? AND p."isActive" AND p."deletedAt" IS NULL AND p."customerSiteId" IS NULL
                   AND (p."validFrom" IS NULL OR p."validFrom" <= ?) AND (p."validTo" IS NULL OR p."validTo" >= ?)
                   AND (NOT p."isDefault" OR EXISTS (SELECT 1 FROM "PricelistItem" i WHERE i."pricelistId" = p.id))
                 ORDER BY p."isDefault" DESC, p.name, p.id""", org(), BusinessZone.today(), BusinessZone.today())) {
            if (product != null) {
                List<Map<String, Object>> rules = rules(str(l.get("id")), productId);
                List<Map<String, Object>> own = rules.stream().filter(r -> Boolean.TRUE.equals(r.get("plain"))
                        && java.util.Objects.equals(variant, r.get("variantId"))).toList();
                l.put("cells", units.stream().map(u -> cell(l, product, variant, u, own)).toList());
                l.put("special", rules.stream().filter(r -> !Boolean.TRUE.equals(r.remove("plain"))).toList());
            }
            levels.add(l);
        }
        return Obj.of("productId", product == null ? null : productId, "variantId", variant, "packPricing",
                engine.pricingPolicy().get("packPricing"), "units", units, "variant",
                variant == null ? null : variant(variant), "levels", levels);
    }

    private Map<String, Object> product(String id) {
        Map<String, Object> p = db.row("SELECT id, \"uomId\", \"salesUomId\", \"canBeSold\" FROM \"Product\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", id, org());
        if (p == null) {
            throw ApiException.notFound("Product not found");
        }
        return p;
    }

    /** The units the product is sold in: the stock unit, the sales unit and its packs, smallest first. */
    private List<Map<String, Object>> units(Map<String, Object> product) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> u : db.rows("""
                SELECT u.id AS "uomId", u.code, u.name FROM "UnitOfMeasure" u
                  LEFT JOIN "ProductUom" pu ON pu."uomId" = u.id AND pu."productId" = ? AND pu."organizationId" = u."organizationId"
                 WHERE u."organizationId" = ? AND (u.id = ? OR u.id = ? OR (pu."isActive" AND pu."isSales"))
                 ORDER BY u.id = ? DESC, pu.factor NULLS FIRST, u.code""", product.get("id"), org(), product.get("uomId"),
                product.get("salesUomId"), product.get("uomId"))) {
            BigDecimal factor = uoms.tryFactorToBase(str(product.get("id")), str(u.get("uomId")));
            if (factor != null && seen.add(str(u.get("uomId")))) {
                u.put("factor", JsNumbers.js(factor));
                out.add(u);
            }
        }
        // A product without a stock unit has one price, for one of it.
        return out.isEmpty() ? List.of(Obj.of("uomId", null, "code", null, "name", null, "factor", 1)) : out;
    }

    /** A variant's own normal prices; {@code price} is what holds without a fixed one. */
    private Map<String, Object> variant(String id) {
        Map<String, Object> v = db.row("SELECT v.id, v.name, v.\"salesPrice\", COALESCE(p.\"salesPrice\", 0) + v.\"priceExtra\""
                + " AS price, " + ProductVariantService.COST_SQL + " AS \"costPrice\" FROM \"ProductVariant\" v JOIN \"Product\" p"
                + " ON p.id = v.\"productId\" WHERE v.id = ? AND v.\"organizationId\" = ?", id, org());
        v.put("packs", db.rows("SELECT \"uomId\", \"salePrice\" FROM \"ProductVariantUomPrice\" WHERE \"variantId\" = ? AND"
                + " \"organizationId\" = ?", id, org()));
        return v;
    }

    /** What a list says about this very product; {@code plain}: its own price for one unit. */
    private List<Map<String, Object>> rules(String pricelistId, String productId) {
        return db.rows("SELECT i.*, (" + PLAIN + ") AS plain, v.name AS \"variantName\", u.code AS \"uomCode\", pa.name AS"
                + " \"partnerName\" FROM \"PricelistItem\" i LEFT JOIN \"ProductVariant\" v ON v.id = i.\"variantId\""
                + " LEFT JOIN \"UnitOfMeasure\" u ON u.id = i.\"uomId\" LEFT JOIN \"Partner\" pa ON pa.id = i.\"partnerId\""
                + " WHERE i.\"organizationId\" = ? AND i.\"pricelistId\" = ? AND i.scope = 'product' AND i.\"productId\" = ?"
                + " ORDER BY i.\"minQuantity\", i.\"createdAt\", i.id", org(), pricelistId, productId);
    }

    /** One unit on one list: its own price, and what holds without the product's own prices on that list. */
    private Map<String, Object> cell(Map<String, Object> list, Map<String, Object> product, String variant,
            Map<String, Object> unit, List<Map<String, Object>> own) {
        String uomId = str(unit.get("uomId"));
        Map<String, Object> mine = ownOf(own, uomId, str(product.get("uomId")));
        Map<String, Object> out = Obj.of("uomId", uomId, "own", mine == null ? null : JsNumbers.js(dec(mine.get("value"))));
        if (Boolean.FALSE.equals(product.get("canBeSold"))) {
            return out; // the engine prices no product that is not sold
        }
        String id = str(list.get("id"));
        String productId = str(product.get("id"));
        SalesPricingEngine.Result now = engine.onList(id, productId, variant, uomId, List.of());
        out.put("price", JsNumbers.js(now.net()));
        out.put("source", source(now));
        SalesPricingEngine.Result without = own.isEmpty() ? now : engine.onList(id, productId, variant, uomId,
                own.stream().map(r -> str(r.get("id"))).toList());
        out.put("inherited", JsNumbers.js(without.net()));
        out.put("inheritedSource", source(without));
        return out;
    }

    /** The own price for a unit; the stock unit's may also be written without a unit, and then comes second. */
    private static Map<String, Object> ownOf(List<Map<String, Object>> own, String uomId, String stockUom) {
        Map<String, Object> plain = null;
        for (Map<String, Object> r : own) {
            if (r.get("uomId") != null && r.get("uomId").equals(uomId)) {
                return r;
            }
            if (r.get("uomId") == null && plain == null && (uomId == null || uomId.equals(stockUom))) {
                plain = r;
            }
        }
        return plain;
    }

    /** Where a price is from: the rule that gave it, or null for the normal price. */
    private Map<String, Object> source(SalesPricingEngine.Result r) {
        return r.itemId() == null ? null : db.row("SELECT i.id, i.scope, i.compute, i.value, i.\"minQuantity\", i.\"uomId\","
                + " i.\"variantId\", c.name AS \"categoryName\", (" + PLAIN + ") AS plain FROM \"PricelistItem\" i LEFT JOIN"
                + " \"ProductCategory\" c ON c.id = i.\"productCategoryId\" WHERE i.id = ? AND i.\"organizationId\" = ?",
                r.itemId(), org());
    }

    // ------------------------------------------------------------------ writing

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public BigDecimal own(String productId, String pricelistId, String variantId, String uomId) {
        String stockUom = str(product(productId).get("uomId"));
        Map<String, Object> own = lockOwn(productId, pricelistId, blank(variantId) ? null : variantId,
                blank(uomId) ? stockUom : uomId, stockUom);
        return own == null ? null : dec(own.get("value"));
    }

    private Map<String, Object> lockOwn(String productId, String pricelistId, String variant, String uomId,
            String stockUom) {
        return ownOf(db.rows("SELECT i.id, i.\"uomId\", i.value FROM \"PricelistItem\" i WHERE"
                + " i.\"organizationId\" = ? AND i.\"pricelistId\" = ? AND i.\"productId\" = ? AND i.\"variantId\" IS NOT"
                + " DISTINCT FROM ? AND " + PLAIN + " ORDER BY i.priority DESC, i.\"createdAt\", i.id FOR UPDATE", org(),
                pricelistId, productId, variant), uomId, stockUom);
    }

    /** {@inheritDoc} Every price goes through {@link SalesPricelistService}, whose checks and audit hold here too. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void save(String productId, List<ListPrice> prices) {
        if (!TenantContext.permissions().contains(Permissions.SALES__PRICING_MANAGE)) {
            throw ApiException.forbidden("Missing required permission(s): " + Permissions.SALES__PRICING_MANAGE);
        }
        String stockUom = str(product(productId).get("uomId"));
        Set<String> seen = new HashSet<>();
        for (ListPrice p : prices) {
            Map<String, Object> list = db.row("SELECT name FROM \"Pricelist\" WHERE id = ? AND \"organizationId\" = ? AND"
                    + " \"deletedAt\" IS NULL", p.pricelistId(), org());
            if (list == null) {
                throw ApiException.notFound("Pricelist not found");
            }
            String variant = blank(p.variantId()) ? null : p.variantId();
            String uomId = blank(p.uomId()) || p.uomId().equals(stockUom) ? null : p.uomId();
            if (!seen.add(p.pricelistId() + ":" + variant + ":" + uomId)) {
                throw ApiException.badRequest("The price on " + list.get("name") + " is sent twice for the same unit");
            }
            if (p.price() != null && p.price().signum() < 0) {
                throw ApiException.badRequest("The price on " + list.get("name") + " must not be less than 0");
            }
            Map<String, Object> own = lockOwn(productId, p.pricelistId(), variant, uomId == null ? stockUom : uomId,
                    stockUom);
            BigDecimal stored = own == null ? null : dec(own.get("value"));
            if (!ProductVariantService.samePrice(stored, p.was())) {
                throw ApiException.conflict("The price on " + list.get("name")
                        + " was changed by somebody else meanwhile. Load the product again.");
            }
            if (ProductVariantService.samePrice(stored, p.price())) {
                continue;
            }
            if (p.price() == null) {
                lists.deleteItem(p.pricelistId(), str(own.get("id")));
            } else if (own != null) {
                lists.saveItem(p.pricelistId(), str(own.get("id")), Obj.of("value", p.price()));
            } else {
                Map<String, Object> rule = new LinkedHashMap<>(Obj.of("scope", "product", "productId", productId, "compute",
                        "fixed", "value", p.price()));
                rule.put("variantId", variant);
                rule.put("uomId", uomId);
                lists.saveItem(p.pricelistId(), null, rule);
            }
        }
    }
}
