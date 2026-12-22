package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Delivery & Returns readiness (2026-12-20): replacement of a variant product, lost goods sent again as open demand,
 * the branch scope of complaints, rejected goods and backorders, the cost shown on rejected goods, and the credit of a
 * return billed over two invoices.
 */
class SalesDeliveryReturnsReadinessIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    PlatformTransactionManager txm;

    String customer;
    String branchA;
    String branchB;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @BeforeAll
    void fixtures() {
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, now())").params(customer, demoOrg, "DRC-" + sfx(), "Readiness cust").update();
        branchA = ok(201, "POST", "/branches", Map.of("code", "DA-" + sfx(), "name", "Rev A")).get("id").asString();
        branchB = ok(201, "POST", "/branches", Map.of("code", "DB-" + sfx(), "name", "Rev B")).get("id").asString();
    }

    String product() {
        return ok(201, "POST", "/products", Map.of("code", "DRP-" + sfx(), "name", "Readiness item " + sfx(), "productType",
                "stockable", "trackInventory", true, "salesPrice", 50, "costPrice", 20)).get("id").asString();
    }

    String yard(String branch) {
        String id = ok(201, "POST", "/inventory/locations", Map.of("code", "DRY-" + sfx(), "name", "Rev yard " + sfx(),
                "type", "warehouse")).get("id").asString();
        if (branch != null) {
            jdbc.sql("UPDATE \"InventoryLocation\" SET \"branchId\" = ? WHERE id = ?").params(branch, id).update();
        }
        return id;
    }

    void receive(String product, String variant, String yard, int qty) {
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> stock.receive(StockMove.of(product, yard, new BigDecimal(qty)).variant(variant)
                        .unitCost(new BigDecimal("20")))));
    }

    Res post(String path, Object body, String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call("POST", path, body, h);
    }

    JsonNode money(String path, Object body) {
        Res r = post(path, body, adminToken);
        assertThat(r.status()).as(path + " -> " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    String order(String product, String variant, String yard, String branch, int qty) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("productId", product, "quantity", qty, "unitPrice", 50));
        if (variant != null) {
            line.put("variantId", variant);
        }
        Map<String, Object> b = new LinkedHashMap<>(Map.of("partnerId", customer, "locationId", yard, "lines",
                List.of(line)));
        if (branch != null) {
            b.put("branchId", branch);
        }
        String so = ok(201, "POST", "/sales/orders", b).get("id").asString();
        ok(200, "POST", "/sales/orders/" + so + "/confirm", null);
        return so;
    }

    void deliver(String so, int qty, int good, int damaged, int rejected) {
        String line = ok(200, "GET", "/sales/orders/" + so, null).get("lines").get(0).get("id").asString();
        JsonNode d = money("/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UAX 1", "lines", List.of(Map.of(
                "lineId", line, "quantity", qty))));
        String id = d.get("id").asString();
        money("/sales/deliveries/" + id + "/issue", null);
        money("/sales/deliveries/" + id + "/confirm", Map.of("receiverName", "Agent", "lines", List.of(Map.of("loadLineId",
                d.get("lines").get(0).get("id").asString(), "deliveredQty", good, "damagedQty", damaged, "rejectedQty",
                rejected))));
        try {
            drainOutboxFully();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    record Clerk(String id, String token) {}

    Clerk branchClerk(String branch, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "DR " + role, permissions).update();
        String email = "dr-" + sfx() + "@demo.test";
        String id = createUser(demoOrg, email, "Scope@12345", role);
        jdbc.sql("INSERT INTO \"UserDataScope\" (id, \"organizationId\", \"userId\", \"branchId\") VALUES (?, ?, ?, ?)")
                .params(UUID.randomUUID().toString(), demoOrg, id, branch).update();
        return new Clerk(id, login("DEMO", email, "Scope@12345"));
    }

    String returnOf(String so, int qty) {
        JsonNode r = ok(200, "GET", "/sales/returns/returnable?orderId=" + so, null).get(0);
        Map<String, Object> line = new LinkedHashMap<>(Map.of("orderLineId", r.get("orderLineId").asString(), "quantity",
                qty));
        if (r.get("deliveries").size() > 0) {
            line.put("loadLineId", r.get("deliveries").get(0).get("loadLineId").asString());
        }
        String id = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "lines", List.of(line)))
                .get("id").asString();
        ok(200, "POST", "/sales/returns/" + id + "/approve", null);
        money("/sales/returns/" + id + "/receive", Map.of());
        money("/sales/returns/" + id + "/inspect", Map.of());
        return id;
    }

    @Test
    @DisplayName("a returned variant product can be closed with a replacement order for the same variant")
    void replacementKeepsVariant() {
        String p = product();
        JsonNode attr = ok(201, "POST", "/variant-attributes", Map.of("name", "Shade " + sfx(), "values",
                List.of(Map.of("name", "Red"), Map.of("name", "Blue"))));
        JsonNode cfg = ok(200, "PUT", "/products/" + p + "/attribute-lines", Map.of("lines", List.of(Map.of("attributeId",
                attr.get("id").asString(), "valueIds", List.of(attr.get("values").get(0).get("id").asString(),
                        attr.get("values").get(1).get("id").asString())))));
        String variant = cfg.get("variants").get(0).get("id").asString();
        String y = yard(null);
        receive(p, variant, y, 20);
        String so = order(p, variant, y, null, 4);
        deliver(so, 4, 4, 0, 0);
        String ret = returnOf(so, 2);
        Res closed = post("/sales/returns/" + ret + "/close", Map.of("outcome", "replacement"), adminToken);
        assertThat(closed.status()).as(closed.raw().body()).isEqualTo(200);
        JsonNode rep = ok(200, "GET", "/sales/orders/" + closed.body().get("replacementOrderId").asString(), null);
        assertThat(rep.get("lines").get(0).get("variantId").asString()).isEqualTo(variant);
    }

    @Test
    @DisplayName("goods to send again with no stock left are a backorder")
    void redeliveryIsABackorder() {
        String p = product();
        String y = yard(null);
        receive(p, null, y, 10);
        String so = order(p, null, y, null, 10);
        deliver(so, 10, 9, 1, 0);
        String line = ok(200, "GET", "/sales/orders/" + so, null).get("lines").get(0).get("id").asString();
        money("/sales/orders/" + so + "/redeliver", Map.of("lineId", line, "quantity", 1, "reason", "broken"));
        boolean listed = false;
        for (JsonNode r : ok(200, "GET", "/sales/reports/backorders", null)) {
            listed |= line.equals(r.get("lineId").asString());
        }
        assertThat(listed).as("1 unit owed to the customer, 0 in stock").isTrue();
    }

    @Test
    @DisplayName("goods to send again are reserved when there is stock")
    void redeliveryIsReserved() {
        String p = product();
        String y = yard(null);
        receive(p, null, y, 15);
        String so = order(p, null, y, null, 10);
        deliver(so, 10, 9, 1, 0);
        String line = ok(200, "GET", "/sales/orders/" + so, null).get("lines").get(0).get("id").asString();
        money("/sales/orders/" + so + "/redeliver", Map.of("lineId", line, "quantity", 1, "reason", "broken"));
        BigDecimal reserved = jdbc.sql("SELECT COALESCE(sum(quantity), 0) FROM \"StockReservation\" WHERE \"sourceId\" = ?"
                + " AND status = 'active'").param(line).query(BigDecimal.class).single();
        assertThat(reserved).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("a branch A user neither lists nor edits a complaint on a branch B order")
    void complaintBranchScope() {
        String p = product();
        String so = order(p, null, yard(branchB), branchB, 1);
        String c = ok(201, "POST", "/sales/complaints", Map.of("orderId", so, "category", "quality", "description",
                "Cracked on arrival")).get("id").asString();
        Clerk a = branchClerk(branchA, "sales:order:read", "sales:order:read_all", "sales:complaint:read",
                "sales:complaint:write");
        assertThat(call("GET", "/sales/orders/" + so, null, a.token()).status()).as("the order is hidden").isEqualTo(404);
        Res edit = call("PUT", "/sales/complaints/" + c, Map.of("status", "closed", "resolution", "by branch A"),
                a.token());
        boolean seen = false;
        for (JsonNode r : call("GET", "/sales/complaints", null, a.token()).body()) {
            seen |= c.equals(r.get("id").asString());
        }
        assertThat(List.of(seen, edit.status() < 300)).as("seen, edited").containsExactly(false, false);
        assertThat(call("POST", "/sales/complaints", Map.of("orderId", so, "category", "quality", "description", "x"),
                a.token()).status()).as("nor records one on it").isEqualTo(403);
        Clerk b = branchClerk(branchB, "sales:complaint:read", "sales:complaint:write");
        assertThat(call("GET", "/sales/complaints", null, b.token()).body().toString()).contains(c);
        assertThat(call("PUT", "/sales/complaints/" + c, Map.of("status", "investigating"), b.token()).status())
                .isEqualTo(200);
        Res stranger = as("PUT", "/sales/complaints/" + c, Map.of("assignedToId", UUID.randomUUID().toString()));
        assertThat(stranger.status()).as("assigned to nobody known").isEqualTo(404);
    }

    @Test
    @DisplayName("a branch A user cannot release rejected goods into a branch B warehouse")
    void quarantineLocationScope() {
        String p = product();
        String yb = yard(branchB);
        receive(p, null, yb, 10);
        String so = order(p, null, yb, branchB, 5);
        deliver(so, 5, 3, 0, 2);
        JsonNode row = null;
        for (JsonNode r : ok(200, "GET", "/sales/quarantine", null)) {
            if (p.equals(r.get("productId").asString())) {
                row = r;
            }
        }
        assertThat(row).isNotNull();
        Clerk a = branchClerk(branchA, "sales:return:read", "sales:return:write");
        Res r = post("/sales/quarantine/release", Map.of("productId", p, "fromLocationId", row.get("locationId")
                .asString(), "quantity", 1, "locationId", yb, "notes", "probe"), a.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(403);
        JsonNode hidden = null;
        for (JsonNode x : call("GET", "/sales/quarantine", null, a.token()).body()) {
            hidden = p.equals(x.get("productId").asString()) ? x : hidden;
        }
        assertThat(hidden).as("the shared quarantine is visible to every branch").isNotNull();
        assertThat(hidden.has("value") || hidden.has("unitCost")).as("cost without the cost permission").isFalse();
        assertThat(row.has("value")).isTrue();
        Clerk b = branchClerk(branchB, "sales:return:read", "sales:return:write");
        Res own = post("/sales/quarantine/release", Map.of("productId", p, "fromLocationId", row.get("locationId")
                .asString(), "quantity", 1, "locationId", yb, "notes", "fine"), b.token());
        assertThat(own.status()).as(own.raw().body()).isLessThan(300);
    }

    @Test
    @DisplayName("a branch user sees the backorders of their own branch only")
    void backordersOfTheBranch() {
        String p = product();
        String a = order(p, null, yard(branchA), branchA, 2);
        String b = order(p, null, yard(branchB), branchB, 2);
        Clerk clerk = branchClerk(branchA, "sales:report:read");
        Res r = call("GET", "/sales/reports/backorders", null, clerk.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().toString()).contains(a).doesNotContain(b);
        assertThat(ok(200, "GET", "/sales/reports/backorders", null).toString()).contains(a, b);
    }

    @Test
    @DisplayName("the credit shown when a return closes is the whole credit, over both invoices")
    void creditAmountOverTwoInvoices() {
        String p = product();
        String y = yard(null);
        receive(p, null, y, 20);
        String so = order(p, null, y, null, 10);
        for (int i = 0; i < 2; i++) {
            deliver(so, 5, 5, 0, 0);
            String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
            money("/invoices/" + inv + "/post", null);
            try {
                drainOutboxFully();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        JsonNode rr = ok(200, "GET", "/sales/returns/returnable?orderId=" + so, null).get(0);
        List<Map<String, Object>> lines = List.of(
                Map.of("orderLineId", rr.get("orderLineId").asString(), "quantity", 5, "loadLineId",
                        rr.get("deliveries").get(0).get("loadLineId").asString()),
                Map.of("orderLineId", rr.get("orderLineId").asString(), "quantity", 3, "loadLineId",
                        rr.get("deliveries").get(1).get("loadLineId").asString()));
        String id = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "lines", lines))
                .get("id").asString();
        ok(200, "POST", "/sales/returns/" + id + "/approve", null);
        money("/sales/returns/" + id + "/receive", Map.of());
        money("/sales/returns/" + id + "/inspect", Map.of());
        JsonNode closed = money("/sales/returns/" + id + "/close", Map.of("outcome", "credit_note"));
        BigDecimal credited = jdbc.sql("SELECT COALESCE(sum(d.\"totalAmount\"), 0) FROM \"Document\" d WHERE d.id IN (SELECT"
                + " \"documentId\" FROM \"SalesInvoiceLink\" WHERE \"orderId\" = ? AND kind = 'credit_note')").param(so)
                .query(BigDecimal.class).single();
        assertThat(credited).as("8 units at 50 really credited").isEqualByComparingTo("400");
        assertThat(closed.get("creditAmount").asDouble()).isEqualTo(400);
    }
}
