package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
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
 * Sales Order Detail reads: per-invoice paid / balance on {@code relations.invoices} and
 * {@code GET /sales/orders/{id}/payments} (receipts allocated to the order's documents + the order's deposits).
 */
class SalesOrderPaymentsIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    final String sfx = UUID.randomUUID().toString().substring(0, 8);
    String item;
    String yard;
    String customer;

    @BeforeAll
    void fixtures() {
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        item = ok(201, "POST", "/products", Map.of("code", "SOP-" + sfx, "name", "Order payments item " + sfx,
                "productType", "stockable", "trackInventory", true, "salesPrice", 100, "costPrice", 30)).get("id")
                .asString();
        yard = ok(201, "POST", "/inventory/locations", Map.of("code", "SPY-" + sfx, "name", "Payments yard " + sfx,
                "type", "warehouse")).get("id").asString();
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, now())").params(customer, demoOrg, "SPC-" + sfx, "Payments cust " + sfx)
                .update();
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> stock.receive(StockMove.of(item, yard, new BigDecimal("500"))
                        .unitCost(new BigDecimal("30")))));
    }

    JsonNode money(String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        Res r = call("POST", path, body, h);
        assertThat(r.status()).as(path + " → " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    String confirmedOrder(int qty, int price) {
        String so = ok(201, "POST", "/sales/orders", Map.of("partnerId", customer, "locationId", yard, "paymentMode",
                "credit", "lines", List.of(Map.of("productId", item, "quantity", qty, "unitPrice", price)))).get("id")
                .asString();
        money("/sales/orders/" + so + "/confirm", null);
        return so;
    }

    void deliver(String so, int qty) {
        String lineId = ok(200, "GET", "/sales/orders/" + so, null).get("lines").get(0).get("id").asString();
        JsonNode d = ok(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UAP 1", "lines",
                List.of(Map.of("lineId", lineId, "quantity", qty))));
        String id = d.get("id").asString();
        money("/sales/deliveries/" + id + "/issue", null);
        money("/sales/deliveries/" + id + "/confirm", Map.of("receiverName", "Agent", "lines", List.of(Map.of(
                "loadLineId", d.get("lines").get(0).get("id").asString(), "deliveredQty", qty))));
        drainOutboxFully();
    }

    String invoice(String so) {
        String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        drainOutboxFully();
        return inv;
    }

    String pay(String inv, int amount) {
        String id = money("/payments", Map.of("partnerId", customer, "paymentDate",
                LocalDate.now(ZoneId.of("Africa/Kampala")).toString(), "amount", amount, "paymentMethod", "bank",
                "allocations", List.of(Map.of("documentId", inv, "amount", amount)))).get("id").asString();
        drainOutboxFully();
        return id;
    }

    @Test
    @DisplayName("partly paid invoice: relations show paid + balance; payments lists the receipt and the deposit")
    void paymentsAndBalances() {
        String so = confirmedOrder(10, 100);
        deliver(so, 10);
        String inv = invoice(so);
        String payment = pay(inv, 400);
        JsonNode dep = money("/sales/orders/" + so + "/deposits", Map.of("amount", 150, "paymentMethod", "bank"));

        JsonNode invoices = ok(200, "GET", "/sales/orders/" + so, null).get("relations").get("invoices");
        JsonNode row = null;
        for (JsonNode i : invoices) {
            if (inv.equals(i.get("id").asString())) {
                row = i;
            }
        }
        assertThat(row).as("invoice in relations").isNotNull();
        BigDecimal total = row.get("total").decimalValue();
        assertThat(row.get("paid").decimalValue()).isEqualByComparingTo("400");
        assertThat(row.get("residual").decimalValue()).isEqualByComparingTo(total.subtract(new BigDecimal("400")));
        assertThat(row.has("issueDate")).isTrue();
        assertThat(row.has("dueDate")).isTrue();

        JsonNode p = ok(200, "GET", "/sales/orders/" + so + "/payments", null);
        assertThat(p.get("receipts")).hasSize(1);
        JsonNode r = p.get("receipts").get(0);
        assertThat(r.get("id").asString()).isEqualTo(payment);
        assertThat(r.get("documentId").asString()).isEqualTo(inv);
        assertThat(r.get("amount").decimalValue()).isEqualByComparingTo("400");
        assertThat(r.get("method").asString()).isEqualTo("bank");
        assertThat(p.get("deposits")).hasSize(1);
        JsonNode d = p.get("deposits").get(0);
        assertThat(d.get("id").asString()).isEqualTo(dep.get("id").asString());
        assertThat(d.get("held").decimalValue()).isEqualByComparingTo("150");
    }

    @Test
    @DisplayName("a voided receipt is left out; an order without documents returns empty lists")
    void voidedAndEmpty() {
        String so = confirmedOrder(2, 100);
        deliver(so, 2);
        String inv = invoice(so);
        String payment = pay(inv, 50);
        money("/payments/" + payment + "/void", Map.of("reason", "test void"));
        drainOutboxFully();
        assertThat(ok(200, "GET", "/sales/orders/" + so + "/payments", null).get("receipts")).isEmpty();

        String fresh = confirmedOrder(1, 100);
        JsonNode p = ok(200, "GET", "/sales/orders/" + fresh + "/payments", null);
        assertThat(p.get("receipts")).isEmpty();
        assertThat(p.get("deposits")).isEmpty();
    }

    @Test
    @DisplayName("403 without sales:order:read; another organization gets 404")
    void accessAndTenancy() {
        String so = confirmedOrder(1, 100);
        assertThat(call("GET", "/sales/orders/" + so + "/payments", null, weakToken()).status()).isEqualTo(403);
        assertThat(call("GET", "/sales/orders/" + so + "/payments", null, otherToken).status()).isEqualTo(404);
    }
}
