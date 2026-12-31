package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.pos.application.PosCatalogService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS terminals readiness W4: a cashier or waiter signs in with a till role that holds no back-office read
 * permission, so the till reads its registers, products, categories, barcodes and variants through routes of its
 * own. Those routes answer a till role, show no cost, and stay inside the organisation.
 */
class PosTillCatalogIT extends ApiTestSupport {

    /** What a till role does not hold, and the back-office lists stay closed to it. */
    static final List<String> BACK_OFFICE = List.of("product:read", "product_category:read", "cash_register:read",
            "user:read");

    String sfx;
    String categoryId;
    String productId;
    String variantProductId;
    String variantId;
    String barcode;
    String registerId;
    String closedRegisterId;
    String cashier;
    String waiter;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        barcode = "TC4" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        pinPosWarehouse();
        categoryId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ProductCategory\" (id, \"organizationId\", name, \"updatedAt\") VALUES (?, ?, ?, now())")
                .params(categoryId, demoOrg, "Till cat " + sfx).update();
        productId = product("Soap", false);
        jdbc.sql("UPDATE \"Product\" SET barcode = ?, \"categoryId\" = ? WHERE id = ?").params(barcode, categoryId,
                productId).update();
        List<String> uoms = jdbc.sql("SELECT id FROM \"UnitOfMeasure\" WHERE \"organizationId\" = ? ORDER BY id LIMIT 2")
                .param(demoOrg).query(String.class).list();
        unit(productId, uoms.get(0), true, true);
        unit(productId, uoms.get(1), true, false);
        variantProductId = product("Shirt", true);
        variantId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"costPrice\", \"updatedAt\")"
                + " VALUES (?, ?, ?, 'Large', 55, now())").params(variantId, demoOrg, variantProductId).update();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "TC4-" + sfx, "name", "W4 till " + sfx))
                .get("id").asString();
        closedRegisterId = ok(201, "POST", "/cash-registers", Map.of("code", "TC4X-" + sfx, "name", "W4 old till " + sfx))
                .get("id").asString();
        jdbc.sql("UPDATE \"CashRegister\" SET \"isActive\" = false WHERE id = ?").param(closedRegisterId).update();
        cashier = tokenHolding(tillRole("Cashier"));
        waiter = tokenHolding(tillRole("Waiter"));
    }

    /** The seeded till role's permissions, without the back-office reads this wave makes unnecessary. */
    String[] tillRole(String name) {
        List<String> held = new ArrayList<>(jdbc.sql("SELECT unnest(permissions) FROM \"Role\" WHERE"
                + " \"organizationId\" = ? AND name = ?").params(demoOrg, name).query(String.class).list());
        assertThat(held).as("the seeded %s role sells on a till", name).contains("pos:read");
        held.removeAll(BACK_OFFICE);
        return held.toArray(String[]::new);
    }

    String product(String name, boolean hasVariants) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"hasVariants\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'stockable', true, 'AVCO', 77, 100, ?, now())").params(id, demoOrg,
                        "TC4-" + UUID.randomUUID().toString().substring(0, 8), name + " " + sfx, hasVariants).update();
        return id;
    }

    void unit(String product, String uomId, boolean purchase, boolean sales) {
        jdbc.sql("INSERT INTO \"ProductUom\" (id, \"organizationId\", \"productId\", \"uomId\", factor, \"isPurchase\","
                + " \"isSales\", \"salePrice\", \"purchasePrice\", \"isActive\", \"updatedAt\") VALUES (?, ?, ?, ?, 12, ?, ?,"
                + " 1100, 900, true, now())").params(UUID.randomUUID().toString(), demoOrg, product, uomId, purchase, sales)
                .update();
    }

    JsonNode get(String path, String token) {
        Res r = call("GET", path, null, token);
        assertThat(r.status()).as(path + " -> " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    JsonNode row(JsonNode rows, String id) {
        for (JsonNode r : rows) {
            if (id.equals(r.get("id").asString())) {
                return r;
            }
        }
        return null;
    }

    List<String> ids(JsonNode rows) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.get("id").asString()));
        return out;
    }

    @Test
    @DisplayName("a till role reads the catalogue through the till routes while the back-office lists stay closed")
    void tillRoleReadsTheCatalogue() {
        for (String token : List.of(cashier, waiter)) {
            for (String path : List.of("/products?page=1&pageSize=1", "/product-categories", "/cash-registers",
                    "/product-variants?productId=" + variantProductId, "/products/resolve-barcode?code=" + barcode,
                    "/users?page=1&pageSize=1")) {
                assertThat(call("GET", path, null, token).status()).as(path).isEqualTo(403);
            }
            JsonNode page = get("/pos/catalog/products?page=1&pageSize=200&search=" + sfx, token);
            assertThat(ids(page.get("data"))).contains(productId, variantProductId);
            assertThat(ids(get("/pos/catalog/categories", token))).contains(categoryId);
            assertThat(get("/pos/catalog/resolve-barcode?code=" + barcode, token).get("productId").asString())
                    .isEqualTo(productId);
            assertThat(ids(get("/pos/catalog/variants?productId=" + variantProductId, token))).containsExactly(variantId);
        }
    }

    @Test
    @DisplayName("a product the lifecycle policy keeps off the till is flagged saleBlocked on the tile list and on a"
            + " scan; no other product carries the key")
    void lifecycleBlockedProductIsFlagged() {
        String tag = "LCB" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String design = UUID.randomUUID().toString();
        String released = UUID.randomUUID().toString();
        String designBarcode = "TC4D" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        for (String[] p : new String[][] {{design, "Prototype kerb", designBarcode}, {released, "Kerb", null}}) {
            jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                    + " \"costingMethod\", \"costPrice\", \"salesPrice\", barcode, \"updatedAt\") VALUES (?, ?, ?, ?,"
                    + " 'stockable', true, 'AVCO', 77, 100, ?, now())").params(p[0], demoOrg,
                            "TC4-" + UUID.randomUUID().toString().substring(0, 8), p[1] + " " + tag, p[2]).update();
        }
        ok(201, "POST", "/manufacturing/plm/items", Map.of("productId", design, "lifecycleState", "design"));

        JsonNode till = get("/pos/catalog/products?page=1&pageSize=200&search=" + tag, cashier);
        assertThat(ids(till.get("data"))).containsExactlyInAnyOrder(design, released);
        assertThat(row(till.get("data"), design).get(PosCatalogService.SALE_BLOCKED).asBoolean())
                .as("the till is told not to offer a product still in design").isTrue();
        assertThat(row(till.get("data"), released).has(PosCatalogService.SALE_BLOCKED))
                .as("a product the till may sell has no such key").isFalse();
        JsonNode scan = get("/pos/catalog/resolve-barcode?code=" + designBarcode, cashier);
        assertThat(scan.get("product").get(PosCatalogService.SALE_BLOCKED).asBoolean()).isTrue();
    }

    @Test
    @DisplayName("products: paged, searched and filtered as the back-office list, cut down to what a sale needs")
    void productsShowNoCost() {
        JsonNode office = ok(200, "GET", "/products?page=1&pageSize=200&search=" + sfx, null);
        JsonNode till = get("/pos/catalog/products?page=1&pageSize=200&search=" + sfx, cashier);
        assertThat(ids(till.get("data"))).as("same rows in the same order").isEqualTo(ids(office.get("data")));
        assertThat(till.get("meta")).isEqualTo(office.get("meta"));
        assertThat(row(office.get("data"), productId).get("costPrice").asInt()).as("the back office sees the cost")
                .isEqualTo(77);

        JsonNode soap = row(till.get("data"), productId);
        assertThat(soap.propertyNames()).isSubsetOf(PosCatalogService.PRODUCT_FIELDS);
        assertThat(soap.propertyNames()).contains("id", "code", "name", "barcode", "salesPrice", "categoryId", "category",
                "hasVariants", "serialTracking", "taxInclusive", "isActive", "units", "packagings");
        assertThat(soap.propertyNames()).doesNotContain("costPrice", "costingMethod", "supplierId", "purchaseUomId",
                "purchaseUom", "inventoryAccountOverrideId", "cogsAccountOverrideId");
        assertThat(soap.get("salesPrice").asInt()).isEqualTo(100);
        assertThat(soap.get("category").propertyNames()).as("no ledger account of the category").containsOnly("id", "name");
        assertThat(soap.get("units")).as("a unit the product is only bought in is not sent").hasSize(1);
        assertThat(soap.get("units").get(0).propertyNames()).contains("uomId", "factor", "salePrice")
                .doesNotContain("purchasePrice", "isPurchase");
        assertThat(till.toString()).doesNotContain("costPrice").doesNotContain("purchasePrice");

        JsonNode inCategory = get("/pos/catalog/products?page=1&pageSize=200&categoryId=" + categoryId, cashier);
        assertThat(ids(inCategory.get("data"))).containsExactly(productId);

        jdbc.sql("UPDATE \"Product\" SET \"isActive\" = false WHERE id = ?").param(variantProductId).update();
        try {
            assertThat(ids(get("/pos/catalog/products?page=1&pageSize=200&search=" + sfx, cashier).get("data")))
                    .as("a product taken off sale leaves the till").containsExactly(productId);
        } finally {
            jdbc.sql("UPDATE \"Product\" SET \"isActive\" = true WHERE id = ?").param(variantProductId).update();
        }
    }

    @Test
    @DisplayName("ask which unit is sold: off until it is ticked, kept by other edits, and the till is told on the tile, a"
            + " scan and a lookup")
    void asksForTheUnit() {
        String tag = "AU" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String code = "TC4U" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String id = ok(201, "POST", "/products", Map.of("code", tag, "name", "Cigarettes " + tag, "barcode", code))
                .get("id").asString();
        assertThat(ok(200, "GET", "/products/" + id, null).get("askUnitAtTill").asBoolean()).as("off to begin with").isFalse();
        assertThat(tile(tag, id).get("askUnitAtTill").asBoolean()).isFalse();

        assertThat(ok(200, "PATCH", "/products/" + id, Map.of("askUnitAtTill", true)).get("askUnitAtTill").asBoolean())
                .isTrue();
        ok(200, "PATCH", "/products/" + id, Map.of("description", "By the piece")); // an absent key keeps it
        assertThat(tile(tag, id).get("askUnitAtTill").asBoolean()).isTrue();
        assertThat(get("/pos/catalog/resolve-barcode?code=" + code, cashier).get("product").get("askUnitAtTill").asBoolean())
                .isTrue();
        assertThat(get("/pos/lookup?sku=" + code, cashier).get(0).get("askUnitAtTill").asBoolean()).isTrue();

        String made = ok(201, "POST", "/products", Map.of("code", tag + "-2", "name", "Sweets " + tag, "askUnitAtTill", true))
                .get("id").asString();
        assertThat(tile(tag, made).get("askUnitAtTill").asBoolean()).as("ticked on a new product").isTrue();
        assertThat(ok(200, "PATCH", "/products/" + made, Map.of("askUnitAtTill", false)).get("askUnitAtTill").asBoolean())
                .isFalse();
    }

    @Test
    @DisplayName("a selling unit says whether full ones have the pack price: only where the company switched that on")
    void unitsSayWhetherTheyArePacks() {
        Boolean before = jdbc.sql("SELECT \"packPricing\" FROM \"PricingPolicy\" WHERE \"organizationId\" = ?")
                .param(demoOrg).query(Boolean.class).optional().orElse(false);
        try {
            ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", false));
            assertThat(tile(sfx, productId).get("units").get(0).get(PosCatalogService.PACK).asBoolean()).isFalse();
            ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", true));
            assertThat(tile(sfx, productId).get("units").get(0).get(PosCatalogService.PACK).asBoolean()).isTrue();
        } finally {
            ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", before));
        }
    }

    /** One product as the till's tile list has it. */
    JsonNode tile(String search, String id) {
        return row(get("/pos/catalog/products?page=1&pageSize=200&search=" + search, cashier).get("data"), id);
    }

    @Test
    @DisplayName("categories, barcode and variants: the till's fields only, no cost")
    void categoriesBarcodeAndVariants() {
        JsonNode category = row(get("/pos/catalog/categories", cashier), categoryId);
        assertThat(category.propertyNames()).containsOnly("id", "name", "parentId");
        assertThat(category.get("name").asString()).isEqualTo("Till cat " + sfx);

        JsonNode hit = get("/pos/catalog/resolve-barcode?code=" + barcode, cashier);
        assertThat(hit.get("quantity").asInt()).isEqualTo(1);
        assertThat(hit.get("product").get("id").asString()).isEqualTo(productId);
        assertThat(hit.toString()).doesNotContain("costPrice").doesNotContain("purchasePrice");
        Res unknown = call("GET", "/pos/catalog/resolve-barcode?code=NOPE-" + sfx, null, cashier);
        assertThat(unknown.status()).isEqualTo(200);
        assertThat(unknown.raw().body()).as("nothing matches: an empty answer, as the back-office route").isIn("", "null");

        JsonNode variants = get("/pos/catalog/variants?productId=" + variantProductId, cashier);
        assertThat(variants.get(0).propertyNames()).contains("id", "productId", "name", "displayName", "salesPrice")
                .doesNotContain("costPrice");
        assertThat(variants.get(0).get("displayName").asString()).isEqualTo("Shirt " + sfx + " (Large)");
        assertThat(get("/pos/catalog/variants?productId=" + productId, cashier)).as("a product without variants").isEmpty();
        assertThat(get("/pos/catalog/variants", cashier)).as("no product named").isEmpty();
    }

    @Test
    @DisplayName("registers: the active ones for whoever may open a shift, without the drawer account")
    void registersForTheTill() {
        JsonNode registers = get("/cash-registers/for-till", cashier);
        assertThat(ids(registers)).contains(registerId).doesNotContain(closedRegisterId);
        JsonNode mine = row(registers, registerId);
        assertThat(mine.propertyNames()).containsOnly("id", "code", "name", "branchId", "locationId");
        assertThat(mine.get("code").asString()).isEqualTo("TC4-" + sfx);
        assertThat(mine.get("name").asString()).isEqualTo("W4 till " + sfx);

        // A waiter does not open shifts (no cash_session:open), so the list is not theirs to read.
        Res refused = call("GET", "/cash-registers/for-till", null, tokenHolding("pos:read"));
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("message").asString())
                .isEqualTo("Missing required permission(s): cash_session:open");
    }

    @Test
    @DisplayName("open shift for the till: a waiter sees which shift is open on the register, without any amount")
    void openShiftForTheTill() {
        assertThat(call("GET", "/cash-sessions/open-for-till?registerId=" + registerId, null, waiter).raw().body())
                .as("no shift open yet").isIn("", "null");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0), h);
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        try {
            // The seeded Waiter role does not hold cash_session:read, so the back-office lookup stays closed to it.
            Res office = call("GET", "/cash-sessions/open?registerId=" + registerId, null, waiter);
            assertThat(office.status()).isEqualTo(403);
            assertThat(office.body().get("message").asString())
                    .isEqualTo("Missing required permission(s): cash_session:read");

            JsonNode shift = get("/cash-sessions/open-for-till?registerId=" + registerId, waiter);
            assertThat(shift.propertyNames()).containsOnly("id", "cashRegisterId", "userId", "status", "openedAt",
                    "cashRegister");
            assertThat(shift.get("id").asString()).isEqualTo(opened.body().get("id").asString());
            assertThat(shift.get("status").asString()).isEqualTo("open");
            assertThat(shift.get("cashRegister").propertyNames()).containsOnly("id", "code", "name", "branchId",
                    "locationId");
            assertThat(shift.get("cashRegister").get("code").asString()).isEqualTo("TC4-" + sfx);
            // Without a register the answer is the caller's own shift: the waiter has none, the opener has this one.
            assertThat(call("GET", "/cash-sessions/open-for-till", null, waiter).raw().body()).isIn("", "null");
            assertThat(get("/cash-sessions/open-for-till", adminToken).get("status").asString()).isEqualTo("open");

            // W5: a device that knows no register (a waiter's own tablet) lists the open shifts and joins one.
            JsonNode mineOpen = null;
            for (JsonNode t : get("/cash-sessions/open-tills", waiter)) {
                if (t.get("id").asString().equals(opened.body().get("id").asString())) {
                    mineOpen = t;
                }
            }
            assertThat(mineOpen).as("the open shift is offered to the waiter").isNotNull();
            assertThat(mineOpen.propertyNames()).containsOnly("id", "cashRegisterId", "userId", "status", "openedAt",
                    "cashierName", "cashRegister");
            assertThat(mineOpen.get("cashRegister").propertyNames()).containsOnly("id", "code", "name", "branchId",
                    "locationId", "branchName");
            assertThat(mineOpen.get("cashRegister").get("code").asString()).isEqualTo("TC4-" + sfx);
            Res tillsRefused = call("GET", "/cash-sessions/open-tills", null, tokenHolding("cash_session:open"));
            assertThat(tillsRefused.status()).isEqualTo(403);
            assertThat(tillsRefused.body().get("message").asString())
                    .isEqualTo("Missing required permission(s): pos:read");
            for (JsonNode t : get("/cash-sessions/open-tills", otherToken)) {
                assertThat(t.get("cashRegisterId").asString()).as("another organisation").isNotEqualTo(registerId);
            }

            Res refused = call("GET", "/cash-sessions/open-for-till?registerId=" + registerId, null,
                    tokenHolding("cash_session:open"));
            assertThat(refused.status()).isEqualTo(403);
            assertThat(refused.body().get("message").asString()).isEqualTo("Missing required permission(s): pos:read");
            assertThat(call("GET", "/cash-sessions/open-for-till?registerId=" + registerId, null, otherToken).raw()
                    .body()).as("another organisation").isIn("", "null");
        } finally {
            forceCloseSessions(List.of(registerId));
        }
        for (JsonNode t : get("/cash-sessions/open-tills", waiter)) {
            assertThat(t.get("cashRegisterId").asString()).as("a closed shift is not offered").isNotEqualTo(registerId);
        }
    }

    @Test
    @DisplayName("without pos:read the till catalogue is refused; another organisation sees none of it")
    void permissionAndTenancy() {
        String noPos = tokenHolding("cash_session:open");
        for (String path : List.of("/pos/catalog/products", "/pos/catalog/categories",
                "/pos/catalog/resolve-barcode?code=" + barcode, "/pos/catalog/variants?productId=" + variantProductId)) {
            Res r = call("GET", path, null, noPos);
            assertThat(r.status()).as(path).isEqualTo(403);
            assertThat(r.body().get("message").asString()).isEqualTo("Missing required permission(s): pos:read");
            assertThat(call("GET", path, null, (String) null).status()).as(path + " without a login").isEqualTo(401);
        }

        assertThat(get("/pos/catalog/products?page=1&pageSize=200&search=" + sfx, otherToken).get("data")).isEmpty();
        assertThat(ids(get("/pos/catalog/categories", otherToken))).doesNotContain(categoryId);
        assertThat(call("GET", "/pos/catalog/resolve-barcode?code=" + barcode, null, otherToken).raw().body())
                .isIn("", "null");
        assertThat(get("/pos/catalog/variants?productId=" + variantProductId, otherToken)).isEmpty();
        assertThat(ids(get("/cash-registers/for-till", otherToken))).doesNotContain(registerId);
    }
}
