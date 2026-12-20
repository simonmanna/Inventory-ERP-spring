package com.inventoryerp.pos.application;

import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The stock a POS order line consumes, frozen per line (Phase I2 / audit U-4): a menu item's recipe and variant
 * multiplier, a combo's components, and the paid modifiers' and accompaniments' components, each with its unit and
 * frozen factor. The sale's stock-posting job stores these entries as its {@code recipeSnapshot}; kitchen waste (IIP
 * P2-2) reads the same entries, so a voided line wastes exactly what its sale would have issued.
 */
@Component
public class PosStockSnapshot {

    private final JdbcClient jdbc;
    private final UomConversionService uom;

    public PosStockSnapshot(JdbcClient jdbc, UomConversionService uom) {
        this.jdbc = jdbc;
        this.uom = uom;
    }

    /**
     * The snapshot entry of one order item (with its {@code modifiers} attached), or null when the line has no recipe,
     * combo or extras to freeze (a plain product line issues itself).
     */
    public Map<String, Object> entry(Map<String, Object> item, String orgId) {
        Map<String, Object> entry = null;
        if (item.get("menuItemId") != null) {
            Boolean tracked = jdbc.sql("SELECT \"isInventoryTracked\" FROM \"MenuItem\" WHERE id = ? AND \"organizationId\" = ?"
                    + " AND \"deletedAt\" IS NULL").params(item.get("menuItemId"), orgId).query(Boolean.class)
                    .optional().orElse(null);
            List<Map<String, Object>> ingredients = new ArrayList<>();
            for (Map<String, Object> ing : SqlRows.list(jdbc.sql("SELECT \"productId\", \"variantId\", quantity, \"uomId\""
                    + " FROM \"MenuProduct\" WHERE \"menuItemId\" = ? AND \"organizationId\" = ?")
                    .params(item.get("menuItemId"), orgId))) {
                ingredients.add(Obj.of("productId", ing.get("productId"), "variantId", ing.get("variantId"),
                        "quantity", PosSql.js(ing.get("quantity")),
                        "uomId", ing.get("uomId"), "uomFactor", frozenFactor(ing.get("productId"), ing.get("uomId"))));
            }
            Object multiplier = item.get("variantId") == null ? null : jdbc.sql("SELECT \"qtyMultiplier\" FROM"
                            + " \"MenuItemVariant\" WHERE id = ? AND \"menuItemId\" = ? AND \"organizationId\" = ?"
                            + " AND \"deletedAt\" IS NULL")
                    .params(item.get("variantId"), item.get("menuItemId"), orgId).query(PosSql.SCALAR).optional().orElse(null);
            entry = Obj.of("kind", "menu", "tracked", Boolean.TRUE.equals(tracked),
                    "multiplier", multiplier == null ? 1 : PosSql.js(multiplier), "ingredients", ingredients);
        } else if (item.get("comboId") != null) {
            List<Map<String, Object>> components = new ArrayList<>();
            boolean active = jdbc.sql("SELECT count(*) FROM \"Combo\" WHERE id = ? AND \"organizationId\" = ? AND \"isActive\" = true")
                    .params(item.get("comboId"), orgId).query(Long.class).single() > 0;
            if (active) {
                for (Map<String, Object> c : SqlRows.list(jdbc.sql("SELECT ci.id, ci.\"productId\", ci.\"variantId\", ci.quantity,"
                        + " p.\"trackInventory\", p.\"productType\"::text AS \"productType\", p.\"salesUomId\" FROM \"ComboItem\" ci"
                        + " LEFT JOIN \"Product\" p ON p.id = ci.\"productId\" WHERE ci.\"comboId\" = ?")
                        .param(item.get("comboId")))) {
                    components.add(Obj.of("id", c.get("id"), "productId", c.get("productId"),
                            "variantId", c.get("variantId"), "quantity", PosSql.js(c.get("quantity")), "trackInventory", Boolean.TRUE.equals(c.get("trackInventory")),
                            "productType", c.get("productType"), "uomId", c.get("salesUomId"),
                            "uomFactor", frozenFactor(c.get("productId"), c.get("salesUomId"))));
                }
            }
            entry = Obj.of("kind", "combo", "components", components);
        }
        List<Map<String, Object>> extras = extras(item, orgId);
        if (!extras.isEmpty()) {
            Map<String, Object> withExtras = entry == null ? new LinkedHashMap<>() : new LinkedHashMap<>(entry);
            if (withExtras.isEmpty()) {
                withExtras.put("kind", "extras");
            }
            withExtras.put("extras", extras);
            entry = withExtras;
        }
        return entry;
    }

