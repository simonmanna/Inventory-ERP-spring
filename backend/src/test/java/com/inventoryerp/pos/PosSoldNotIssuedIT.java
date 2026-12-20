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
 * POS readiness W2 (2026-12-14): revenue that kept no cost is visible. A product line of a posted POS sale that
 * issued less stock than it sold fails the report-only integrity check {@code pos_sold_not_issued} and counts on the
 * posting monitor; a sale whose stock posting was abandoned is listed by {@code pos_stock_abandoned}.
 */
class PosSoldNotIssuedIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    PosInvoiceService billing;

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
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "SNI-" + sfx, "name", "Issue till " + sfx))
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

    JsonNode check(String key) {
        for (JsonNode c : ok(200, "GET", "/inventory/reports/integrity", null).get("reportOnlyChecks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no report-only check " + key);
    }

    JsonNode rowOf(JsonNode check, String field, String value) {
        for (JsonNode r : check.get("rows")) {
            if (r.hasNonNull(field) && value.equals(r.get(field).asString())) {
                return r;
            }
        }
        return null;
    }

    @Test
    @DisplayName("a posted line that issued what it sold passes; one that issued less is found, with the quantity"
            + " missing, and counts on the posting monitor")
    void soldButNotIssued() {
        String productId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true,"
                + " 'AVCO', 0, 100, now())").params(productId, demoOrg, "SNI-" + UUID.randomUUID().toString()
                        .substring(0, 8), "Counted " + sfx).update();
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(StockMove.of(productId, warehouseId,
                BigDecimal.valueOf(20)).unitCost(BigDecimal.TEN)));
        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(Map.of("productId", productId, "description", "Item",
                        "quantity", 3, "unitPrice", 100)))).get("id").asString();
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", 300))));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        String invoiceId = paid.body().get("invoiceId").asString();
        drainOutboxFully();
        for (String job : jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"orderId\" = ? AND status <> 'done'")
                .param(orderId).query(String.class).list()) {
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> billing.processStockPostingJob(job));
        }
        assertThat(rowOf(check("pos_sold_not_issued"), "invoiceId", invoiceId))
                .as("3 sold, 3 issued: not a finding").isNull();
        long before = ok(200, "GET", "/pos/posting-monitor/counts", null).get("soldNotIssued").get("count").asLong();

        // The bill now says 5 were sold while 3 left the shelf: two units of revenue kept no cost.
        String lineId = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"productId\" = ?")
                .params(invoiceId, productId).query(String.class).single();
        jdbc.sql("UPDATE \"InvoiceItem\" SET quantity = 5 WHERE id = ?").param(lineId).update();
        try {
            JsonNode found = check("pos_sold_not_issued");
            assertThat(found.get("ok").asBoolean()).isFalse();
            JsonNode row = rowOf(found, "invoiceItemId", lineId);
            assertThat(row).as("the short line is listed").isNotNull();
            assertThat(new BigDecimal(row.get("sold").asString())).isEqualByComparingTo("5");
            assertThat(new BigDecimal(row.get("issued").asString())).isEqualByComparingTo("3");
            assertThat(new BigDecimal(row.get("notIssued").asString())).isEqualByComparingTo("2");
            JsonNode counts = ok(200, "GET", "/pos/posting-monitor/counts", null);
            assertThat(counts.get("soldNotIssued").get("count").asLong()).isEqualTo(before + 1);
            assertThat(counts.get("health").asString()).isNotEqualTo("ok");
        } finally {
            jdbc.sql("UPDATE \"InvoiceItem\" SET quantity = 3 WHERE id = ?").param(lineId).update();
        }
        assertThat(rowOf(check("pos_sold_not_issued"), "invoiceItemId", lineId)).isNull();
    }

    @Test
    @DisplayName("an abandoned stock posting is listed for review and never fails the report")
    void abandonedPostingListed() {
        String jobId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"StockPostingJob\" (id, \"organizationId\", \"invoiceNumber\", \"postingTrigger\","
                + " \"idempotencyKey\", status, attempts, \"maxAttempts\", \"lastError\", \"nextRetryAt\", \"processedAt\")"
                + " VALUES (?, ?, ?, 'at_invoice', ?, 'abandoned', 5, 5, 'No stock to issue', now(), now())").params(jobId,
                        demoOrg, "INV-SNI-" + sfx, "sale:sni-" + sfx).update();
        try {
            JsonNode listed = check("pos_stock_abandoned");
            assertThat(listed.get("ok").asBoolean()).as("informational").isTrue();
            assertThat(rowOf(listed, "jobId", jobId)).isNotNull();
        } finally {
            jdbc.sql("DELETE FROM \"StockPostingJob\" WHERE id = ?").param(jobId).update();
        }
    }
}
