package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * POS readiness 2026-12-08, finding 1: an order line and its invoice line are the same line whatever their numbers
 * are. A whole-line void keeps its {@code lineNumber} on the order while the invoice numbers the lines that are left
 * 1..n, so anything matched by number (the stock job's invoice item and frozen unit, the recipe snapshot rows, a
 * restock refund) lands on a neighbouring line.
 */
class PosLineMatchingIT extends ApiTestSupport {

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
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "PLM-" + sfx, "name", "Line till " + sfx))
                .get("id").asString();
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                UUID.randomUUID().toString());
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        releaseHeldOrders();
        forceCloseSessions(List.of(registerId));
    }

    Res keyed(String method, String path, Object body, String key) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", key);
        return call(method, path, body, h);
    }

    String product(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true,"
                + " 'AVCO', 0, 100, now())").params(id, demoOrg, "PLM-" + UUID.randomUUID().toString().substring(0, 8),
                        name + " " + sfx).update();
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(StockMove.of(id, warehouseId,
                BigDecimal.valueOf(20)).unitCost(BigDecimal.TEN)));
        return id;
    }

    BigDecimal onHand(String productId) {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ?")
                .param(productId).query(BigDecimal.class).single();
    }

    /** One order of one unit of each product, in the order given. */
    String order(List<String> products) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (String p : products) {
            lines.add(Map.of("productId", p, "description", "Item", "quantity", 1, "unitPrice", 100));
        }
        return ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", lines)).get("id").asString();
    }

    String orderItem(String orderId, String productId) {
        return jdbc.sql("SELECT id FROM \"OrderItem\" WHERE \"orderId\" = ? AND \"productId\" = ?")
                .params(orderId, productId).query(String.class).single();
    }

    String invoiceItem(String invoiceId, String productId) {
        return jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"productId\" = ?")
                .params(invoiceId, productId).query(String.class).single();
    }

    String settleAndPost(String orderId, int total) {
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", total))), UUID.randomUUID().toString());
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        drainOutboxFully();
        for (String job : jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"orderId\" = ? AND status <> 'done'")
                .param(orderId).query(String.class).list()) {
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> billing.processStockPostingJob(job));
        }
        return paid.body().get("invoiceId").asString();
    }

    @Test
    @DisplayName("a voided line in the middle: every stock row and snapshot belongs to its own invoice line, and a"
            + " restock refund of one line brings back that line's product")
    void voidedMiddleLineKeepsLinesApart() {
        String a = product("Alpha");
        String b = product("Bravo");
        String c = product("Charlie");
        String d = product("Delta");
        String orderId = order(List.of(a, b, c, d));
        Res voided = keyed("DELETE", "/pos/orders/" + orderId + "/items/" + orderItem(orderId, b),
                Map.of("reason", "Changed mind", "quantity", 1), UUID.randomUUID().toString());
        assertThat(voided.status()).as(voided.raw().body()).isIn(200, 201);

        String invoiceId = settleAndPost(orderId, 300);
        assertThat(onHand(a)).isEqualByComparingTo("19");
        assertThat(onHand(b)).as("the voided line never left the shelf").isEqualByComparingTo("20");
        assertThat(onHand(c)).isEqualByComparingTo("19");
        assertThat(onHand(d)).isEqualByComparingTo("19");

        // The cost snapshot of each sold line sits on that line's invoice item.
        for (String p : List.of(a, c, d)) {
            assertThat(jdbc.sql("SELECT \"productId\" FROM \"InvoiceItemRecipeIngredient\" WHERE \"invoiceItemId\" = ?")
                    .param(invoiceItem(invoiceId, p)).query(String.class).list())
                    .as("snapshot rows of the invoice line of product %s", p).containsExactly(p);
        }

        // Refund the last line only, back to the shelf: its own product returns, the neighbour stays sold.
        Res refunded = keyed("POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("stockDisposition", "restock",
                "reason", "Unopened", "overrideById", adminId, "overridePin", pin, "cashSessionId", sessionId, "lines",
                List.of(Map.of("lineId", invoiceItem(invoiceId, d), "quantity", 1))), UUID.randomUUID().toString());
        assertThat(refunded.status()).as(refunded.raw().body()).isIn(200, 201);
        drainOutboxFully();
        assertThat(onHand(d)).as("the refunded product is back").isEqualByComparingTo("20");
        assertThat(onHand(c)).as("the neighbouring line stays sold").isEqualByComparingTo("19");
        assertThat(onHand(a)).isEqualByComparingTo("19");
    }

    @Test
    @DisplayName("a voided first line: the remaining line still finds its invoice line")
    void voidedFirstLine() {
        String a = product("First");
        String b = product("Second");
        String orderId = order(List.of(a, b));
        Res voided = keyed("DELETE", "/pos/orders/" + orderId + "/items/" + orderItem(orderId, a),
                Map.of("reason", "Changed mind", "quantity", 1), UUID.randomUUID().toString());
        assertThat(voided.status()).as(voided.raw().body()).isIn(200, 201);

        String invoiceId = settleAndPost(orderId, 100);
        assertThat(onHand(b)).isEqualByComparingTo("19");
        assertThat(jdbc.sql("SELECT \"productId\" FROM \"InvoiceItemRecipeIngredient\" WHERE \"invoiceItemId\" = ?")
                .param(invoiceItem(invoiceId, b)).query(String.class).list())
                .as("the sold line has its cost snapshot").containsExactly(b);

        Res refunded = keyed("POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("stockDisposition", "restock",
                "reason", "Unopened", "overrideById", adminId, "overridePin", pin, "cashSessionId", sessionId),
                UUID.randomUUID().toString());
        assertThat(refunded.status()).as(refunded.raw().body()).isIn(200, 201);
        drainOutboxFully();
        assertThat(onHand(b)).as("the refunded product is back").isEqualByComparingTo("20");
    }
}
