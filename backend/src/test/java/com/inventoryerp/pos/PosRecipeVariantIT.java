package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * POS terminals readiness W3 (V863): a recipe ingredient or a combo component may be one variant of a product. The
 * sale issues that variant's stock (not the product's variant-less cell, which a product kept per variant does not
 * have), the per-line snapshot keeps the variant, and a restock refund of a recipe line brings the units back to the
 * same variant (a combo line is never restocked, as before).
 */
class PosRecipeVariantIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    PosInvoiceService billing;

    final String pin = String.valueOf(10_000_000 + (int) (Math.random() * 89_999_999));
    String sfx;
    String adminId;
    String warehouseId;
    String registerId;
    String sessionId;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        warehouseId = pinPosWarehouse();
        ok(200, "PUT", "/settings/inventory.stockPostingTiming", Map.of("value", "at_invoice"));
        ok(201, "POST", "/pos/override/pin", Map.of("pin", pin));
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "PRV-" + sfx, "name", "Variant till " + sfx))
                .get("id").asString();
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        releaseHeldOrders();
        forceCloseSessions(List.of(registerId));
    }

    Res keyed(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    /** A stock-tracked product kept per variant: two variants, 20 units of each, none without a variant. */
    String[] variantProduct(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true,"
                + " 'AVCO', 0, 100, now())").params(id, demoOrg, "PRV-" + UUID.randomUUID().toString().substring(0, 8),
                        name + " " + sfx).update();
        String[] out = {id, UUID.randomUUID().toString(), UUID.randomUUID().toString()};
        for (int i = 1; i <= 2; i++) {
            jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"updatedAt\")"
                    + " VALUES (?, ?, ?, ?, now())").params(out[i], demoOrg, id, i == 1 ? "Small" : "Large").update();
            String variantId = out[i];
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> {
                StockMove mv = StockMove.of(id, warehouseId, BigDecimal.valueOf(20)).unitCost(BigDecimal.TEN);
                mv.variantId = variantId;
                return stock.receive(mv);
            });
        }
        return out;
    }

    BigDecimal onHand(String productId, String variantId) {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ? AND \"variantKey\" = ?")
                .params(productId, variantId == null ? "" : variantId).query(BigDecimal.class).single();
    }

    String settleAndPost(String orderId, int total) {
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", total))));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        drainOutboxFully();
        for (String job : jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"orderId\" = ? AND status <> 'done'")
                .param(orderId).query(String.class).list()) {
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> billing.processStockPostingJob(job));
        }
        assertThat(jdbc.sql("SELECT status FROM \"StockPostingJob\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).list()).as("the sale's stock posting finished").allMatch("done"::equals);
        return paid.body().get("invoiceId").asString();
    }

    void refundAll(String invoiceId) {
        Res refunded = keyed("POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("stockDisposition", "restock",
                "reason", "Unopened", "overrideById", adminId, "overridePin", pin, "cashSessionId", sessionId));
        assertThat(refunded.status()).as(refunded.raw().body()).isIn(200, 201);
        drainOutboxFully();
    }

    @Test
    @DisplayName("recipe: the ingredient's variant is saved, issued by the sale, kept on the snapshot and restocked by"
            + " a refund")
    void recipeIngredientVariant() {
        String[] milk = variantProduct("Milk");
        JsonNode item = ok(201, "POST", "/pos/menu/items", Map.of("name", "Latte " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(Map.of("productId", milk[0], "variantId", milk[2],
                        "quantity", 2))));
        String menuItemId = item.get("id").asString();
        JsonNode saved = item.get("ingredients").get(0);
        assertThat(saved.get("variantId").asString()).isEqualTo(milk[2]);
        assertThat(saved.get("variant").get("name").asString()).isEqualTo("Large");

        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(Map.of("menuItemId", menuItemId, "description", "Latte",
                        "quantity", 3, "unitPrice", 100)))).get("id").asString();
        String invoiceId = settleAndPost(orderId, 300);
        assertThat(onHand(milk[0], milk[2])).as("3 lattes x 2 of the Large variant").isEqualByComparingTo("14");
        assertThat(onHand(milk[0], milk[1])).as("the other variant is untouched").isEqualByComparingTo("20");
        assertThat(onHand(milk[0], null)).as("nothing left the variant-less cell").isEqualByComparingTo("0");
        assertThat(jdbc.sql("SELECT \"variantId\" FROM \"InvoiceItemRecipeIngredient\" WHERE \"invoiceId\" = ?"
                + " AND \"productId\" = ?").params(invoiceId, milk[0]).query(String.class).list())
                .as("the snapshot row names the variant").containsExactly(milk[2]);

        refundAll(invoiceId);
        assertThat(onHand(milk[0], milk[2])).as("the refund restocks the variant it was issued from")
                .isEqualByComparingTo("20");
        assertThat(onHand(milk[0], null)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("recipe: the same product may appear once per variant; a variant of another product is refused")
    void recipeValidation() {
        String[] syrup = variantProduct("Syrup");
        String[] other = variantProduct("Other");
        JsonNode both = ok(201, "POST", "/pos/menu/items", Map.of("name", "Mix " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(
                        Map.of("productId", syrup[0], "variantId", syrup[1], "quantity", 1),
                        Map.of("productId", syrup[0], "variantId", syrup[2], "quantity", 1))));
        assertThat(both.get("ingredients").size()).isEqualTo(2);

        Res twice = as("POST", "/pos/menu/items", Map.of("name", "Twice " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(
                        Map.of("productId", syrup[0], "variantId", syrup[1], "quantity", 1),
                        Map.of("productId", syrup[0], "variantId", syrup[1], "quantity", 1))));
        assertThat(twice.status()).isEqualTo(400);
        assertThat(twice.body().get("message").asString()).isEqualTo("A product can appear only once in a menu recipe");

        Res foreign = as("POST", "/pos/menu/items", Map.of("name", "Foreign " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(Map.of("productId", syrup[0], "variantId", other[1],
                        "quantity", 1))));
        assertThat(foreign.status()).isEqualTo(400);
        assertThat(foreign.body().get("message").asString())
                .isEqualTo("Recipe ingredient variant does not belong to its product");
    }

    @Test
    @DisplayName("combo: the component's variant is saved, issued by the sale and kept on the snapshot")
    void comboComponentVariant() {
        String[] shirt = variantProduct("Shirt");
        JsonNode combo = ok(201, "POST", "/pos/modifiers/combos", Map.of("name", "Bundle " + sfx, "price", 150,
                "items", List.of(Map.of("productId", shirt[0], "variantId", shirt[1], "quantity", 2))));
        String comboId = combo.get("id").asString();
        JsonNode listed = ok(200, "GET", "/pos/modifiers/combos/" + comboId, null);
        assertThat(listed.get("items").get(0).get("variantId").asString()).isEqualTo(shirt[1]);

        Res foreign = as("POST", "/pos/modifiers/combos", Map.of("name", "Bad bundle " + sfx, "price", 150,
                "items", List.of(Map.of("productId", shirt[0], "variantId", UUID.randomUUID().toString(), "quantity",
                        1))));
        assertThat(foreign.status()).isEqualTo(400);
        assertThat(foreign.body().get("message").asString())
                .isEqualTo("Combo component variant does not belong to its product");

        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(Map.of("comboId", comboId, "description", "Bundle",
                        "quantity", 1, "unitPrice", 150)))).get("id").asString();
        String invoiceId = settleAndPost(orderId, 150);
        assertThat(onHand(shirt[0], shirt[1])).as("1 bundle x 2 of the Small variant").isEqualByComparingTo("18");
        assertThat(onHand(shirt[0], shirt[2])).isEqualByComparingTo("20");
        assertThat(onHand(shirt[0], null)).isEqualByComparingTo("0");

        assertThat(jdbc.sql("SELECT \"variantId\" FROM \"InvoiceItemRecipeIngredient\" WHERE \"invoiceId\" = ?"
                + " AND \"productId\" = ?").params(invoiceId, shirt[0]).query(String.class).list())
                .as("the snapshot row names the variant").containsExactly(shirt[1]);

        // Unchanged rule: a combo line is never restocked by a refund (it names no product of its own).
        Res refunded = keyed("POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("stockDisposition", "restock",
                "reason", "Unopened", "overrideById", adminId, "overridePin", pin, "cashSessionId", sessionId));
        assertThat(refunded.status()).isEqualTo(400);
        assertThat(refunded.body().get("message").asString()).isEqualTo("Cannot restock this line type");
        assertThat(onHand(shirt[0], shirt[1])).isEqualByComparingTo("18");
    }

    @Test
    @DisplayName("INV-prod A6: an ingredient or component of a product kept per variant must name the variant; ones"
            + " saved before the rule are listed by the integrity report")
    void variantMustBeNamed() {
        String[] gin = variantProduct("Gin");
        jdbc.sql("UPDATE \"Product\" SET \"hasVariants\" = true WHERE id = ?").param(gin[0]).update();
        Res recipe = as("POST", "/pos/menu/items", Map.of("name", "Tonic " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(Map.of("productId", gin[0], "quantity", 1))));
        assertThat(recipe.status()).as(recipe.raw().body()).isEqualTo(400);
        assertThat(recipe.body().get("message").asString()).isEqualTo("Choose a variant for Gin " + sfx);
        Res combo = as("POST", "/pos/modifiers/combos", Map.of("name", "Pair " + sfx, "price", 150, "items",
                List.of(Map.of("productId", gin[0], "quantity", 1))));
        assertThat(combo.status()).as(combo.raw().body()).isEqualTo(400);
        assertThat(combo.body().get("message").asString()).isEqualTo("Choose a variant for Gin " + sfx);

        String item = ok(201, "POST", "/pos/menu/items", Map.of("name", "Old tonic " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(Map.of("productId", gin[0], "variantId", gin[1],
                        "quantity", 1)))).get("id").asString();
        assertThat(recipesWithoutVariant(item)).isZero();
        jdbc.sql("UPDATE \"MenuProduct\" SET \"variantId\" = NULL WHERE \"menuItemId\" = ?").param(item).update();
        assertThat(recipesWithoutVariant(item)).isEqualTo(1);

        // an item that issues no stock needs no variant, until tracking is switched on
        String untracked = ok(201, "POST", "/pos/menu/items", Map.of("name", "Garnish " + sfx, "basePrice", 100,
                "isInventoryTracked", false, "ingredients", List.of(Map.of("productId", gin[0], "quantity", 1))))
                .get("id").asString();
        assertThat(recipesWithoutVariant(untracked)).isZero();
        Res on = as("PATCH", "/pos/menu/items/" + untracked, Map.of("isInventoryTracked", true));
        assertThat(on.status()).as(on.raw().body()).isEqualTo(400);
        assertThat(on.body().get("message").asString()).isEqualTo("Choose a variant for Gin " + sfx);
        Res finished = as("POST", "/manufacturing/production-orders/finished-goods/" + gin[0] + "/menu-item", null);
        assertThat(finished.status()).as(finished.raw().body()).isEqualTo(400);
        assertThat(finished.body().get("message").asString()).isEqualTo("Choose a variant for Gin " + sfx);
        jdbc.sql("UPDATE \"MenuProduct\" SET \"variantId\" = ? WHERE \"menuItemId\" = ?").params(gin[1], item).update();
    }

    private long recipesWithoutVariant(String menuItemId) {
        for (JsonNode c : ok(200, "GET", "/inventory/reports/integrity", null).get("reportOnlyChecks")) {
            if ("recipe_variant_missing".equals(c.get("key").asString())) {
                long n = 0;
                for (JsonNode r : c.get("rows")) {
                    n += menuItemId.equals(r.path("itemId").asString()) ? 1 : 0;
                }
                return n;
            }
        }
        throw new AssertionError("no recipe_variant_missing check");
    }
}
