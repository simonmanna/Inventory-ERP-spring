package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS restaurant W8 (ADR-S099): the restaurant service charge is one more line of the same POS invoice — its own
 * revenue account (Service Charge Income, 4150) and, by default, VAT at the configured / default sales tax — so the
 * quote, the settle, split bills, refunds, receipts and the shift report agree. Disabled (the default), outside the
 * {@code serviceCharge} capability, or on a takeaway order, nothing changes.
 */
class PosServiceChargeIT extends ApiTestSupport {

    static final AtomicInteger NUMBER = new AtomicInteger(880_000 + (int) (Math.random() * 9_000));
    static final String PIN = "77" + (100_000 + (int) (Math.random() * 899_999));

    String sfx;
    String registerId;
    String sessionId;
    String productId;
    String vatId;
    String adminId;
    final List<String> orders = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        vatId = ok(201, "POST", "/taxes", Map.of("name", "SC VAT " + sfx, "rate", 18, "type", "vat",
                "vatCategory", "standard")).get("id").asString();
        productId = ok(201, "POST", "/products", Map.of("code", "SC-" + sfx, "name", "Steak " + sfx,
                "productType", "service", "salesPrice", 50000, "taxId", vatId)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "SC-" + sfx, "name", "SC till " + sfx))
                .get("id").asString();
        sessionId = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0))
                .get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        oddProductId = ok(201, "POST", "/products", Map.of("code", "SCO-" + sfx, "name", "Soup " + sfx,
                "productType", "service", "salesPrice", 11111, "taxId", vatId)).get("id").asString();
    }

    String oddProductId;

    /** 11,111 (UGX, 0 decimals) a unit, VAT 18 % — three make a 33,333 net bill whose 10 % is fractional. */
    Map<String, Object> oddLine(int qty) {
        return Map.of("productId", oddProductId, "description", "Soup", "quantity", qty, "unitPrice", 11111,
                "taxId", vatId, "taxInclusive", false);
    }

    static void assertWhole(BigDecimal v, String what) {
        assertThat(v.stripTrailingZeros().scale()).as(what + " " + v.toPlainString() + " in whole UGX").isLessThanOrEqualTo(0);
    }

    @AfterEach
    void backToDefaults() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe", "capabilities", Map.of(), "serviceCharge",
                Map.of("enabled", false, "percent", 0, "taxable", true, "appliesTo", "dine_in", "taxId", "")));
    }

    @AfterAll
    void cleanup() {
        for (String id : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status NOT IN ('closed', 'cancelled')")
                    .param(id).update();
        }
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    Res keyed(String method, String path, Object body, String key) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", key));
    }

    JsonNode money(int status, String method, String path, Object body) {
        Res r = keyed(method, path, body, UUID.randomUUID().toString());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    void restaurant(boolean taxable) {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant", "serviceCharge", Map.of("enabled", true,
                "percent", 10, "taxable", taxable, "taxId", vatId)));
    }

    Map<String, Object> line(int qty) {
        return Map.of("productId", productId, "description", "Steak", "quantity", qty, "unitPrice", 50000,
                "taxId", vatId, "taxInclusive", false);
    }

    String table() {
        int n = NUMBER.incrementAndGet();
        return ok(201, "POST", "/pos/tables", Map.of("name", "SC " + n, "number", n)).get("id").asString();
    }

    JsonNode quote(String orderType, int qty) {
        return ok(201, "POST", "/pos/orders/quote", Map.of("orderType", orderType, "lines", List.of(line(qty))));
    }

    JsonNode checkout(String orderType, int qty, double total, String key) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashSessionId", sessionId, "orderType", orderType,
                "lines", List.of(line(qty)), "expectedTotal", total,
                "tenders", List.of(Map.of("method", "cash", "amount", total))));
        Res r = keyed("POST", "/pos/checkout", body, key);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        orders.add(r.body().get("orderId").asString());
        return r.body();
    }

    List<Map<String, Object>> serviceLines(String invoiceId) {
        return jdbc.sql("SELECT ii.description, ii.subtotal, ii.\"taxAmount\", ii.total, ii.\"refundedQty\", a.code"
                + " FROM \"InvoiceItem\" ii LEFT JOIN \"Account\" a ON a.id = ii.\"accountId\" WHERE ii.\"invoiceId\" = ?"
                + " AND ii.\"lineKind\" = 'service_charge'").param(invoiceId).query().listOfRows();
    }

    BigDecimal invoiceTotal(String invoiceId) {
        return jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(invoiceId).query(BigDecimal.class)
                .single();
    }

    /** Net credit (credit − debit) the sale's journal put on account {@code code}. */
    BigDecimal credited(String invoiceId, String sourceType, String code) {
        return jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON"
                + " e.id = l.\"journalEntryId\" JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE e.\"sourceType\" = ?"
                + " AND e.\"sourceId\" = ? AND a.code = ?").params(sourceType, invoiceId, code).query(BigDecimal.class)
                .single();
    }

    BigDecimal vatCredited(String sourceType, String sourceId) {
        return jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON"
                + " e.id = l.\"journalEntryId\" WHERE e.\"sourceType\" = ? AND e.\"sourceId\" = ? AND l.\"accountId\" ="
                + " (SELECT coalesce(t.\"accountId\", (SELECT m.\"accountId\" FROM \"AccountMapping\" m WHERE"
                + " m.\"organizationId\" = t.\"organizationId\" AND m.key = 'tax_payable' AND m.\"deletedAt\" IS NULL))"
                + " FROM \"Tax\" t WHERE t.id = ?)").params(sourceType, sourceId, vatId).query(BigDecimal.class).single();
    }

    BigDecimal imbalance(String sourceType, String sourceId) {
        return jdbc.sql("SELECT coalesce(sum(l.debit) - sum(l.credit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e"
                + " ON e.id = l.\"journalEntryId\" WHERE e.\"sourceType\" = ? AND e.\"sourceId\" = ?")
                .params(sourceType, sourceId).query(BigDecimal.class).single();
    }

    String text(String path) {
        var r = downloadBytes(path);
        assertThat(r.statusCode()).as(path).isEqualTo(200);
        return new String(r.body(), java.nio.charset.StandardCharsets.UTF_8);
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("disabled (the default): no service-charge line, totals and GL exactly as before")
    void disabledChangesNothing() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        JsonNode settings = ok(200, "GET", "/pos/settings", null);
        assertThat(settings.get("capabilities").get("serviceCharge").asBoolean()).as("restaurant capability").isTrue();
        assertThat(settings.get("serviceCharge").get("active").asBoolean()).as("not enabled").isFalse();
        JsonNode q = quote("dine_in", 2);
        assertThat(q.get("total").decimalValue()).isEqualByComparingTo("118000");
        assertThat(q.has("serviceCharge")).isFalse();
        JsonNode sale = checkout("dine_in", 2, 118000, UUID.randomUUID().toString());
        String inv = sale.get("invoiceId").asString();
        assertThat(invoiceTotal(inv)).isEqualByComparingTo("118000");
        assertThat(serviceLines(inv)).isEmpty();
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("enabled + taxable: own line, VAT on it, Cr Service Charge Income + VAT; quote = invoice = payment")
    void taxableCharge() {
        restaurant(true);
        JsonNode q = quote("dine_in", 2);
        // items 100,000 + VAT 18,000; service 10% = 10,000 + VAT 1,800 → 129,800
        assertThat(q.get("total").decimalValue()).isEqualByComparingTo("129800");
        assertThat(q.get("serviceCharge").get("amount").decimalValue()).isEqualByComparingTo("10000");
        assertThat(q.get("serviceCharge").get("taxAmount").decimalValue()).isEqualByComparingTo("1800");
        assertThat(q.get("serviceCharge").get("label").asString()).isEqualTo("Service charge 10%");
        assertThat(q.get("lines")).as("item lines only").hasSize(1);

        Res stale = keyed("POST", "/pos/checkout", Map.of("cashSessionId", sessionId, "orderType", "dine_in",
                "lines", List.of(line(2)), "expectedTotal", 118000,
                "tenders", List.of(Map.of("method", "cash", "amount", 118000))), UUID.randomUUID().toString());
        assertThat(stale.status()).as("a total without the charge is stale: " + stale.raw().body()).isEqualTo(400);

        JsonNode sale = checkout("dine_in", 2, 129800, UUID.randomUUID().toString());
        String inv = sale.get("invoiceId").asString();
        assertThat(sale.get("total").decimalValue()).isEqualByComparingTo("129800");
        assertThat(invoiceTotal(inv)).isEqualByComparingTo("129800");
        List<Map<String, Object>> svc = serviceLines(inv);
        assertThat(svc).hasSize(1);
        assertThat(svc.getFirst().get("description")).isEqualTo("Service charge 10%");
        assertThat((BigDecimal) svc.getFirst().get("subtotal")).isEqualByComparingTo("10000");
        assertThat((BigDecimal) svc.getFirst().get("taxAmount")).isEqualByComparingTo("1800");
        assertThat(svc.getFirst().get("code")).as("Service Charge Income account").isEqualTo("4150");
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("10000");
        assertThat(vatCredited("pos_invoice", inv)).isEqualByComparingTo("19800");
        assertThat(imbalance("pos_invoice", inv)).isEqualByComparingTo("0");
        String receipt = text("/pos/receipts/" + inv + "/text");
        assertThat(receipt).contains("Service charge 10%:").contains("129,800");
    }

    @Test
    @DisplayName("enabled, not taxable: the charge carries no VAT")
    void nonTaxableCharge() {
        restaurant(false);
        assertThat(quote("dine_in", 2).get("total").decimalValue()).isEqualByComparingTo("128000");
        String inv = checkout("dine_in", 2, 128000, UUID.randomUUID().toString()).get("invoiceId").asString();
        assertThat((BigDecimal) serviceLines(inv).getFirst().get("taxAmount")).isEqualByComparingTo("0");
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("10000");
        assertThat(vatCredited("pos_invoice", inv)).isEqualByComparingTo("18000");
    }

    @Test
    @DisplayName("capability gates it: cafe mode or a takeaway order is never charged; an override turns it on")
    void capabilityAndOrderType() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe", "serviceCharge", Map.of("enabled", true,
                "percent", 10, "taxId", vatId)));
        assertThat(quote("dine_in", 2).get("total").decimalValue()).as("cafe").isEqualByComparingTo("118000");
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("serviceCharge", true)));
        assertThat(quote("dine_in", 2).get("total").decimalValue()).as("cafe + override")
                .isEqualByComparingTo("129800");
        restaurant(true);
        assertThat(quote("takeaway", 2).get("total").decimalValue()).as("takeaway").isEqualByComparingTo("118000");
        String inv = checkout("takeaway", 2, 118000, UUID.randomUUID().toString()).get("invoiceId").asString();
        assertThat(serviceLines(inv)).isEmpty();
        ok(200, "PATCH", "/pos/settings", Map.of("serviceCharge", Map.of("appliesTo", "all")));
        assertThat(quote("takeaway", 2).get("total").decimalValue()).as("appliesTo all")
                .isEqualByComparingTo("129800");
        Res bad = as("PATCH", "/pos/settings", Map.of("serviceCharge", Map.of("percent", 150)));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.raw().body()).contains("serviceCharge.percent must not be greater than 100");
    }

    @Test
    @DisplayName("table tab: pre-bill shows the charge, settle takes it, the shift report shows it as its own figure")
    void tableTabSettle() {
        restaurant(true);
        String tableId = table();
        JsonNode tab = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line(2)), "newRound", true));
        String orderId = tab.get("id").asString();
        orders.add(orderId);
        String bill = text("/pos/receipts/" + orderId + "/text");
        assertThat(bill).contains("Service charge 10%:").contains("129,800");
        JsonNode settled = money(200, "POST", "/pos/tabs/" + tableId + "/settle", Map.of("cashSessionId", sessionId,
                "expectedTotal", 129800, "tenders", List.of(Map.of("method", "cash", "amount", 129800))));
        String inv = settled.get("invoiceId").asString();
        assertThat(invoiceTotal(inv)).isEqualByComparingTo("129800");
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("10000");
        JsonNode x = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + sessionId, null);
        assertThat(dec(x.get("totals").get("serviceChargeTotal"))).isGreaterThanOrEqualTo(d("10000"));
        boolean bucket = false;
        for (JsonNode c : x.get("byCategory")) {
            bucket |= "Service charge".equals(c.get("categoryName").asString());
        }
        assertThat(bucket).as("service charge bucket in byCategory").isTrue();
    }

    @Test
    @DisplayName("split equally: each bill carries the charge on its own share")
    void splitBills() {
        restaurant(true);
        String tableId = table();
        String orderId = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line(2)), "newRound", true)).get("id").asString();
        orders.add(orderId);
        JsonNode state = ok(201, "POST", "/pos/tabs/" + tableId + "/split/equal", Map.of("count", 2));
        assertThat(state.get("summary").get("tableTotal").decimalValue()).isEqualByComparingTo("129800");
        JsonNode billOne = state.get("bills").get(0);
        assertThat(billOne.get("totalAmount").decimalValue()).as("59,000 + 5,000 + 900").isEqualByComparingTo("64900");
        JsonNode paid = money(200, "POST", "/pos/split-bills/" + billOne.get("id").asString() + "/settle",
                Map.of("cashSessionId", sessionId, "expectedTotal", 64900,
                        "tenders", List.of(Map.of("method", "cash", "amount", 64900))));
        String inv = paid.get("invoiceId").asString();
        assertThat(invoiceTotal(inv)).isEqualByComparingTo("64900");
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("5000");
    }

    @Test
    @DisplayName("partial refund reverses the charge in proportion; the last item takes what is left")
    void refundProportional() {
        restaurant(true);
        JsonNode sale = checkout("dine_in", 2, 129800, UUID.randomUUID().toString());
        String inv = sale.get("invoiceId").asString();
        String itemLine = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"lineKind\" IS NULL")
                .param(inv).query(String.class).single();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Cold", "overrideById", adminId,
                "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId,
                "lines", List.of(Map.of("lineId", itemLine, "quantity", 1))));
        JsonNode first = money(200, "POST", "/pos/invoices/" + inv + "/refund", body);
        // one steak 50,000 + 9,000 VAT, half the service charge 5,000 + 900 VAT
        assertThat(dec(first.get("amount"))).isEqualByComparingTo("64900");
        assertThat((BigDecimal) serviceLines(inv).getFirst().get("refundedQty")).isEqualByComparingTo("0.5");
        String refundId = first.get("refundId").asString();
        assertThat(credited(refundId, "pos_refund", "4150")).isEqualByComparingTo("-5000");
        JsonNode second = money(200, "POST", "/pos/invoices/" + inv + "/refund", body);
        assertThat(dec(second.get("amount"))).isEqualByComparingTo("64900");
        assertThat(second.get("status").asString()).isEqualTo("refunded");
        assertThat((BigDecimal) serviceLines(inv).getFirst().get("refundedQty")).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("UGX (0 decimals): 10 % of 33,333 is 3,333, not 3,333.30; refund and split shares are whole too")
    void roundsToCurrencyDecimals() {
        restaurant(false);
        JsonNode q = ok(201, "POST", "/pos/orders/quote", Map.of("orderType", "dine_in", "lines", List.of(oddLine(3))));
        BigDecimal charge = q.get("serviceCharge").get("amount").decimalValue();
        assertThat(charge).isEqualByComparingTo("3333");
        assertWhole(charge, "charge");
        BigDecimal total = q.get("total").decimalValue();
        Res r = keyed("POST", "/pos/checkout", new LinkedHashMap<>(Map.of("cashSessionId", sessionId, "orderType",
                "dine_in", "lines", List.of(oddLine(3)), "expectedTotal", total,
                "tenders", List.of(Map.of("method", "cash", "amount", total)))), UUID.randomUUID().toString());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        orders.add(r.body().get("orderId").asString());
        String inv = r.body().get("invoiceId").asString();
        assertThat((BigDecimal) serviceLines(inv).getFirst().get("subtotal")).isEqualByComparingTo("3333");
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("3333");

        // refund 1 of 3: the charge's share is 3,333 / 3 = 1,111 (not 1,110.998889)
        String itemLine = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"lineKind\" IS NULL")
                .param(inv).query(String.class).single();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Cold", "overrideById", adminId,
                "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId,
                "lines", List.of(Map.of("lineId", itemLine, "quantity", 1))));
        JsonNode refund = money(200, "POST", "/pos/invoices/" + inv + "/refund", body);
        BigDecimal reversed = credited(refund.get("refundId").asString(), "pos_refund", "4150").negate();
        assertThat(reversed).isEqualByComparingTo("1111");
        JsonNode rest = money(200, "POST", "/pos/invoices/" + inv + "/refund", new LinkedHashMap<>(Map.of("reason",
                "Cold", "overrideById", adminId, "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId",
                sessionId, "lines", List.of(Map.of("lineId", itemLine, "quantity", 2)))));
        BigDecimal reversedRest = credited(rest.get("refundId").asString(), "pos_refund", "4150").negate();
        assertThat(reversedRest).as("the last refund takes what is left").isEqualByComparingTo("2222");

        // split 3 soups equally in 2: each bill's charge is 10 % of 16,666.5 = 1,667 (whole), not 1,666.65
        String tableId = table();
        String orderId = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(oddLine(3)), "newRound", true)).get("id").asString();
        orders.add(orderId);
        JsonNode state = ok(201, "POST", "/pos/tabs/" + tableId + "/split/equal", Map.of("count", 2));
        JsonNode billOne = state.get("bills").get(0);
        BigDecimal due = billOne.get("totalAmount").decimalValue();
        JsonNode paid = money(200, "POST", "/pos/split-bills/" + billOne.get("id").asString() + "/settle",
                Map.of("cashSessionId", sessionId, "expectedTotal", due,
                        "tenders", List.of(Map.of("method", "cash", "amount", due))));
        BigDecimal billCharge = credited(paid.get("invoiceId").asString(), "pos_invoice", "4150");
        assertWhole(billCharge, "split bill charge");
        assertThat(billCharge).isEqualByComparingTo("1667");
    }

    @Test
    @DisplayName("a replay with the same Idempotency-Key posts the service charge once")
    void idempotentReplay() {
        restaurant(true);
        String key = UUID.randomUUID().toString();
        JsonNode a = checkout("dine_in", 2, 129800, key);
        JsonNode b = checkout("dine_in", 2, 129800, key);
        assertThat(b.get("invoiceId").asString()).isEqualTo(a.get("invoiceId").asString());
        String inv = a.get("invoiceId").asString();
        assertThat(serviceLines(inv)).hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM \"JournalEntry\" WHERE \"sourceType\" = 'pos_invoice' AND"
                + " \"sourceId\" = ?").param(inv).query(Long.class).single()).isEqualTo(1L);
        assertThat(credited(inv, "pos_invoice", "4150")).isEqualByComparingTo("10000");
    }
}
