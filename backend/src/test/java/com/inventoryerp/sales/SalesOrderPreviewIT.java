package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * {@code POST /sales/orders/preview} and {@code POST /sales/orders/{id}/preview}: the totals, taxes, prices, stock
 * warnings and approval reasons a save would give, computed by the save itself and never kept.
 */
class SalesOrderPreviewIT extends SaleTestBase {

    static BigDecimal d(JsonNode n, String f) {
        return n.get(f) == null || n.get(f).isNull() ? BigDecimal.ZERO : new BigDecimal(n.get(f).asString());
    }

    /** Preview and save of the same body agree on every amount, per line and in total. */
    void assertSame(JsonNode preview, JsonNode saved) {
        for (String f : List.of("subtotal", "taxAmount", "total", "discountTotal", "maxDiscountPercent")) {
            assertThat(d(preview, f)).as(f).isEqualByComparingTo(d(saved, f));
        }
        assertThat(preview.get("approvalStatus").asString()).isEqualTo(saved.get("approvalStatus").asString());
        assertThat(preview.get("lines")).hasSize(saved.get("lines").size());
        for (int i = 0; i < saved.get("lines").size(); i++) {
            JsonNode p = preview.get("lines").get(i);
            JsonNode s = saved.get("lines").get(i);
            for (String f : List.of("unitPrice", "discountPercent", "lineSubtotal", "lineTax", "lineTotal")) {
                assertThat(d(p, f)).as("line " + i + " " + f).isEqualByComparingTo(d(s, f));
            }
            assertThat(p.get("priceSource").asString()).isEqualTo(s.get("priceSource").asString());
            assertThat(String.valueOf(p.get("taxId"))).isEqualTo(String.valueOf(s.get("taxId")));
        }
    }

    String taxedProduct() {
        String p = product("Preview cement " + UUID.randomUUID().toString().substring(0, 6), "warn");
        jdbc.sql("UPDATE \"Product\" SET \"taxId\" = ? WHERE id = ?").params(vat, p).update();
        return p;
    }

    @Test
    @DisplayName("preview = save: engine price, product tax, manual discount, order discount")
    void previewEqualsSave() {
        String c = customer();
        String p = taxedProduct();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("partnerId", c);
        body.put("branchId", branch);
        body.put("orderDiscountPercent", 5);
        body.put("lines", List.of(Map.of("productId", p, "quantity", 3),
                Map.of("productId", goods, "quantity", 7, "unitPrice", 37.5, "discountPercent", 12.5, "taxId", vat)));
        JsonNode preview = ok(200, "POST", "/sales/orders/preview", body);
        assertThat(preview.get("preview").asBoolean()).isTrue();
        assertThat(preview.get("id").isNull()).isTrue();
        assertThat(preview.get("number").isNull()).isTrue();
        assertThat(d(preview, "taxAmount")).as("product tax applied when the line names none").isPositive();
        assertThat(preview.get("lines").get(0).get("taxId").asString()).isEqualTo(vat);
        assertSame(preview, ok(201, "POST", "/sales/orders", body));
    }

    @Test
    @DisplayName("preview = save in a foreign currency (engine price converted at the order rate)")
    void foreignCurrency() {
        String c = customer();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("partnerId", c);
        body.put("branchId", branch);
        body.put("currencyCode", "USD");
        body.put("exchangeRate", 3700);
        body.put("lines", List.of(Map.of("productId", taxedProduct(), "quantity", 11)));
        JsonNode preview = ok(200, "POST", "/sales/orders/preview", body);
        assertThat(preview.get("currencyCode").asString()).isEqualTo("USD");
        assertSame(preview, ok(201, "POST", "/sales/orders", body));
    }