    /**
     * IIP P2-2: the stock moves one entry stands for when {@code lineQty} units of the line leave, as
     * {@code {productId, quantity, uomId, uomFactor, variantId}} — the recipe scaled by its multiplier, the tracked combo
     * components, then the extras (a missing or non-positive consumption counts as 1, as the sale's issue does). An
     * untracked menu item has no recipe moves (null), but its extras still count.
     */
    public static List<Object[]> moves(Map<String, Object> entry, BigDecimal lineQty) {
        List<Object[]> out = new ArrayList<>();
        if (entry == null) {
            return out;
        }
        if ("menu".equals(entry.get("kind")) && Boolean.TRUE.equals(entry.get("tracked"))) {
            BigDecimal effective = Money.qtyMul(lineQty, entry.get("multiplier") == null ? 1 : entry.get("multiplier"));
            for (Object o : PosSql.list(entry.get("ingredients"))) {
                Map<String, Object> ing = PosSql.map(o);
                out.add(new Object[] {ing.get("productId"), Money.qtyMul(ing.get("quantity"), effective), ing.get("uomId"),
                        factorOf(ing), ing.get("variantId")});
            }
        } else if ("combo".equals(entry.get("kind"))) {
            for (Object o : PosSql.list(entry.get("components"))) {
                Map<String, Object> c = PosSql.map(o);
                if (!Boolean.TRUE.equals(c.get("trackInventory"))
                        || !List.of("stockable", "consumable").contains(String.valueOf(c.get("productType")))) {
                    continue;
                }
                out.add(new Object[] {c.get("productId"), Money.qtyMul(c.get("quantity"), lineQty), c.get("uomId"),
                        factorOf(c), c.get("variantId")});
            }
        }
        for (Object o : PosSql.list(entry.get("extras"))) {
            Map<String, Object> e = PosSql.map(o);
            BigDecimal consumption = e.get("quantity") == null ? null : Money.dec(e.get("quantity"));
            out.add(new Object[] {e.get("productId"), Money.qtyMul(lineQty, consumption != null && consumption.signum() > 0
                    ? consumption : BigDecimal.ONE), e.get("uomId"), factorOf(e), null});
        }
        return out;
    }

    /** The snapshot's frozen factor of a unit-bearing component (null for its unit, or for older snapshots). */
    static BigDecimal factorOf(Map<String, Object> component) {
        return component.get("uomId") == null || component.get("uomFactor") == null ? null
                : Money.dec(component.get("uomFactor"));
    }

    /**
     * Phase I2 (audit U-4): base units per 1 {@code uomId} of the product, frozen at checkout so a retried posting
     * issues what was sold even after a unit change; null (resolve at posting, as before) when no unit or no conversion.
     */
    String frozenFactor(Object productId, Object uomId) {
        if (productId == null || uomId == null) {
            return null;
        }
        BigDecimal f = uom.tryFactorToBase((String) productId, (String) uomId);
        return f == null ? null : f.stripTrailingZeros().toPlainString();
    }

    /**
     * Phase I2 (audit U-4): the paid modifiers' and accompaniments' stock components of an order item, with their
     * quantity, unit and frozen factor, so posting does not re-read a configuration edited after the sale.
     */
    private List<Map<String, Object>> extras(Map<String, Object> item, String orgId) {
        List<Map<String, Object>> extras = new ArrayList<>();
        for (Object o : PosSql.list(item.get("modifiers"))) {
            String modifierId = (String) PosSql.map(o).get("modifierId");
            if (modifierId == null) {
                continue;
            }
            Map<String, Object> mod = SqlRows.one(jdbc.sql("SELECT \"inventoryItemId\", \"consumptionQty\","
                    + " \"consumptionUomId\" FROM \"Modifier\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(modifierId, orgId));
            if (mod != null && mod.get("inventoryItemId") != null) {
                extras.add(extra(modifierId, "modifier", mod));
            }
        }
        List<String> accIds = PosSql.strings(item.get("accompanimentOptionIds"));
        if (!accIds.isEmpty()) {
            List<Object> params = new ArrayList<>(accIds);
            params.add(orgId);
            for (Map<String, Object> opt : SqlRows.list(jdbc.sql("SELECT id, \"inventoryItemId\", \"consumptionQty\","
                    + " \"consumptionUomId\" FROM \"AccompanimentOption\" WHERE id IN (" + PosSql.marks(accIds.size())
                    + ") AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(params))) {
                if (opt.get("inventoryItemId") != null) {
                    extras.add(extra((String) opt.get("id"), "accompaniment", opt));
                }
            }
        }
        return extras;
    }

    private Map<String, Object> extra(String componentId, String componentType, Map<String, Object> row) {
        return Obj.of("componentId", componentId, "componentType", componentType, "productId", row.get("inventoryItemId"),
                "quantity", row.get("consumptionQty") == null ? null : PosSql.js(row.get("consumptionQty")),
                "uomId", row.get("consumptionUomId"),
                "uomFactor", frozenFactor(row.get("inventoryItemId"), row.get("consumptionUomId")));
    }
}
