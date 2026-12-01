package com.inventoryerp.procurement;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * IIP E7: serial numbers captured on purchase receipts (PO receive, draft goods receipt then post, ad-hoc receipt) so
 * {@code inventory.serialPolicy=required} works end to end. The policy is set on each test product only.
 */
class GrnSerialCaptureIT extends ApiTestSupport {

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    int seq;
    String warehouse;
    String supplier;
    final List<String> requiredProducts = new java.util.ArrayList<>();

    @BeforeAll
    void fixtures() {
        ok(201, "POST", "/inventory/posting-rules/restore-defaults", null);
        warehouse = ok(201, "POST", "/inventory/locations", Map.of("code", "GSC-" + next(), "name", "Serial yard "
                + next(), "type", "warehouse")).get("id").asString();
        supplier = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, now())").params(supplier, demoOrg, "GSS-" + next(), "Serial supplier "
                        + next()).update();
    }

    @AfterAll
    void clearPolicies() {
        for (String p : requiredProducts) {
            call("DELETE", "/settings/inventory.serialPolicy?scopeType=product&scopeId=" + p, null, adminToken);
        }
    }

    String next() {
        return sfx + "-" + (++seq);
    }

    /** A serial-tracked product whose serial policy is "required". */
    String serialProduct() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"serialTracking\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'stockable', true, 'SPECIFIC', 100, 150, true, now())")
                .params(id, demoOrg, "GSP-" + next(), "Phone " + next()).update();
        ok(200, "PUT", "/settings/inventory.serialPolicy", Map.of("value", "required", "scopeType", "product",
                "scopeId", id));
        requiredProducts.add(id);
        return id;
    }

    Map<String, String> key() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    String message(Res r) {
        return r.body() == null || r.body().get("message") == null ? r.raw().body() : r.body().get("message").asString();
    }

    List<String> inStock(String productId) {
        JsonNode rows = ok(200, "GET", "/inventory/items/" + productId + "/serials?status=in_stock", null);
        List<String> out = new java.util.ArrayList<>();
        rows.forEach(r -> out.add(r.get("serialNumber").asString()));
        return out;
    }

    BigDecimal onHand(String productId) {
        return new BigDecimal(ok(200, "GET", "/inventory/items/" + productId, null).get("totalOnHand").asString());
    }

    Map<String, Object> line(String productId, int qty, List<String> serials) {
        Map<String, Object> l = new LinkedHashMap<>(Map.of("productId", productId, "description", "Phone", "quantity",
                qty, "unitCost", 100));
        if (serials != null) {
            l.put("serialNumbers", serials);
        }
        return l;
    }

    @Test
    @DisplayName("PO receive: required policy refuses a line without serials; with serials the units are in stock")
    void purchaseOrderReceive() {
        String p = serialProduct();
        String po = ok(201, "POST", "/procurement/purchase-orders", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "paymentType", "credit", "currencyCode", "UGX", "lines", List.of(Map.of("productId", p,
                        "description", "Phone", "quantity", 2, "unitPrice", 100)))).get("id").asString();
        String poLine = jdbc.sql("SELECT id FROM \"PurchaseOrderLine\" WHERE \"purchaseOrderId\" = ?").param(po)
                .query(String.class).single();
        Map<String, Object> bare = new LinkedHashMap<>(Map.of("purchaseOrderLineId", poLine, "productId", p,
                "description", "Phone", "quantity", 2));
        Res refused = call("POST", "/procurement/purchase-orders/" + po + "/receive", Map.of("warehouseId", warehouse,
                "lines", List.of(bare)), key());
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(message(refused)).contains("Serial policy is \"required\"").contains("needs exactly 2 serial");
        assertThat(onHand(p)).isEqualByComparingTo("0");

        Map<String, Object> dup = new LinkedHashMap<>(bare);
        dup.put("serialNumbers", List.of("IMEI-" + sfx + "-1", "IMEI-" + sfx + "-1"));
        Res twice = call("POST", "/procurement/purchase-orders/" + po + "/receive", Map.of("warehouseId", warehouse,
                "lines", List.of(dup)), key());
        assertThat(twice.status()).isEqualTo(400);
        assertThat(message(twice)).contains("is listed twice");

        Map<String, Object> good = new LinkedHashMap<>(bare);
        good.put("serialNumbers", List.of("IMEI-" + sfx + "-1", "IMEI-" + sfx + "-2"));
        Res received = call("POST", "/procurement/purchase-orders/" + po + "/receive", Map.of("warehouseId", warehouse,
                "lines", List.of(good)), key());
        assertThat(received.status()).as(received.raw().body()).isLessThan(300);
        assertThat(inStock(p)).containsExactlyInAnyOrder("IMEI-" + sfx + "-1", "IMEI-" + sfx + "-2");
        assertThat(onHand(p)).isEqualByComparingTo("2");
    }

    @Test
    @DisplayName("draft goods receipt keeps the serials until it posts; ad-hoc receipt passes them straight through")
    void goodsReceipts() {
        String p = serialProduct();
        JsonNode draft = ok(201, "POST", "/procurement/goods-receipts", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "lines", List.of(line(p, 2, List.of("SN-" + sfx + "-A", "SN-" + sfx + "-B")))));
        assertThat(draft.get("status").asString()).isEqualTo("draft");
        assertThat(inStock(p)).isEmpty();
        Res posted = call("PATCH", "/procurement/goods-receipts/" + draft.get("id").asString() + "/post", Map.of(),
                key());
        assertThat(posted.status()).as(posted.raw().body()).isEqualTo(200);
        assertThat(inStock(p)).containsExactlyInAnyOrder("SN-" + sfx + "-A", "SN-" + sfx + "-B");

        // Ad-hoc: a line without serials is refused under the required policy; with them it posts.
        String q = serialProduct();
        Res noSerials = call("POST", "/procurement/goods-receipts/adhoc", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "lines", List.of(line(q, 1, null))), key());
        assertThat(noSerials.status()).isEqualTo(400);
        assertThat(message(noSerials)).contains("needs exactly 1 serial");
        Res adhoc = call("POST", "/procurement/goods-receipts/adhoc", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "lines", List.of(line(q, 1, List.of("SN-" + sfx + "-C")))), key());
        assertThat(adhoc.status()).as(adhoc.raw().body()).isLessThan(300);
        assertThat(adhoc.body().get("status").asString()).isEqualTo("posted");
        assertThat(inStock(q)).containsExactly("SN-" + sfx + "-C");

        // Malformed serials are a 400 before anything is written.
        Map<String, Object> bad = line(q, 1, null);
        bad.put("serialNumbers", List.of(12));
        assertThat(call("POST", "/procurement/goods-receipts", Map.of("partnerId", supplier, "warehouseId", warehouse,
                "lines", List.of(bad)), key()).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("403 without the receive permissions")
    void permissions() {
        assertThat(call("POST", "/procurement/goods-receipts", Map.of(), weakToken()).status()).isEqualTo(403);
        assertThat(call("POST", "/procurement/purchase-orders/" + UUID.randomUUID() + "/receive", Map.of(),
                weakToken()).status()).isEqualTo(403);
    }
}
