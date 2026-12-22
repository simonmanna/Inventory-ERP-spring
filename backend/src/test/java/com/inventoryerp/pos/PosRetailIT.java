package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.SaleFiscalService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * R-series (docs/spec/pos-retail.md): the retail till — line voids, offline order replacement, price changes,
 * tax-exempt customers, refunds to store credit, serial capture, no-sale approval and fiscal registration of POS
 * invoices through the outbox (mock provider).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosRetailIT extends ApiTestSupport {

    static final String PIN = "4321";

    @Autowired
    SaleFiscalService fiscal;

    String suffix;
    String productId;
    String registerId;
    String sessionId;
    String adminId;
    String cashier;
    String cashierRegisterId;
    String cashierSessionId;
    String previousMode;

    Res keyed(String token, String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(int status, String method, String path, Object body) {
        Res r = keyed(adminToken, method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        // Several suites add warehouses to DEMO; without a pinned one the till has no stock location (serial and
        // restock checks then answer differently). Same convention as the sync and manufacturing suites.
        pinPosWarehouse();
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        previousMode = ok(200, "GET", "/pos/settings", null).path("posMode").asString("cafe");
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
        productId = ok(201, "POST", "/products", Map.of("code", "RTL-" + suffix, "name", "Retail item " + suffix,
                "productType", "service", "salesPrice", 10000)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "RTL-" + suffix, "name", "Retail till"))
                .get("id").asString();
        sessionId = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0))
                .get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));

        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "RetailCashier-" + role,
                        new String[] {"cash_session:open", "cash_session:read", "pos:access", "pos:checkout"}).update();
        String email = "retail-" + suffix.toLowerCase() + "@demo.test";
        createUser(demoOrg, email, "Retail@12345", role);
        cashier = login("DEMO", email, "Retail@12345");
        cashierRegisterId = ok(201, "POST", "/cash-registers", Map.of("code", "RTC-" + suffix, "name",
                "Retail cashier till")).get("id").asString();
        Res opened = keyed(cashier, "POST", "/cash-sessions/open", Map.of("cashRegisterId", cashierRegisterId,
                "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        cashierSessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void restore() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", previousMode, "retail", Map.of("serialCapture", "prompt",
                "noSaleRequiresApproval", false)));
        jdbc.sql("UPDATE \"SalesSettings\" SET \"fiscalProvider\" = 'none' WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
        forceCloseSessions(List.of(registerId, cashierRegisterId));
    }

    Map<String, Object> line(String product, int price) {
        return new LinkedHashMap<>(Map.of("productId", product, "description", "Item", "quantity", 1, "unitPrice",
                price));
    }

    Map<String, Object> cashSale(String session, List<Map<String, Object>> lines, int amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", session);
        body.put("lines", lines);
        body.put("tenders", List.of(Map.of("method", "cash", "amount", amount)));
        return body;
    }

    @Test
    @Order(1)
    @DisplayName("the retail profile turns on price changes and customer pricelists")
    void capabilities() {
        JsonNode s = ok(200, "GET", "/pos/settings", null);
        assertThat(s.get("posMode").asString()).isEqualTo("retail");
        assertThat(s.get("capabilities").get("priceOverride").asBoolean()).isTrue();
        assertThat(s.get("capabilities").get("pricelists").asBoolean()).isTrue();
        assertThat(s.get("retail").get("refundToStoreCredit").asBoolean()).isTrue();
    }

    @Test
    @Order(2)
    @DisplayName("a line removed from an unsaved cart is recorded; one removed from an order becomes a cancelled item")
    void lineVoids() {
        Map<String, Object> l = Map.of("productId", productId, "description", "Item", "quantity", 2, "unitPrice", 10000);
        Res noReason = keyed(adminToken, "POST", "/pos/line-voids", Map.of("cashSessionId", sessionId, "reason", " ",
                "lines", List.of(l)));
        assertThat(noReason.status()).isEqualTo(400);
        JsonNode cart = money(200, "POST", "/pos/line-voids", Map.of("cashSessionId", sessionId, "reason",
                "Scanned twice", "lines", List.of(l)));
        assertThat(cart.get("recorded").asInt()).isEqualTo(1);

        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "cashSessionId", sessionId,
                "guestCount", 1, "lines", List.of(line(productId, 10000)))).get("id").asString();
        money(200, "POST", "/pos/line-voids", Map.of("orderId", orderId, "cashSessionId", sessionId, "reason",
                "Customer changed mind", "lines", List.of(l)));
        assertThat(jdbc.sql("SELECT count(*) FROM \"OrderItem\" WHERE \"orderId\" = ? AND cancelled = true AND"
                + " \"cancelReason\" = 'Customer changed mind'").param(orderId).query(Long.class).single()).isEqualTo(1);
        // leave no open order behind (a shift close elsewhere refuses open orders)
        money(200, "POST", "/pos/orders/" + orderId + "/cancel", Map.of("reason", "Test cart abandoned",
                "overrideById", adminId, "overridePin", PIN));
    }

    @Test
    @Order(3)
    @DisplayName("an offline checkout that replaces an order-backed cart cancels the order, so it is not sold twice")
    void replacesOrder() {
        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "cashSessionId", sessionId,
                "guestCount", 1, "lines", List.of(line(productId, 10000)))).get("id").asString();
        Map<String, Object> body = cashSale(sessionId, List.of(line(productId, 10000)), 10000);
        body.put("replacesOrderId", orderId);
        JsonNode sale = money(200, "POST", "/pos/checkout", body);
        assertThat(sale.get("orderId").asString()).isNotEqualTo(orderId);
        assertThat(jdbc.sql("SELECT status::text FROM \"Order\" WHERE id = ?").param(orderId).query(String.class)
                .single()).isEqualTo("cancelled");
    }

    @Test
    @Order(11)
    @DisplayName("an order that was paid after all is not sold a second time by the checkout that replaces it")
    void paidOrderIsNotReplaced() {
        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "cashSessionId", sessionId,
                "guestCount", 1, "lines", List.of(line(productId, 10000)))).get("id").asString();
        Map<String, Object> cash = Map.of("cashSessionId", sessionId, "expectedTotal", 10000, "tenders",
                List.of(Map.of("method", "cash", "amount", 10000)));
        String invoice = money(200, "POST", "/pos/orders/" + orderId + "/settle", cash).get("invoiceNumber").asString();
        long sales = salesOf(sessionId);
        assertThat(sales).isPositive();

        // the till never got that answer and sells the same cart again, now without the order
        Map<String, Object> again = cashSale(sessionId, List.of(line(productId, 10000)), 10000);
        again.put("replacesOrderId", orderId);
        Res refused = keyed(adminToken, "POST", "/pos/checkout", again);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.raw().body()).contains("already billed as " + invoice);
        assertThat(salesOf(sessionId)).isEqualTo(sales);
    }

    private long salesOf(String session) {
        return jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"cashSessionId\" = ?").param(session).query(Long.class)
                .single();
    }

    @Test
    @Order(4)
    @DisplayName("a price change needs a reason and pos:price_override or a manager PIN; the order line keeps both prices")
    void priceOverride() {
        Map<String, Object> changed = line(productId, 10000);
        changed.put("overridePrice", 7000);
        Res noReason = keyed(adminToken, "POST", "/pos/checkout", cashSale(sessionId, List.of(changed), 7000));
        assertThat(noReason.status()).as(noReason.raw().body()).isEqualTo(400);
        assertThat(noReason.raw().body()).contains("A reason is required to change the price");

        changed.put("priceOverrideReason", "Price match");
        // the quote says what the price was, so the approval window can show both
        JsonNode quoted = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(changed, line(productId, 10000))))
                .get("baseLines");
        assertThat(quoted.get(0).get("unitPrice").asInt()).isEqualTo(7000);
        assertThat(quoted.get(0).get("originalUnitPrice").asInt()).isEqualTo(10000);
        assertThat(quoted.get(1).has("originalUnitPrice")).isFalse();
        Res cashierNoApproval = keyed(cashier, "POST", "/pos/checkout", cashSale(cashierSessionId, List.of(changed),
                7000));
        assertThat(cashierNoApproval.status()).as(cashierNoApproval.raw().body()).isEqualTo(403);
        assertThat(cashierNoApproval.raw().body()).contains("This price change requires manager approval and PIN");

        Map<String, Object> approved = cashSale(cashierSessionId, List.of(changed), 7000);
        approved.put("overrideById", adminId);
        approved.put("overridePin", PIN);
        Res sale = keyed(cashier, "POST", "/pos/checkout", approved);
        assertThat(sale.status()).as(sale.raw().body()).isEqualTo(200);
        String orderId = sale.body().get("orderId").asString();
        Map<String, Object> item = jdbc.sql("SELECT \"unitPrice\", \"originalUnitPrice\", \"priceOverrideReason\","
                + " \"priceOverrideBy\" FROM \"OrderItem\" WHERE \"orderId\" = ? AND cancelled = false").param(orderId)
                .query().singleRow();
        assertThat((BigDecimal) item.get("unitPrice")).isEqualByComparingTo("7000");
        assertThat((BigDecimal) item.get("originalUnitPrice")).isEqualByComparingTo("10000");
        assertThat(item.get("priceOverrideReason")).isEqualTo("Price match");
        assertThat(item.get("priceOverrideBy")).isEqualTo(adminId);
        assertThat(jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?")
                .param(sale.body().get("invoiceId").asString()).query(BigDecimal.class).single())
                .isEqualByComparingTo("7000");
    }

    @Test
    @Order(5)
    @DisplayName("a tax-exempt customer buys an 18 %-exclusive item without output tax")
    void taxExemptCustomer() {
        String vat = ok(201, "POST", "/taxes", Map.of("name", "RTL VAT " + suffix, "rate", 18, "type", "vat",
                "vatCategory", "standard")).get("id").asString();
        String taxed = ok(201, "POST", "/products", Map.of("code", "RTX-" + suffix, "name", "Taxed " + suffix,
                "productType", "service", "salesPrice", 10000, "taxId", vat)).get("id").asString();
        String exempt = ok(201, "POST", "/partners", Map.of("name", "Embassy " + suffix, "isCustomer", true,
                "taxExempt", true)).get("id").asString();
        JsonNode normal = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(line(taxed, 10000))));
        assertThat(normal.get("total").decimalValue()).isEqualByComparingTo("11800");
        JsonNode free = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(line(taxed, 10000)),
                "partnerId", exempt));
        assertThat(free.get("total").decimalValue()).isEqualByComparingTo("10000");
        assertThat(free.get("taxAmount").decimalValue()).isEqualByComparingTo("0");
    }

    @Test
    @Order(6)
    @DisplayName("a refund to store credit credits the named customer instead of paying cash")
    void refundToStoreCredit() {
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 1000000));
        String customer = ok(201, "POST", "/partners", Map.of("name", "Regular " + suffix, "isCustomer", true))
                .get("id").asString();
        Map<String, Object> body = cashSale(sessionId, List.of(line(productId, 10000)), 10000);
        body.put("partnerId", customer);
        String invoiceId = money(200, "POST", "/pos/checkout", body).get("invoiceId").asString();
        Map<String, Object> refund = new LinkedHashMap<>(Map.of("reason", "Wrong size", "overrideById", adminId,
                "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId, "refundTo",
                "store_credit"));
        Res bad = keyed(adminToken, "POST", "/pos/invoices/" + invoiceId + "/refund",
                Map.of("reason", "x", "refundTo", "gift_card"));
        assertThat(bad.status()).isEqualTo(400);
        JsonNode done = money(200, "POST", "/pos/invoices/" + invoiceId + "/refund", refund);
        assertThat(new BigDecimal(done.get("amount").asString())).isEqualByComparingTo("10000");
        assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(customer)
                .query(BigDecimal.class).single()).isEqualByComparingTo("10000");
    }

    @Test
    @Order(7)
    @DisplayName("serialCapture = required refuses a serial-tracked sale without one serial per unit, before payment")
    void serialRequired() {
        String serial = ok(201, "POST", "/products", Map.of("code", "RTS-" + suffix, "name", "Phone " + suffix,
                "productType", "stockable", "trackInventory", true, "serialTracking", true, "salesPrice", 50000))
                .get("id").asString();
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("serialCapture", "required")));
        Res refused = keyed(adminToken, "POST", "/pos/checkout", cashSale(sessionId, List.of(line(serial, 50000)),
                50000));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.raw().body()).contains("Scan the serial number of each unit of Phone " + suffix);
        Map<String, Object> unknown = line(serial, 50000);
        unknown.put("serialNumbers", List.of("NO-SUCH-" + suffix));
        Res missing = keyed(adminToken, "POST", "/pos/checkout", cashSale(sessionId, List.of(unknown), 50000));
        assertThat(missing.status()).as(missing.raw().body()).isEqualTo(400);
        assertThat(missing.raw().body()).contains("Serial number(s) not in stock at this till: NO-SUCH-" + suffix);
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("serialCapture", "prompt")));
    }

    @Test
    @Order(8)
    @DisplayName("noSaleRequiresApproval: a cashier's no-sale opening needs a manager PIN, recorded as the approver")
    void noSaleApproval() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noSaleRequiresApproval", true)));
        Res refused = keyed(cashier, "POST", "/pos/cash-drawer/openings", Map.of("sessionId", cashierSessionId,
                "reason", "no_sale"));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        Res approved = keyed(cashier, "POST", "/pos/cash-drawer/openings", Map.of("sessionId", cashierSessionId,
                "reason", "no_sale", "overrideById", adminId, "overridePin", PIN));
        assertThat(approved.status()).as(approved.raw().body()).isEqualTo(200);
        assertThat(approved.body().get("approvedById").asString()).isEqualTo(adminId);
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noSaleRequiresApproval", false)));
    }

    @Test
    @Order(9)
    @DisplayName("with a fiscal provider a POS invoice is queued, signed by the job (FDN + QR) and a refund queues a"
            + " credit note")
    void fiscalOutbox() {
        ok(200, "GET", "/sales/settings", null);
        jdbc.sql("UPDATE \"SalesSettings\" SET \"fiscalProvider\" = 'mock' WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
        JsonNode sale = money(200, "POST", "/pos/checkout", cashSale(sessionId, List.of(line(productId, 10000)),
                10000));
        String invoiceId = sale.get("invoiceId").asString();
        assertThat(sale.get("fiscal").get("status").asString()).isEqualTo("pending");
        assertThat(jdbc.sql("SELECT \"fiscalStatus\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(String.class).single()).isEqualTo("pending");

        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), fiscal::processAll);
        Map<String, Object> inv = jdbc.sql("SELECT \"fiscalStatus\", \"fiscalCode\", \"fiscalQr\" FROM \"Invoice\""
                + " WHERE id = ?").param(invoiceId).query().singleRow();
        assertThat(inv.get("fiscalStatus")).isEqualTo("signed");
        assertThat((String) inv.get("fiscalCode")).startsWith("FDN-");
        assertThat((String) inv.get("fiscalQr")).contains("/verify/");

        money(200, "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Faulty", "overrideById",
                adminId, "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId));
        assertThat(jdbc.sql("SELECT count(*) FROM \"FiscalDocument\" WHERE \"invoiceId\" = ? AND \"ownerKind\" = 'pos'"
                + " AND operation = 'credit_note'").param(invoiceId).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    @Order(10)
    @DisplayName("an offline sale with a discount and no reason is applied and flagged, never dead-lettered (audit P0-1)")
    void offlineDiscountReplay() {
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Retail till " + suffix,
                "platform", "android"));
        String provisional = "RTL-OFF-" + suffix;
        Map<String, Object> l = line(productId, 10000);
        l.put("discountPercent", 15);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", "sale-" + UUID.randomUUID());
        payload.put("provisionalNumber", provisional);
        payload.put("cashSessionId", sessionId);
        payload.put("lines", List.of(l));
        payload.put("tenders", List.of(Map.of("method", "cash", "amount", 8500)));
        payload.put("amountTendered", 8500);
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("opId", payload.get("clientId"));
        op.put("deviceSeq", 1);
        op.put("type", "sale.checkout");
        op.put("actorUserId", adminId);
        op.put("occurredAt", java.time.Instant.now().minusSeconds(300).toString());
        op.put("payload", payload);
        Res r = call("POST", "/sync/push", Map.of("deviceId", device.get("id").asString(), "ops", List.of(op)),
                Map.of("X-Device-Token", device.get("deviceToken").asString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        JsonNode result = r.body().get("results").get(0);
        assertThat(result.get("status").asString()).as(result.toString()).isEqualTo("applied");
        String notes = jdbc.sql("SELECT coalesce(notes, '') FROM \"Invoice\" WHERE \"organizationId\" = ? AND"
                + " \"provisionalNumber\" = ?").params(demoOrg, provisional).query(String.class).single();
        assertThat(notes).contains("Offline discount without approval");
    }
}
