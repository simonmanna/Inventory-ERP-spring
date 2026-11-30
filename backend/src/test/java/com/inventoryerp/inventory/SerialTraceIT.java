package com.inventoryerp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.inventory.web.SerialTraceController;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.ApiTestSupport;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** IIP E1: a product's serial numbers and the "where is serial X" lookup (routes not in Nest). */
class SerialTraceIT extends ApiTestSupport {

    String category;
    String uom;

    @BeforeAll
    void fixtures() {
        category = jdbc.sql("SELECT id FROM \"ProductCategory\" WHERE \"organizationId\" = ? ORDER BY \"createdAt\" LIMIT 1")
                .param(demoOrg).query(String.class).optional().orElse(null);
        uom = jdbc.sql("SELECT id FROM \"UnitOfMeasure\" WHERE \"organizationId\" = ? AND code = 'UNIT'")
                .param(demoOrg).query(String.class).optional().orElse(null);
    }

    static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    String serialProduct() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"costingMethod\","
                        + " \"costPrice\", \"categoryId\", \"uomId\", \"batchTracking\", \"serialTracking\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?, 'stockable', 'SPECIFIC', 4, ?, ?, false, true, now())")
                .params(id, demoOrg, "SP-" + suffix(), "Serial item " + suffix(), category, uom).update();
        return id;
    }

    void serial(String product, String loc, String sn, String status) {
        jdbc.sql("INSERT INTO \"InventorySerial\" (id, \"organizationId\", \"productId\", \"locationId\","
                        + " \"serialNumber\", \"unitCost\", status, \"updatedAt\") VALUES (?, ?, ?, ?, ?, 25, ?::\"SerialStatus\","
                        + " now())")
                .params(UUID.randomUUID().toString(), demoOrg, product, loc, sn, status).update();
    }

    @Test
    @DisplayName("serial list + lookup: location, status, cost hidden without valuation read, tenant isolation")
    void serials() {
        String loc = ok(201, "POST", "/inventory/locations", Map.of("code", "SL-" + suffix(), "name", "Serial loc",
                "type", "warehouse")).get("id").asString();
        String p = serialProduct();
        // One unit through the engine, then its serial (as InventoryIT does): quant, ledger and serials agree.
        String admin = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        ok(200, "POST", "/inventory/direct-stock/in", Map.of("locationId", loc, "responsibleById", admin,
                "approvedById", admin, "items", List.of(Map.of("productId", p, "quantity", 1, "unitCost", 25))));
        String sn1 = "SN-" + suffix();
        String sn2 = "SN-" + suffix();
        serial(p, loc, sn1, "in_stock");
        serial(p, loc, sn2, "issued");

        JsonNode all = ok(200, "GET", "/inventory/items/" + p + "/serials", null);
        assertThat(all).hasSize(2);
        JsonNode inStock = ok(200, "GET", "/inventory/items/" + p + "/serials?status=in_stock", null);
        assertThat(inStock).hasSize(1);
        assertThat(inStock.get(0).get("serialNumber").asString()).isEqualTo(sn1);
        assertThat(inStock.get(0).get("location").get("id").asString()).isEqualTo(loc);
        assertThat(inStock.get(0).get("unitCost").isNull()).isFalse();
        assertThat(as("GET", "/inventory/items/" + p + "/serials?status=lost", null).status()).isEqualTo(400);
        assertThat(as("GET", "/inventory/items/" + UUID.randomUUID() + "/serials", null).status()).isEqualTo(404);

        JsonNode hit = ok(200, "GET", "/inventory/serials/lookup?serial=" + sn2.toLowerCase(), null);
        assertThat(hit).hasSize(1);
        assertThat(hit.get(0).get("status").asString()).isEqualTo("issued");
        assertThat(hit.get(0).get("product").get("id").asString()).isEqualTo(p);
        assertThat(hit.get(0).get("location").get("id").asString()).isEqualTo(loc);
        assertThat(hit.get(0).get("movements").isArray()).isTrue();
        assertThat(ok(200, "GET", "/inventory/serials/lookup?serial=NOPE-" + suffix(), null)).isEmpty();
        assertThat(as("GET", "/inventory/serials/lookup", null).status()).isEqualTo(400);

        // inventory:read without inventory_valuation:read: the unit cost is null.
        String reader = tokenHolding(Permissions.INVENTORY__READ);
        Res noCost = call("GET", "/inventory/serials/lookup?serial=" + sn1, null, reader);
        assertThat(noCost.status()).isEqualTo(200);
        assertThat(noCost.body().get(0).get("unitCost").isNull()).isTrue();

        // Another organization sees nothing of DEMO's serials.
        Res other = call("GET", "/inventory/serials/lookup?serial=" + sn1, null, otherToken);
        assertThat(other.status()).isEqualTo(200);
        assertThat(other.body()).isEmpty();
        assertThat(call("GET", "/inventory/items/" + p + "/serials", null, otherToken).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("authorization: 401 anonymous, 403 without inventory:read")
    void authorizationMatrix() {
        assertThat(assertAuthorizationMatrix(SerialTraceController.class)).isEqualTo(2);
        assertThat(call("GET", "/inventory/serials/lookup?serial=X", null, weakToken()).status()).isEqualTo(403);
    }
}
