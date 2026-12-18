package com.inventoryerp.pos.application;

import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * POS terminals readiness W3: what the till can still sell, for the stock badge on its tiles. Read-only and
 * informative: the sale itself is still checked by the stock rules at checkout.
 *
 * <ul>
 *   <li>{@code products}: every active stock-tracked product at the till's stock location, as on hand minus active
 *       reservations per variant, in the product's sales unit (the unit a POS line is billed in).</li>
 *   <li>{@code menuItems}: for each inventory-tracked menu item, the whole servings its recipe can still make (the
 *       scarcest tracked ingredient decides). An item whose recipe has a unit that does not convert is left out.</li>
 * </ul>
 */
@Service
public class PosStockLevelsService {

    private final JdbcClient jdbc;
    private final PosStockLocation locations;
    private final UomConversionService uom;

    public PosStockLevelsService(JdbcClient jdbc, PosStockLocation locations, UomConversionService uom) {
        this.jdbc = jdbc;
        this.locations = locations;
        this.uom = uom;
    }

    /** {@code GET /pos/stock-levels}: the levels at the stock location of {@code cashSessionId}'s register. */
    @Transactional(readOnly = true)
    public Map<String, Object> levels(String cashSessionId) {
        String orgId = PosSql.org();
        String location = locations.resolve(orgId, sessionLocation(orgId, cashSessionId));
        if (location == null) {
            return Obj.of("locationId", null, "products", List.of(), "menuItems", List.of());
        }
        // on hand − active reservations per (product, variant) cell at the till's location, in base units
        Map<List<String>, BigDecimal> cells = new HashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantKey\", sum(quantity) AS q FROM"
                + " \"StockItem\" WHERE \"organizationId\" = ? AND \"locationId\" = ? GROUP BY 1, 2").params(orgId, location))) {
            cells.merge(cell(r), SqlRows.dec(r, "q"), BigDecimal::add);
        }
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantKey\", sum(quantity) AS q FROM"
                + " \"StockReservation\" WHERE \"organizationId\" = ? AND \"locationId\" = ? AND status = 'active'"
                + " GROUP BY 1, 2").params(orgId, location))) {
            cells.merge(cell(r), SqlRows.dec(r, "q").negate(), BigDecimal::add);
        }
        Map<String, List<Map.Entry<List<String>, BigDecimal>>> byProduct = new HashMap<>();
        cells.entrySet().forEach(e -> byProduct.computeIfAbsent(e.getKey().get(0), k -> new ArrayList<>()).add(e));

        List<Map<String, Object>> products = new ArrayList<>();
        for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT id, \"uomId\", \"salesUomId\" FROM \"Product\" WHERE"
                + " \"organizationId\" = ? AND \"trackInventory\" = true AND \"isActive\" = true AND \"deletedAt\" IS NULL"
                + " AND \"productType\"::text IN ('stockable', 'consumable')").param(orgId))) {
            String productId = (String) p.get("id");
            BigDecimal factor = salesFactor(productId, (String) p.get("uomId"), (String) p.get("salesUomId"));
            if (factor == null) {
                continue; // the sales unit does not convert: no figure is better than a wrong one
            }
            List<Map.Entry<List<String>, BigDecimal>> own = byProduct.get(productId);
            if (own == null) {
                products.add(Obj.of("productId", productId, "variantId", null, "available", "0"));
                continue;
            }
            for (Map.Entry<List<String>, BigDecimal> e : own) {
                String variantKey = e.getKey().get(1);
                products.add(Obj.of("productId", productId, "variantId", variantKey.isEmpty() ? null : variantKey,
                        "available", JsNumbers.dec(e.getValue().divide(factor, 6, RoundingMode.DOWN))));
            }
        }
        return Obj.of("locationId", location, "products", products, "menuItems", servings(orgId, cells));
    }

    /** Whole servings each inventory-tracked menu item can still make from its tracked ingredients. */
    private List<Map<String, Object>> servings(String orgId, Map<List<String>, BigDecimal> cells) {
        Map<String, BigDecimal> least = new LinkedHashMap<>();
        java.util.Set<String> unknown = new java.util.HashSet<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT mp.\"menuItemId\", mp.\"productId\", mp.\"variantId\","
                + " mp.quantity, mp.\"uomId\", p.\"uomId\" AS base FROM \"MenuProduct\" mp JOIN \"MenuItem\" m ON m.id ="
                + " mp.\"menuItemId\" JOIN \"Product\" p ON p.id = mp.\"productId\" WHERE mp.\"organizationId\" = ?"
                + " AND m.\"isInventoryTracked\" = true AND m.\"deletedAt\" IS NULL AND p.\"trackInventory\" = true")
                .param(orgId))) {
            String menuItemId = (String) r.get("menuItemId");
            BigDecimal factor = salesFactor((String) r.get("productId"), (String) r.get("base"), (String) r.get("uomId"));
            BigDecimal perServing = factor == null ? null : SqlRows.dec(r, "quantity").multiply(factor);
            if (perServing == null || perServing.signum() <= 0) {
                unknown.add(menuItemId);
                continue;
            }
            BigDecimal available = cells.getOrDefault(java.util.Arrays.asList((String) r.get("productId"),
                    r.get("variantId") == null ? "" : (String) r.get("variantId")), BigDecimal.ZERO);
            BigDecimal can = available.signum() <= 0 ? BigDecimal.ZERO : available.divide(perServing, 0, RoundingMode.DOWN);
            least.merge(menuItemId, can, BigDecimal::min);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        least.forEach((menuItemId, n) -> {
            if (!unknown.contains(menuItemId)) {
                out.add(Obj.of("menuItemId", menuItemId, "servings", n.longValue()));
            }
        });
        return out;
    }

    /** Base units per 1 {@code unit} of the product: 1 for its base unit or no unit, null when it does not convert. */
    private BigDecimal salesFactor(String productId, String baseUomId, String unit) {
        if (unit == null || unit.isEmpty() || unit.equals(baseUomId)) {
            return BigDecimal.ONE;
        }
        BigDecimal f = uom.tryFactorToBase(productId, unit);
        return f == null || f.signum() <= 0 ? null : f;
    }

    private static List<String> cell(Map<String, Object> row) {
        return java.util.Arrays.asList((String) row.get("productId"),
                row.get("variantKey") == null ? "" : (String) row.get("variantKey"));
    }

    /** The register location of the shift, as the sale resolves it. */
    private String sessionLocation(String orgId, String cashSessionId) {
        if (cashSessionId == null || cashSessionId.isBlank()) {
            return null;
        }
        Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\", cr.\"locationId\" FROM"
                + " \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ?"
                + " AND cs.\"organizationId\" = ?").params(cashSessionId, orgId));
        return s == null ? null : s.get("registerLocationId") != null ? (String) s.get("registerLocationId")
                : (String) s.get("locationId");
    }
}
