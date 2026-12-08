package com.inventoryerp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Owner request 2026-12-08: adjust the stock of a product variant against the variant's own figure.
 * {@code GET /inventory/items/{id}/variant-stock} gives the on-hand per variant at a location; adjustment, waste,
 * stock-out and transfer lines name their variant ({@code variantName}); the item detail names each quant's variant.
 */
class VariantStockAdjustmentIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    String locA;
    String locB;
    String adminId;

    @BeforeAll
    void fixtures() {
        locA = ok(201, "POST", "/inventory/locations", Map.of("code", "VSA-" + sfx, "name", "Variant stock A " + sfx,
                "type", "warehouse")).get("id").asString();
        locB = ok(201, "POST", "/inventory/locations", Map.of("code", "VSB-" + sfx, "name", "Variant stock B " + sfx,
                "type", "warehouse")).get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
    }

    String product(String org, boolean hasVariants) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"hasVariants\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'stockable', true, 'AVCO', 40, 100, ?, now())").params(id, org, "VSA-"
                        + UUID.randomUUID().toString().substring(0, 8), "Tee " + sfx, hasVariants).update();
        return id;
    }

    String variant(String product, String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"isActive\","
                + " \"combinationKey\", \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, now())").params(id, demoOrg, product,
                        name, id).update();
        return id;
    }

    void archive(String variantId) {
        jdbc.sql("UPDATE \"ProductVariant\" SET \"isActive\" = false WHERE id = ?").param(variantId).update();
    }

    void receive(String product, String variantId, String loc, int qty) {
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm).executeWithoutResult(
                s -> stock.receive(StockMove.of(product, loc, BigDecimal.valueOf(qty)).variant(variantId)
                        .unitCost(new BigDecimal("40")))));
    }

    /** A quant without a variant, as left by stock received before the product got variants. */
    void legacyStock(String product, String loc, String qty) {
        jdbc.sql("INSERT INTO \"StockItem\" (id, \"organizationId\", \"productId\", \"locationId\", \"variantKey\","
                + " quantity, \"runningAverageCost\", \"updatedAt\") VALUES (?, ?, ?, ?, '', ?, 40, now())").params(
                        UUID.randomUUID().toString(), demoOrg, product, loc, new BigDecimal(qty)).update();
    }

    BigDecimal quant(String product, String variantId, String loc) {
        return jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ? AND \"variantKey\" = ?"
                + " AND \"locationId\" = ?").params(product, variantId == null ? "" : variantId, loc)
                .query(BigDecimal.class).single();
    }

    /** variant-stock rows keyed by variant name ("(none)" for stock without a variant). */
    Map<String, JsonNode> byName(JsonNode rows) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        rows.forEach(r -> out.put(r.get("variantId").isNull() ? "(none)" : r.get("name").asString(), r));
        return out;
    }

    JsonNode adjustment(String product, String variantId, int counted) {
        Map<String, Object> line = new HashMap<>(Map.of("productId", product, "qtyActual", counted));
        if (variantId != null) {
            line.put("variantId", variantId);
        }
        return ok(200, "POST", "/inventory/adjustments", Map.of("locationId", locA, "responsibleById", adminId,
                "approvedById", adminId, "reason", "cycle_count", "items", List.of(line)));
    }

    @Test
    @DisplayName("variant-stock: on-hand per variant at one location or all; an archived variant still holding stock and"
            + " stock held without a variant are listed; an archived variant without stock is not")
    void variantStockPerLocation() {
        String p = product(demoOrg, true);
        String red = variant(p, "Red");
        String blue = variant(p, "Blue");
        String old = variant(p, "Old");
        String gone = variant(p, "Gone");
        receive(p, red, locA, 5);
        receive(p, blue, locB, 2);
        receive(p, old, locA, 1);
        archive(old);
        archive(gone);
        legacyStock(p, locA, "3");

        Map<String, JsonNode> atA = byName(ok(200, "GET", "/inventory/items/" + p + "/variant-stock?locationId=" + locA,
                null));
        assertThat(atA.keySet()).containsExactly("Blue", "Red", "Old", "(none)");
        assertThat(atA.get("Red").get("quantity").asDouble()).isEqualTo(5);
        assertThat(atA.get("Blue").get("quantity").asDouble()).isZero();
        assertThat(atA.get("Old").get("quantity").asDouble()).isEqualTo(1);
        assertThat(atA.get("Old").get("isActive").asBoolean()).isFalse();
        assertThat(atA.get("(none)").get("quantity").asDouble()).isEqualTo(3);

        Map<String, JsonNode> all = byName(ok(200, "GET", "/inventory/items/" + p + "/variant-stock", null));
        assertThat(all.get("Blue").get("quantity").asDouble()).isEqualTo(2);
        assertThat(all.get("Red").get("quantity").asDouble()).isEqualTo(5);

        // A product without variants: its one quant is the row without a variant.
        String plain = product(demoOrg, false);
        receive(plain, null, locA, 4);
        JsonNode plainRows = ok(200, "GET", "/inventory/items/" + plain + "/variant-stock?locationId=" + locA, null);
        assertThat(plainRows).hasSize(1);
        assertThat(plainRows.get(0).get("variantId").isNull()).isTrue();
        assertThat(plainRows.get(0).get("quantity").asDouble()).isEqualTo(4);

        assertThat(as("GET", "/inventory/items/" + UUID.randomUUID() + "/variant-stock", null).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("a variant is adjusted against its own on-hand: the line snapshots the variant's figure, posting"
            + " changes that variant only, and the list, the detail and the item detail name the variant")
    void adjustOneVariant() {
        String p = product(demoOrg, true);
        String red = variant(p, "Red");
        String blue = variant(p, "Blue");
        receive(p, red, locA, 5);
        receive(p, blue, locA, 7);

        JsonNode adj = adjustment(p, red, 8);
        JsonNode line = adj.get("items").get(0);
        assertThat(line.get("qtySystem").asDouble()).isEqualTo(5);
        assertThat(line.get("qtyDiff").asDouble()).isEqualTo(3);
        assertThat(line.get("variantName").asString()).isEqualTo("Red");

        String id = adj.get("id").asString();
        JsonNode posted = ok(200, "POST", "/inventory/adjustments/" + id + "/approve", Map.of());
        assertThat(posted.get("items").get(0).get("variantName").asString()).isEqualTo("Red");
        assertThat(quant(p, red, locA)).isEqualByComparingTo("8");
        assertThat(quant(p, blue, locA)).isEqualByComparingTo("7");

        JsonNode listed = null;
        for (JsonNode d : ok(200, "GET", "/inventory/adjustments?status=completed", null)) {
            if (id.equals(d.get("id").asString())) {
                listed = d;
            }
        }
        assertThat(listed).as("posted adjustment in the list").isNotNull();
        assertThat(listed.get("items").get(0).get("variantName").asString()).isEqualTo("Red");

        // A line without a variant says so (null), so a screen can tell the two apart.
        String plain = product(demoOrg, false);
        receive(plain, null, locA, 2);
        JsonNode plainAdj = adjustment(plain, null, 1);
        assertThat(plainAdj.get("items").get(0).get("variantName").isNull()).isTrue();

        JsonNode detail = ok(200, "GET", "/inventory/items/" + p + "?locationId=" + locA, null);
        assertThat(detail.get("product").get("hasVariants").asBoolean()).isTrue();
        Map<String, Double> perVariant = new HashMap<>();
        detail.get("items").forEach(i -> perVariant.put(i.get("variant").get("name").asString(),
                i.get("quantity").asDouble()));
        assertThat(perVariant).containsEntry("Red", 8.0).containsEntry("Blue", 7.0);
    }

    @Test
    @DisplayName("stock held without a variant can be counted down without naming one; a count that would grow it needs"
            + " a variant")
    void legacyStockWithoutVariant() {
        String p = product(demoOrg, true);
        variant(p, "Red");
        legacyStock(p, locA, "3");

        JsonNode down = adjustment(p, null, 1);
        assertThat(down.get("items").get(0).get("qtySystem").asDouble()).isEqualTo(3);
        ok(200, "POST", "/inventory/adjustments/" + down.get("id").asString() + "/approve", Map.of());
        assertThat(quant(p, null, locA)).isEqualByComparingTo("1");

        JsonNode up = adjustment(p, null, 5);
        Res refused = as("POST", "/inventory/adjustments/" + up.get("id").asString() + "/approve", Map.of());
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.raw().body()).contains("Choose a variant for");
        assertThat(quant(p, null, locA)).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("variant-stock needs inventory:read, honours the user's data access and never reads another"
            + " organisation's product")
    void accessAndIsolation() {
        String p = product(demoOrg, true);
        String red = variant(p, "Red");
        receive(p, red, locA, 5);
        receive(p, red, locB, 2);

        String noInventory = tokenHolding(Permissions.PRODUCT__READ);
        Res denied = call("GET", "/inventory/items/" + p + "/variant-stock", null, noInventory);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.body().get("message").asString())
                .isEqualTo("Missing required permission(s): " + Permissions.INVENTORY__READ);

        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "Branch B keeper " + sfx,
                        Permissions.ALL.toArray(String[]::new)).update();
        String email = "vsa-b-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";
        String userId = createUser(demoOrg, email, "Keeper@12345", role);
        ok(200, "PUT", "/user-data-scopes/" + userId, Map.of("branchIds", List.of(), "locationIds", List.of(locB)));
        String tokenB = login("DEMO", email, "Keeper@12345");
        Res outside = call("GET", "/inventory/items/" + p + "/variant-stock?locationId=" + locA, null, tokenB);
        assertThat(outside.status()).isEqualTo(403);
        assertThat(outside.body().get("message").asString()).isEqualTo("This location is outside your data access");
        Res scoped = call("GET", "/inventory/items/" + p + "/variant-stock", null, tokenB);
        assertThat(scoped.status()).as(scoped.raw().body()).isEqualTo(200);
        assertThat(byName(scoped.body()).get("Red").get("quantity").asDouble()).as("only location B").isEqualTo(2);

        String foreign = product(otherOrg, true);
        assertThat(as("GET", "/inventory/items/" + foreign + "/variant-stock", null).status()).isEqualTo(404);
    }
}