    @Test
    @DisplayName("preview = save under the customer's fiscal position (VAT mapped to exempt)")
    void fiscalPosition() {
        String c = customer();
        String position = ok(201, "POST", "/fiscal-positions", Map.of("code", "PV" + rnd(), "name", "Preview export "
                + sfx)).get("id").asString();
        Map<String, Object> exempt = new HashMap<>();
        exempt.put("sourceTaxId", vat);
        exempt.put("targetTaxId", null);
        ok(200, "PUT", "/fiscal-positions/" + position + "/taxes", Map.of("mappings", List.of(exempt)));
        ok(200, "POST", "/fiscal-positions/" + position + "/partners", Map.of("partnerId", c));
        Map<String, Object> body = Map.of("partnerId", c, "branchId", branch, "lines", List.of(Map.of("productId",
                taxedProduct(), "quantity", 2)));
        JsonNode preview = ok(200, "POST", "/sales/orders/preview", body);
        assertThat(d(preview, "taxAmount")).isEqualByComparingTo("0");
        assertSame(preview, ok(201, "POST", "/sales/orders", body));
    }

    @Test
    @DisplayName("preview keeps nothing: no order, line, audit row or number")
    void nothingKept() {
        String c = customer();
        Timestamp t0 = Timestamp.from(Instant.now().minusSeconds(1));
        Map<String, Object> body = Map.of("partnerId", c, "branchId", branch, "lines", List.of(Map.of("productId",
                taxedProduct(), "quantity", 4, "discountPercent", 40)));
        JsonNode preview = ok(200, "POST", "/sales/orders/preview", body);
        assertThat(preview.get("approvalReasons").size()).as("approval need is shown before saving").isPositive();
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE \"organizationId\" = ? AND \"partnerId\" = ?",
                demoOrg, c)).isZero();
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE number LIKE 'PREVIEW-%'")).isZero();
        assertThat(count("SELECT count(*) FROM \"SalesOrderLine\" l WHERE NOT EXISTS (SELECT 1 FROM \"SalesOrder\" o"
                + " WHERE o.id = l.\"orderId\")")).isZero();
        assertThat(count("SELECT count(*) FROM \"AuditLog\" a WHERE a.\"organizationId\" = ? AND a.entity = 'SalesOrder'"
                + " AND a.\"createdAt\" >= ? AND NOT EXISTS (SELECT 1 FROM \"SalesOrder\" o WHERE o.id = a.\"entityId\")",
                demoOrg, t0)).isZero();
    }

    @Test
    @DisplayName("preview of an edited draft shows the new totals and leaves the draft untouched")
    void editPreview() {
        String c = customer();
        String p = taxedProduct();
        JsonNode saved = ok(201, "POST", "/sales/orders", Map.of("partnerId", c, "branchId", branch, "lines",
                List.of(Map.of("productId", p, "quantity", 2))));
        String id = saved.get("id").asString();
        Map<String, Object> edit = Map.of("version", saved.get("version").asInt(), "lines", List.of(Map.of("productId",
                p, "quantity", 5)));
        JsonNode preview = ok(200, "POST", "/sales/orders/" + id + "/preview", edit);
        assertThat(preview.get("id").asString()).isEqualTo(id);
        assertThat(preview.get("number").asString()).isEqualTo(saved.get("number").asString());
        JsonNode after = sale(id);
        assertThat(d(after, "total")).isEqualByComparingTo(d(saved, "total"));
        assertThat(after.get("version").asInt()).isEqualTo(saved.get("version").asInt());
        assertSame(preview, ok(200, "PUT", "/sales/orders/" + id, edit));
        // a preview based on an older copy is refused like the save
        Res stale = call("POST", "/sales/orders/" + id + "/preview", edit, adminToken);
        assertThat(stale.status()).isEqualTo(409);
    }

    @Test
    @DisplayName("preview needs sales:order:write and stays inside the organization")
    void accessAndTenancy() {
        String c = customer();
        Map<String, Object> body = Map.of("partnerId", c, "lines", List.of(Map.of("productId", goods, "quantity", 1)));
        assertThat(call("POST", "/sales/orders/preview", body, weakToken()).status()).isEqualTo(403);
        assertThat(call("POST", "/sales/orders/preview", body, otherToken).status()).isEqualTo(404);
        String id = ok(201, "POST", "/sales/orders", body).get("id").asString();
        assertThat(call("POST", "/sales/orders/" + id + "/preview", body, otherToken).status()).isEqualTo(404);
    }
}
