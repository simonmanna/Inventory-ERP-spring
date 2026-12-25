package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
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
import tools.jackson.databind.JsonNode;

/**
 * An item given away (without a price, or 100 % off) is sold and taken back with the rest of the bill, also when its
 * category books to an income account of its own, to which nothing else of the bill goes. It has no line in the journal.
 */
class PosFreeItemIT extends ApiTestSupport {

    static final String PIN = "4321";

    final List<String> registers = new ArrayList<>();
    String sfx;
    String bottleId;
    String sodaId;
    String glassId;
    String ownIncome;
    String sessionId;
    String adminId;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String income = jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE \"organizationId\" = ? AND id = (SELECT"
                + " \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = 'sales_revenue' LIMIT 1)")
                .params(demoOrg, demoOrg).query(String.class).single();
        ownIncome = ok(201, "POST", "/accounts", Map.of("code", "SODA-" + sfx, "name", "Soda sales " + sfx, "categoryId",
                income)).get("id").asString();
        String sodas = ok(201, "POST", "/product-categories", Map.of("name", "Sodas " + sfx, "incomeAccountId", ownIncome))
                .get("id").asString();
        bottleId = ok(201, "POST", "/products", Map.of("code", "FI-B-" + sfx, "name", "Bottle " + sfx, "productType",
                "service", "salesPrice", 50000)).get("id").asString();
        sodaId = ok(201, "POST", "/products", Map.of("code", "FI-S-" + sfx, "name", "Soda " + sfx, "productType",
                "service", "salesPrice", 2000, "categoryId", sodas)).get("id").asString();
        glassId = ok(201, "POST", "/products", Map.of("code", "FI-G-" + sfx, "name", "Gift glass " + sfx, "productType",
                "service", "salesPrice", 0, "categoryId", sodas)).get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        sessionId = openAdminShift("FI-" + sfx, registers);
    }

    @AfterAll
    void restore() {
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    JsonNode money(String path, Object body) {
        Res r = call("POST", path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    static Map<String, Object> line(String productId, String name, int price) {
        return new LinkedHashMap<>(Map.of("productId", productId, "description", name, "quantity", 1, "unitPrice",
                price));
    }

    /** A bottle for 50,000 and what goes with it, paid in cash. */
    String sold(Map<String, Object> with) {
        return money("/pos/checkout", Map.of("cashSessionId", sessionId, "lines", List.of(line(bottleId, "Bottle", 50000),
                with), "overrideById", adminId, "overridePin", PIN, "tenders", List.of(Map.of("method", "cash", "amount",
                50000)))).get("invoiceId").asString();
    }

    Map<String, Object> freeSoda() {
        Map<String, Object> soda = line(sodaId, "Soda", 2000);
        soda.put("discountPercent", 100);
        soda.put("discountReason", "With the bottle");
        return soda;
    }

    /** How many lines of a balanced entry are on the soda's own account. */
    int onItsAccount(String table, String id) {
        Map<String, Object> sums = jdbc.sql("SELECT sum(l.debit) AS d, sum(l.credit) AS c, count(*) FILTER (WHERE"
                + " l.\"accountId\" = ?) AS n FROM \"" + table + "\" x JOIN \"JournalLine\" l ON l.\"journalEntryId\" ="
                + " x.\"journalEntryId\" WHERE x.id = ?").params(ownIncome, id).query().singleRow();
        assertThat((BigDecimal) sums.get("d")).isEqualByComparingTo("50000")
                .isEqualByComparingTo((BigDecimal) sums.get("c"));
        return ((Number) sums.get("n")).intValue();
    }

    @Test
    @DisplayName("a soda or a glass given with a bottle is sold, and the bill with both of them is taken back in full")
    void soldAndTakenBack() {
        for (Map<String, Object> free : List.of(freeSoda(), line(glassId, "Gift glass", 0))) {
            String invoiceId = sold(free);
            assertThat(onItsAccount("Invoice", invoiceId)).isZero();

            JsonNode back = money("/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Returned", "overrideById",
                    adminId, "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId));
            assertThat(back.get("status").asString()).isEqualTo("refunded");
            assertThat(new BigDecimal(back.get("amount").asString())).isEqualByComparingTo("50000");
            assertThat(onItsAccount("PosRefund", back.get("refundId").asString())).isZero();
        }
    }

    @Test
    @DisplayName("the same on an invoice of the office, and a credit note takes it back")
    void invoicedAndCredited() {
        String customer = ok(201, "POST", "/partners", Map.of("name", "Wholesale " + sfx, "isCustomer", true)).get("id")
                .asString();
        Map<String, Object> free = line(sodaId, "Soda", 2000);
        free.put("discountPercent", 100);
        Map<String, Object> document = Map.of("partnerId", customer, "issueDate", demoToday().toString(), "lines",
                List.of(line(bottleId, "Bottle", 50000), free));
        String invoiceId = ok(200, "POST", "/invoices", document).get("id").asString();
        ok(200, "POST", "/invoices/" + invoiceId + "/post", null);
        assertThat(onItsAccount("Document", invoiceId)).isZero();

        Map<String, Object> credit = new LinkedHashMap<>(document);
        credit.put("reversedDocumentId", invoiceId);
        String creditId = ok(200, "POST", "/credit-notes", credit).get("id").asString();
        ok(200, "POST", "/credit-notes/" + creditId + "/post", null);
        assertThat(onItsAccount("Document", creditId)).isZero();
    }
}
