package com.inventoryerp.pos;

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
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * R-series (docs/spec/pos-retail.md): POS bills and refunds in whole currency units, and the optional cash-rounding
 * increment. DEMO's currency is UGX (0 decimals).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosRetailRoundingIT extends ApiTestSupport {

    static final String PIN = "4321";

    String oddProductId;
    String productId;
    String registerId;
    String sessionId;
    String adminId;

    Res keyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(int status, String method, String path, Object body) {
        Res r = keyed(method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        oddProductId = ok(201, "POST", "/products", Map.of("code", "RND-" + suffix, "name", "Odd " + suffix,
                "productType", "service", "salesPrice", 3333)).get("id").asString();
        productId = ok(201, "POST", "/products", Map.of("code", "RNE-" + suffix, "name", "Even " + suffix,
                "productType", "service", "salesPrice", 10000)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "RREG-" + suffix, "name", "Rounding till"))
                .get("id").asString();
        sessionId = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0))
                .get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
    }

    @AfterAll
    void restore() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding", Map.of("increment", 0))));
        keyed("POST", "/cash-sessions/close", Map.of("sessionId", sessionId, "closingAmount", 0));
    }

    Map<String, Object> discounted(double pct) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("productId", oddProductId, "description", "Odd",
                "quantity", 1, "unitPrice", 3333, "discountPercent", pct, "discountReason", "Damaged box"));
        return line;
    }

    @Test
    @Order(1)
    @DisplayName("a 15 % discount on 3,333 UGX is billed and tendered as 2,833, with a rounding line")
    void discountedSaleIsWhole() {
        JsonNode quote = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(discounted(15))));
        assertThat(quote.get("total").decimalValue()).isEqualByComparingTo("2833");
        assertThat(quote.get("rounding").get("amount").decimalValue()).isEqualByComparingTo("-0.05");
        assertThat(quote.get("rounding").get("cashTotal").decimalValue()).isEqualByComparingTo("2833");

        JsonNode sale = money(200, "POST", "/pos/checkout", Map.of("cashSessionId", sessionId, "lines",
                List.of(discounted(15)), "overrideById", adminId, "overridePin", PIN, "expectedTotal", 2833,
                "tenders", List.of(Map.of("method", "cash", "amount", 2833))));
        String invoiceId = sale.get("invoiceId").asString();
        assertThat(jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(BigDecimal.class).single()).isEqualByComparingTo("2833");
        assertThat(jdbc.sql("SELECT subtotal FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"lineKind\" = 'rounding'")
                .param(invoiceId).query(BigDecimal.class).single()).isEqualByComparingTo("-0.05");
        assertBalanced(invoiceId);
    }

    @Test
    @Order(2)
    @DisplayName("a partial refund of a fractional line share pays whole currency; the last refund takes the rest")
    void refundsAreWhole() {
        // 3 × 10,000 less a 1,000 bill discount = 29,000; one unit's share is 9,666.666667.
        JsonNode sale = money(200, "POST", "/pos/checkout", Map.of("cashSessionId", sessionId, "lines",
                List.of(Map.of("productId", productId, "description", "Even", "quantity", 3, "unitPrice", 10000)),
                "transactionDiscountType", "fixed_amount", "transactionDiscountAmount", 1000,
                "discountReason", "Loyal customer", "overrideById", adminId, "overridePin", PIN,
                "tenders", List.of(Map.of("method", "cash", "amount", 29000))));
        String invoiceId = sale.get("invoiceId").asString();
        String lineId = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"productId\" IS NOT NULL")
                .param(invoiceId).query(String.class).single();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Returned", "overrideById", adminId,
                "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId));
        body.put("lines", List.of(Map.of("lineId", lineId, "quantity", 1)));
        JsonNode first = money(200, "POST", "/pos/invoices/" + invoiceId + "/refund", body);
        assertThat(new BigDecimal(first.get("amount").asString())).isEqualByComparingTo("9667");
        body.remove("lines");
        JsonNode rest = money(200, "POST", "/pos/invoices/" + invoiceId + "/refund", body);
        assertThat(new BigDecimal(rest.get("amount").asString())).isEqualByComparingTo("19333");
        assertThat(jdbc.sql("SELECT \"amountRefunded\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(BigDecimal.class).single()).isEqualByComparingTo("29000");
        for (String je : jdbc.sql("SELECT \"journalEntryId\" FROM \"PosRefund\" WHERE \"invoiceId\" = ?").param(invoiceId)
                .query(String.class).list()) {
            assertJournalBalanced(je);
        }
    }

    @Test
    @Order(3)
    @DisplayName("cash rounding to 50: the quote offers 2,850 for cash and a cash sale is invoiced at it")
    void cashRounding() {
        JsonNode settings = ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding",
                Map.of("increment", 50, "mode", "nearest"))));
        assertThat(settings.get("retail").get("cashRounding").get("increment").asInt()).isEqualTo(50);
        JsonNode read = ok(200, "GET", "/pos/settings", null);
        assertThat(read.get("retail").get("serialCapture").asString()).isEqualTo("prompt");
        JsonNode quote = ok(201, "POST", "/pos/orders/quote", Map.of("lines", List.of(discounted(15))));
        assertThat(quote.get("total").decimalValue()).isEqualByComparingTo("2833");
        assertThat(quote.get("rounding").get("cashTotal").decimalValue()).isEqualByComparingTo("2850");
        Res exact = keyed("POST", "/pos/checkout", Map.of("cashSessionId", sessionId, "lines", List.of(discounted(15)),
                "overrideById", adminId, "overridePin", PIN, "tenders", List.of(Map.of("method", "cash", "amount", 2833))));
        assertThat(exact.status()).as(exact.raw().body()).isEqualTo(400);
        JsonNode sale = money(200, "POST", "/pos/checkout", Map.of("cashSessionId", sessionId, "lines",
                List.of(discounted(15)), "overrideById", adminId, "overridePin", PIN, "expectedTotal", 2833,
                "tenders", List.of(Map.of("method", "cash", "amount", 2850))));
        String invoiceId = sale.get("invoiceId").asString();
        assertThat(jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(BigDecimal.class).single()).isEqualByComparingTo("2850");
        assertBalanced(invoiceId);
        Res badIncrement = call("PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding",
                Map.of("increment", -5))), Map.of("Authorization", "Bearer " + adminToken));
        assertThat(badIncrement.status()).isEqualTo(400);
    }

    void assertBalanced(String invoiceId) {
        assertJournalBalanced(jdbc.sql("SELECT \"journalEntryId\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(String.class).single());
    }

    void assertJournalBalanced(String journalEntryId) {
        Map<String, Object> sums = jdbc.sql("SELECT coalesce(sum(debit), 0) AS d, coalesce(sum(credit), 0) AS c"
                + " FROM \"JournalLine\" WHERE \"journalEntryId\" = ?").param(journalEntryId).query().singleRow();
        assertThat((BigDecimal) sums.get("d")).isEqualByComparingTo((BigDecimal) sums.get("c"));
        assertThat(((BigDecimal) sums.get("d")).signum()).isPositive();
    }
}
