package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Till sales in the sales reports (ADR-S094 §9.4): a return takes back the cost only of goods that came back to stock, a
 * return without a receipt is a return like any other, and what was owed on a past day knows the refunds and write-offs
 * that had happened by then, and only those.
 */
class SalesTillReportingIT extends SaleTestBase {

    static final String PIN = "4321";

    final LocalDate today = demoToday();
    final List<String> registers = new ArrayList<>();
    String warehouse;
    String session;

    @BeforeAll
    void till() {
        warehouse = pinPosWarehouse();
        session = openAdminShift("TR-" + sfx, registers);
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "any")));
    }

    @AfterAll
    void close() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "store_credit")));
        forceCloseSessions(registers);
    }

    /** A product of its own with 100 in stock at 60, sold at 100 without tax. */
    String item(String name) {
        String id = product(name + " " + sfx, "warn");
        receive(id, warehouse, 100);
        return id;
    }

    /** A till sale of {@code quantity}: paid in cash, or on account when there is a {@code customer}. */
    String sale(String product, int quantity, String customer) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashSessionId", session, "lines", List.of(Map.of("productId",
                product, "description", "Item", "quantity", quantity, "unitPrice", 100))));
        if (customer == null) {
            body.put("tenders", List.of(Map.of("method", "cash", "amount", quantity * 100)));
        } else {
            body.put("partnerId", customer);
            body.put("settleMode", "credit");
        }
        return money("/pos/checkout", body).get("invoiceId").asString();
    }

    JsonNode refund(String sale, int quantity, String disposition) {
        String line = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ?").param(sale).query(String.class)
                .single();
        return money("/pos/invoices/" + sale + "/refund", Map.of("reason", "Returned", "overrideById", adminId, "overridePin",
                PIN, "stockDisposition", disposition, "cashSessionId", session, "lines", List.of(Map.of("lineId", line,
                        "quantity", quantity))));
    }

    JsonNode run(String key, String more) {
        return ok(200, "GET", "/sales/report-center/run/" + key + "?from=" + today.minusDays(40) + "&to=" + today + "&" + more,
                null);
    }

    /** Net sales, cost and quantity of {@code product}. */
    void sold(String product, int revenue, int cost, int quantity) {
        JsonNode t = run("gp-product", "productId=" + product).get("totals");
        assertThat(t.get("revenue").decimalValue()).as("net sales").isEqualByComparingTo(BigDecimal.valueOf(revenue));
        assertThat(t.get("cost").decimalValue()).as("cost").isEqualByComparingTo(BigDecimal.valueOf(cost));
        assertThat(run("customer-summary", "productId=" + product).at("/totals/quantity").decimalValue()).as("quantity")
                .isEqualByComparingTo(BigDecimal.valueOf(quantity));
    }

    @Test
    @DisplayName("a refund takes back the cost of goods put back on the shelf, not of goods thrown away or kept")
    void costOfARefund() {
        String shelf = item("Shelf");
        String s = sale(shelf, 4, null);
        sold(shelf, 400, 240, 4);
        refund(s, 1, "restock");
        sold(shelf, 300, 180, 3);

        String bin = item("Bin");
        refund(sale(bin, 4, null), 1, "waste");
        sold(bin, 300, 240, 3);

        String kept = item("Kept");
        refund(sale(kept, 4, null), 4, "no_return");
        sold(kept, 0, 240, 0);

        assertThat(run("refunds", "search=Refund").get("rows").valueStream().map(r -> r.path("reference").asString("")))
                .as("the receipt that was paid back, without the id of the refund").anyMatch(r -> r.startsWith("Refund of "))
                .noneMatch(r -> r.matches(".*[0-9a-f]{8}-[0-9a-f]{4}-.*"));
    }

    @Test
    @DisplayName("a return without a receipt lowers net sales and is in the return, refund and credit reports")
    void withoutAReceipt() {
        String p = item("Unknown");
        BigDecimal before = collected();
        JsonNode ledger = tillAgainstLedger();
        sale(p, 3, null);
        JsonNode back = money("/pos/returns/no-receipt", Map.of("cashSessionId", session, "reason", "No receipt", "lines",
                List.of(Map.of("productId", p, "quantity", 1, "unitPrice", 100)), "refundTo", "cash", "stockDisposition",
                "restock", "overrideById", adminId, "overridePin", PIN));
        assertThat(back.get("amount").decimalValue()).isEqualByComparingTo("100");
        sold(p, 200, 120, 2);
        money("/pos/returns/no-receipt", Map.of("cashSessionId", session, "reason", "No receipt", "lines", List.of(Map.of(
                "productId", p, "quantity", 1, "unitPrice", 100)), "refundTo", "cash", "stockDisposition", "no_return",
                "overrideById", adminId, "overridePin", PIN));
        sold(p, 100, 120, 1);
        // the money left the drawer, although a return without a receipt is no payment document
        assertThat(collected().subtract(before)).as("300 taken, twice 100 paid back").isEqualByComparingTo("100");
        String c = customer();
        money("/pos/returns/no-receipt", Map.of("cashSessionId", session, "reason", "No receipt", "partnerId", c, "lines",
                List.of(Map.of("productId", item("Voucher"), "quantity", 1, "unitPrice", 50)), "refundTo", "store_credit",
                "stockDisposition", "restock", "overrideById", adminId, "overridePin", PIN));
        assertThat(collected().subtract(before)).as("store credit takes no money").isEqualByComparingTo("100");

        assertThat(run("return-register", "productId=" + p).get("rows").size()).isEqualTo(2);
        assertThat(run("credit-notes", "productId=" + p).get("rows").size()).isEqualTo(2);
        // money paid back is not about a product: the return is found by its number
        assertThat(run("refunds", "search=" + back.get("number").asString()).get("rows").size()).isEqualTo(1);
        assertThat(run("sales-by-channel", "productId=" + p).get("rows").valueStream().map(r -> r.get("label").asString())
                .toList()).hasSize(1);
        // the ledger check knows the sale and the three returns, and none of them is a difference
        JsonNode r5b = tillAgainstLedger();
        assertThat(r5b.get("documents").asInt() - ledger.get("documents").asInt()).as(r5b.toString()).isEqualTo(4);
        assertThat(r5b.path("exceptions").asInt(0)).as(r5b.toString()).isEqualTo(ledger.path("exceptions").asInt(0));
        assertThat(r5b.get("report").decimalValue().subtract(ledger.get("report").decimalValue())).as("300 sold, 250 returned")
                .isEqualByComparingTo("50");
        assertThat(r5b.get("ledger").decimalValue().subtract(ledger.get("ledger").decimalValue())).isEqualByComparingTo("50");
    }

    /** Till revenue of the whole company as the reports and as the ledger have it; other tests write till sales without a journal. */
    JsonNode tillAgainstLedger() {
        return run("ledger-reconciliation", "").get("rows").valueStream().filter(r -> "R5B".equals(r.get("check").asString()))
                .findFirst().orElseThrow();
    }

    @Test
    @DisplayName("what was owed on a past day: a refund and a write-off count from the day they happened")
    void owedOnAPastDay() throws Exception {
        String p = item("Account");
        String c = customer();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = 100000 WHERE id = ?").param(c).update();
        String s = sale(p, 5, c); // 500 on account
        refund(s, 2, "restock"); // lowers what is owed; nothing is paid out
        assertThat(owed(c, today)).isEqualByComparingTo("300");
        money("/pos/invoices/" + s + "/write-off", Map.of("reason", "Left town"));
        assertThat(owed(c, today)).isEqualByComparingTo("0");

        // the sale 20 days ago, the refund 10, the write-off 5
        jdbc.sql("UPDATE \"Invoice\" SET \"issueDate\" = \"issueDate\" - interval '20 days', \"dueDate\" = NULL WHERE id = ?")
                .param(s).update();
        asOwner("PosRefund", "UPDATE \"PosRefund\" SET \"createdAt\" = \"createdAt\" - interval '10 days' WHERE \"invoiceId\" = '"
                + s + "'");
        asOwner("JournalEntry", "UPDATE \"JournalEntry\" SET \"postingDate\" = \"postingDate\" - interval '5 days' WHERE"
                + " \"sourceType\" = 'pos_invoice_writeoff' AND \"sourceId\" = '" + s + "'");
        assertThat(owed(c, today.minusDays(21))).as("before the sale").isEqualByComparingTo("0");
        assertThat(owed(c, today.minusDays(20))).as("the day of the sale").isEqualByComparingTo("500");
        assertThat(owed(c, today.minusDays(11))).as("before the refund").isEqualByComparingTo("500");
        assertThat(owed(c, today.minusDays(10))).as("after the refund").isEqualByComparingTo("300");
        assertThat(owed(c, today.minusDays(6))).as("before the write-off").isEqualByComparingTo("300");
        assertThat(owed(c, today.minusDays(5))).as("after the write-off").isEqualByComparingTo("0");
    }

    /** Cash collected today, as the presentation, the collection targets and the performance module count it. */
    BigDecimal collected() {
        return ok(200, "GET", "/sales/analytics/presentation?from=" + today + "&to=" + today, null)
                .at("/kpis/collections/current").decimalValue();
    }

    /** What {@code partner} owed at the end of {@code day}. */
    BigDecimal owed(String partner, LocalDate day) {
        JsonNode t = ok(200, "GET", "/sales/report-center/run/invoice-aging?partnerId=" + partner + "&asOf=" + day, null)
                .at("/totals/total");
        return t.isNumber() ? t.decimalValue() : BigDecimal.ZERO;
    }
}
