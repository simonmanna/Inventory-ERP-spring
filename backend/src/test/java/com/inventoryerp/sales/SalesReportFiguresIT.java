package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Figures of the report center worked out by hand (ADR-S094 §9.4): money paid back, written off or received in advance,
 * what was owed on a past day, who counts as a customer, growth of a month that is not over, and the cost of what came back.
 */
class SalesReportFiguresIT extends SaleTestBase {

    final LocalDate today = demoToday();

    // ------------------------------------------------------------------ fixtures

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    /** A posted invoice of {@code quantity} × {@code price}, with 18 % VAT when {@code taxed}. */
    String invoice(String customer, String product, LocalDate day, int quantity, int price, boolean taxed) {
        Map<String, Object> line = body("productId", product, "quantity", quantity, "unitPrice", price);
        if (taxed) {
            line.put("taxId", vat);
        }
        String id = ok(200, "POST", "/invoices", body("partnerId", customer, "issueDate", day.toString(), "dueDate",
                day.toString(), "lines", List.of(line))).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        return id;
    }

    String receipt(String customer, String invoice, int amount) {
        return money("/payments", body("partnerId", customer, "paymentDate", today.toString(), "amount", amount,
                "paymentMethod", "bank", "allocations", List.of(Map.of("documentId", invoice, "amount", amount)))).get("id")
                .asString();
    }

    /** A credit note of {@code quantity} × 100 + VAT on {@code invoice}, posted and applied to it. */
    String credit(String customer, String invoice, String product, int quantity, boolean taxed) {
        Map<String, Object> line = body("productId", product, "quantity", quantity, "unitPrice", 100);
        if (taxed) {
            line.put("taxId", vat);
        }
        return money("/sales/credit-notes", body("partnerId", customer, "type", "billing_error", "reason", "Overcharged",
                "invoiceId", invoice, "lines", List.of(line))).get("id").asString();
    }

    void writeOff(String invoice, int amount) {
        String badDebt = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key = 'operating_expense' AND a.\"isPostable\" AND a.\"isActive\""
                + " AND a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg).query(String.class).single();
        money("/sales/invoices/" + invoice + "/write-off", Map.of("reason", "Customer closed", "amount", amount, "accountId",
                badDebt));
    }

    /** A confirmed order of {@code quantity} × 100 at the branch; the goods leave from its location. */
    String order(String customer, String product, int quantity) {
        Map<String, Object> b = orderBody(branch, customer, product, quantity);
        b.put("locationId", location);
        String id = ok(201, "POST", "/sales/orders", b).get("id").asString();
        ok(200, "POST", "/sales/orders/" + id + "/confirm", null);
        return id;
    }

    void deliver(String order, int quantity) {
        JsonNode d = ok(201, "POST", "/sales/orders/" + order + "/deliveries", Map.of("vehiclePlate", "UBF 1", "lines",
                List.of(Map.of("lineId", line(order), "quantity", quantity))));
        String id = d.get("id").asString();
        money("/sales/deliveries/" + id + "/issue", null);
        money("/sales/deliveries/" + id + "/confirm", Map.of("receiverName", "Agent", "lines", List.of(Map.of("loadLineId",
                d.get("lines").get(0).get("id").asString(), "deliveredQty", quantity))));
    }

    String line(String order) {
        return sale(order).get("lines").get(0).get("id").asString();
    }

    String billed(String order) {
        String id = money("/sales/orders/" + order + "/invoices", Map.of("mode", "regular")).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        drainOutboxFully(); // the order knows what is invoiced once the event has reached it
        return id;
    }

    // ------------------------------------------------------------------ reading

    String halfYear() {
        return "from=" + today.minusMonths(6).withDayOfMonth(1) + "&to=" + today;
    }

    JsonNode run(String key, String query) {
        return ok(200, "GET", "/sales/report-center/run/" + key + "?" + query, null);
    }

    static BigDecimal number(JsonNode v) {
        return v == null || !v.isNumber() ? BigDecimal.ZERO : v.decimalValue();
    }

    static BigDecimal total(JsonNode report, String key) {
        return number(report.get("totals").get(key));
    }

    static JsonNode tile(JsonNode report, String key) {
        return report.get("kpis").valueStream().filter(k -> key.equals(k.get("key").asString())).findFirst().map(k -> k.get(
                "value")).orElse(null);
    }

    static JsonNode row(JsonNode report, String key, String value) {
        return report.get("rows").valueStream().filter(r -> value.equals(r.path(key).asString())).findFirst().orElse(null);
    }

    static List<String> columns(JsonNode report) {
        return report.get("columns").valueStream().map(c -> c.get("key").asString()).toList();
    }

    static List<String> notes(JsonNode report) {
        return report.get("notes").valueStream().map(JsonNode::asString).toList();
    }

    /** What {@code partner} owed at the end of {@code day}. */
    BigDecimal owed(String partner, LocalDate day) {
        return total(run("invoice-aging", "partnerId=" + partner + "&asOf=" + day), "total");
    }

    /** Cash collected today, as the presentation, the collection targets and the performance module count it. */
    BigDecimal collected() {
        return ok(200, "GET", "/sales/analytics/presentation?from=" + today + "&to=" + today, null)
                .at("/kpis/collections/current").decimalValue();
    }

    static void money(BigDecimal actual, double expected, String what) {
        assertThat(actual).as(what).isEqualByComparingTo(BigDecimal.valueOf(expected));
    }

    // ------------------------------------------------------------------ money

    @Test
    @DisplayName("paid is what was kept: 1,180 paid and 118 paid back is 1,062 paid, in every invoice report")
    void paidBack() {
        String c = customer();
        String inv = invoice(c, goods, today, 10, 100, true); // 1,000 + 180
        receipt(c, inv, 1180);
        money("/sales/credit-notes/" + credit(c, inv, goods, 1, true) + "/refund", Map.of("paymentMethod", "bank"));

        JsonNode register = run("invoice-register", halfYear() + "&partnerId=" + c);
        money(total(register, "totalAmount"), 1180, "invoiced");
        money(total(register, "amountPaid"), 1062, "paid");
        money(total(register, "credited"), 118, "credited");
        money(total(register, "amountResidual"), 0, "open");
        assertThat(columns(register)).as("nothing was written off").doesNotContain("writtenOff");

        JsonNode billing = run("billing-summary", halfYear() + "&partnerId=" + c);
        money(total(billing, "net"), 1062, "net billed");
        money(total(billing, "paid"), 1062, "paid to date");
        money(total(billing, "collected"), 100, "all of it");

        JsonNode performance = run("collection-performance", halfYear() + "&partnerId=" + c);
        money(total(performance, "due"), 1062, "what was credited is not due");
        money(total(performance, "settled"), 1062, "of which paid");
        money(number(tile(run("customer-history", halfYear() + "&partnerId=" + c), "paid")), 1062, "received less refunds");
    }

    @Test
    @DisplayName("a bad debt written off is no return: net sales and credits stay, and the reports say what was lost")
    void writtenOff() {
        String c = customer();
        String inv = invoice(c, goods, today, 10, 100, true);
        credit(c, inv, goods, 1, true); // 118
        writeOff(inv, 300);

        JsonNode register = run("invoice-register", halfYear() + "&partnerId=" + c);
        assertThat(columns(register)).contains("writtenOff");
        money(total(register, "credited"), 118, "credited");
        money(total(register, "writtenOff"), 300, "written off");
        money(total(register, "amountResidual"), 762, "1,180 − 118 − 300");
        money(total(register, "amountPaid"), 0, "nobody paid");

        JsonNode billing = run("billing-summary", halfYear() + "&partnerId=" + c);
        money(total(billing, "credited"), 118, "credit notes of the summary");
        money(total(billing, "writtenOff"), 300, "written off in the summary");
        money(total(billing, "net"), 1062, "net billed");
        JsonNode notes = run("credit-notes", halfYear() + "&partnerId=" + c);
        money(total(notes, "totalAmount"), 418, "both are credit notes");
        money(number(tile(notes, "value")), 118, "one of them credited the customer");
        money(number(tile(notes, "writtenOff")), 300, "the other wrote off");

        money(total(run("customer-summary", halfYear() + "&partnerId=" + c), "revenue"), 900, "net sales");
        JsonNode returns = run("return-value", halfYear() + "&partnerId=" + c);
        money(total(returns, "credited"), 100, "returned, net of tax");
        money(total(returns, "invoiced"), 1000, "invoiced, net of tax");
        // written off is due and was never paid
        JsonNode performance = run("collection-performance", halfYear() + "&partnerId=" + c);
        money(total(performance, "due"), 1062, "due");
        money(total(performance, "settled"), 0, "paid");
        money(number(run("customer-history", halfYear() + "&partnerId=" + c).get("kpis").valueStream().filter(k -> "outstanding"
                .equals(k.get("key").asString())).findFirst().orElseThrow().get("value")), 762, "outstanding");
    }

    @Test
    @DisplayName("an advance is collected on the day it is received, once: using it brings no money, paying it back takes some")
    void advances() {
        String c = customer();
        String so = order(c, goods, 10); // 1,180
        String mine = "from=" + today + "&to=" + today + "&partnerId=" + c;
        BigDecimal before = collected();
        String used = money("/sales/orders/" + so + "/deposits", Map.of("amount", 354, "paymentMethod", "bank")).get("id")
                .asString();
        money(total(run("collection-summary", mine), "total"), 354, "received in advance");
        money(total(run("collection-summary", mine + "&branchId=" + branch), "total"), 354, "at the branch of the order");
        money(total(run("collection-summary", mine + "&branchId=none"), "total"), 0, "at no other");
        money(collected().subtract(before), 354, "cash collected");
        assertThat(total(run("unallocated-payments", mine), "amount")).as("an advance has its own report")
                .isEqualByComparingTo("0");
        money(total(run("advance-payments", mine + "&branchId=" + branch), "balance"), 354, "still held");

        deliver(so, 10);
        String inv = billed(so);
        if (number(ok(200, "GET", "/invoices/" + inv, null).get("amountResidual")).compareTo(new BigDecimal("826")) != 0) {
            money("/customer-deposits/" + used + "/apply", Map.of("documentId", inv));
        }
        money(total(run("collection-summary", mine), "total"), 354, "no more was received");
        money(collected().subtract(before), 354, "cash collected after using it");
        money(total(run("invoice-register", mine), "amountPaid"), 354, "it paid part of the invoice");
        money(total(run("payment-allocations", mine), "amount"), 354, "and is allocated to it");
        receipt(c, inv, 826);
        money(total(run("collection-summary", mine), "total"), 1180, "all of the order");

        // a second advance, 50 of it paid back
        String left = money("/customer-deposits", Map.of("partnerId", c, "amount", 200, "paymentMethod", "cash")).get("id")
                .asString();
        money("/customer-deposits/" + left + "/refund", Map.of("amount", 50, "paymentMethod", "cash", "reason", "Too much"));
        money(total(run("collection-summary", mine), "total"), 1380, "received");
        money(total(run("refunds", mine), "amount"), 50, "paid back");
        money(collected().subtract(before), 1330, "1,180 + 200 − 50");
        JsonNode balance = run("outstanding-balances", "partnerId=" + c);
        money(total(balance, "invoices"), 0, "no open invoice");
        money(total(balance, "unallocated"), 0, "no open receipt");
        money(total(balance, "deposits"), 150, "advance held");
        money(total(balance, "net"), -150, "we owe the customer");

        List<String> kinds = run("customer-history", mine).get("rows").valueStream().map(r -> r.get("type").asString())
                .toList();
        assertThat(kinds).contains("Deposit", "Deposit refund", "Receipt", "Invoice", "Sales order");
        // the ledger check knows advances and what was paid back of them
        List<String> numbers = jdbc.sql("SELECT number FROM \"CustomerDeposit\" WHERE \"partnerId\" = ?").param(c).query(
                String.class).list();
        assertThat(numbers).hasSize(2);
        assertThat(run("reconciliation-exceptions", "from=" + today + "&to=" + today + "&status=r5d&limit=100000").get("rows")
                .valueStream().map(r -> r.path("number").asString("")).toList()).doesNotContainAnyElementsOf(numbers);
    }

    @Test
    @DisplayName("what was owed on a past day counts an advance used, a taxed down payment and a back-dated credit note once")
    void owedOnAPastDay() throws Exception {
        String c = customer();
        LocalDate sold = today.minusDays(10);
        String inv = invoice(c, goods, sold, 10, 100, true); // 1,180
        String note = ok(200, "POST", "/credit-notes", body("partnerId", c, "issueDate", today.minusDays(5).toString(),
                "reversedDocumentId", inv, "lines", List.of(body("productId", goods, "quantity", 1, "unitPrice", 100, "taxId",
                        vat)))).get("id").asString();
        ok(200, "POST", "/credit-notes/" + note + "/post", null); // applied to the invoice when it is posted
        String deposit = money("/customer-deposits", Map.of("partnerId", c, "amount", 354, "paymentMethod", "bank")).get("id")
                .asString();
        money("/customer-deposits/" + deposit + "/apply", Map.of("documentId", inv));
        String payment = jdbc.sql("SELECT \"paymentId\" FROM \"DepositApplication\" WHERE \"depositId\" = ?").param(deposit)
                .query(String.class).single();
        asOwner("Payment", "UPDATE \"Payment\" SET \"paymentDate\" = \"paymentDate\" - interval '3 days' WHERE id = '" + payment
                + "'");
        money(owed(c, sold.minusDays(1)), 0, "before the invoice");
        money(owed(c, sold), 1180, "the day of the invoice");
        money(owed(c, today.minusDays(6)), 1180, "before the credit note");
        money(owed(c, today.minusDays(5)), 1062, "the day of the credit note, although it was typed today");
        money(owed(c, today.minusDays(4)), 1062, "before the advance was used");
        money(owed(c, today.minusDays(3)), 708, "after: 354 once");
        money(owed(c, today), 708, "today");

        // a down payment invoiced with its tax is taken off the final invoice itself
        ok(200, "PUT", "/sales/settings", Map.of("depositTaxPoint", "receipt"));
        try {
            String d = customer();
            String so = order(d, goods, 10);
            String down = money("/sales/orders/" + so + "/invoices", Map.of("mode", "down_payment", "amount", 354)).get("id")
                    .asString();
            money("/invoices/" + down + "/post", null);
            receipt(d, down, 354);
            deliver(so, 10);
            String rest = billed(so);
            money(new BigDecimal(ok(200, "GET", "/invoices/" + rest, null).get("totalAmount").asString()), 826, "the rest");
            for (String id : List.of(down, rest)) {
                asOwner("Document", "UPDATE \"Document\" SET \"issueDate\" = \"issueDate\" - interval '4 days' WHERE id = '" + id
                        + "'");
            }
            String paid = jdbc.sql("SELECT \"paymentId\" FROM \"PaymentAllocation\" WHERE \"documentId\" = ?").param(down).query(
                    String.class).single();
            asOwner("Payment", "UPDATE \"Payment\" SET \"paymentDate\" = \"paymentDate\" - interval '4 days' WHERE id = '" + paid
                    + "'");
            money(owed(d, today.minusDays(1)), 826, "yesterday");
            money(owed(d, today), 826, "today");
        } finally {
            ok(200, "PUT", "/sales/settings", Map.of("depositTaxPoint", "delivery"));
        }
    }

    // ------------------------------------------------------------------ customers

    @Test
    @DisplayName("a customer who only brought goods back is listed and not counted as buying")
    void onlyReturned() {
        String c = customer();
        String inv = invoice(c, goods, today.minusDays(60), 5, 100, false);
        credit(c, inv, goods, 1, false);
        String recent = "from=" + today.minusDays(10) + "&to=" + today + "&partnerId=" + c;
        JsonNode frequency = run("customer-frequency", recent);
        assertThat(frequency.get("rows").size()).isEqualTo(1);
        money(total(frequency, "revenue"), -100, "net sales");
        money(number(tile(frequency, "customers")), 0, "buying customers");
        money(total(run("customer-acquisition", recent), "customers"), 0, "customers served");
        // of whoever bought before, those who only came back with goods were not kept
        LocalDate from = today.minusDays(40);
        JsonNode retention = run("customer-retention", "from=" + from + "&to=" + today + "&partnerId=" + c);
        assertThat(retention.at("/compared/from").asString()).isLessThanOrEqualTo(today.minusDays(60).toString());
        money(total(retention, "previousCustomers"), 1, "bought before");
        money(total(retention, "retained"), 0, "kept");
        money(total(retention, "lost"), 1, "not returned");
    }

    @Test
    @DisplayName("new customers: no days to a first sale for who never bought; an opening balance is no first purchase")
    void newCustomers() throws Exception {
        partner("Newcomer " + sfx + " a", null);
        String inv = invoice(partner("Newcomer " + sfx + " b", null), goods, today, 1, 100, false);
        asOwner("Document", "UPDATE \"Document\" SET \"sourceKind\" = 'opening_balance' WHERE id = '" + inv + "'");
        String bought = partner("Newcomer " + sfx + " c", null);
        invoice(bought, goods, today, 2, 100, false);
        JsonNode r = run("new-customers", "from=" + today + "&to=" + today + "&search=Newcomer%20" + sfx);
        assertThat(r.get("rows").size()).isEqualTo(3);
        for (JsonNode x : r.get("rows")) {
            boolean buys = x.toString().contains(bought);
            assertThat(x.get("firstInvoice").isNull()).as(x.toString()).isEqualTo(!buys);
            assertThat(x.get("daysToFirst").isNull()).as(x.toString()).isEqualTo(!buys);
        }
        money(number(tile(r, "buying")), 1, "already bought");
    }

    @Test
    @DisplayName("the last purchase of a customer is that in the branches of the filter")
    void lastPurchaseAtTheBranch() {
        String other = branch("Second branch " + sfx);
        String c = customer();
        Map.of(today.minusDays(40), branch, today.minusDays(1), other).forEach((day, at) -> {
            String inv = invoice(c, goods, day, day.equals(today.minusDays(40)) ? 5 : 1, 100, false);
            jdbc.sql("UPDATE \"Document\" SET \"branchId\" = ? WHERE id = ?").params(at, inv).update();
        });
        String period = "from=" + today.minusDays(24) + "&to=" + today + "&partnerId=" + c;
        JsonNode all = run("least-active-customers", period);
        JsonNode here = run("least-active-customers", period + "&branchId=" + branch);
        assertThat(all.at("/rows/0/lastPurchase").asString()).isEqualTo(today.minusDays(1).toString());
        assertThat(here.at("/rows/0/lastPurchase").asString()).isEqualTo(today.minusDays(40).toString());
        assertThat(here.at("/rows/0/daysSince").asInt()).isEqualTo(40);
    }

    @Test
    @DisplayName("documents of one kind for all customers name the customer; a cancelled order is listed and not summed")
    void historyByKind() {
        String c = customer();
        order(c, goods, 2); // 236
        String gone = order(c, goods, 3);
        assertThat(as("POST", "/sales/orders/" + gone + "/cancel", Map.of("reason", "Price")).status()).isLessThan(300);
        JsonNode one = run("customer-history", halfYear() + "&partnerId=" + c + "&status=order");
        assertThat(one.get("rows").size()).isEqualTo(2);
        money(number(tile(one, "ordered")), 236, "ordered");
        assertThat(columns(one)).doesNotContain("customer");
        JsonNode all = run("customer-history", halfYear() + "&status=order&limit=2000");
        assertThat(columns(all)).contains("customer");
        assertThat(all.get("rows").valueStream().map(r -> r.path("customer").asString("")).distinct().count()).isGreaterThan(1);
        assertThat(all.get("rows").valueStream().map(r -> r.get("type").asString()).distinct().toList()).isSubsetOf(
                "Sales order", "Direct sale");
    }

    @Test
    @DisplayName("lifetime value is about one customer: what the walk-in customer bought is not in it")
    void lifetimeValue() {
        String walkIn = jdbc.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" = ? AND code = 'WALKIN'").param(demoOrg)
                .query(String.class).optional().orElseGet(() -> {
                    String id = UUID.randomUUID().toString();
                    jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\")"
                            + " VALUES (?, ?, 'WALKIN', 'Walk-in customer', true, now())").params(id, demoOrg).update();
                    return id;
                });
        String c = customer();
        String p = product("Lifetime " + sfx, "warn");
        invoice(c, p, today, 4, 100, false);
        invoice(walkIn, p, today, 90, 100, false);
        JsonNode k = ok(200, "GET", "/sales/analytics/kpis?" + halfYear() + "&productId=" + p, null);
        money(k.get("revenue").decimalValue(), 9400, "net sales");
        money(k.get("lifetimeValue").decimalValue(), 400, "of the one customer known");
    }

    // ------------------------------------------------------------------ rows and their total

    @Test
    @DisplayName("two days of sales in half a year are two rows that add up to the total and open their sales")
    void daysWithSales() {
        String c = customer();
        LocalDate one = today.minusDays(40);
        LocalDate two = today.minusDays(3);
        invoice(c, goods, one, 3, 100, false);
        invoice(c, goods, two, 2, 100, false);
        String mine = "&partnerId=" + c;
        JsonNode daily = run("daily-sales", halfYear() + mine);
        assertThat(daily.get("rows").valueStream().map(r -> r.get("label").asString()).toList())
                .containsExactly(one.toString(), two.toString());
        money(total(daily, "revenue"), 500, "total");
        money(row(daily, "label", one.toString()).get("revenue").decimalValue(), 300, "the first day");
        money(row(daily, "label", two.toString()).get("revenue").decimalValue(), 200, "the second");
        LocalDate from = today.minusMonths(6).withDayOfMonth(1);
        assertThat(daily.get("chartData").size()).isEqualTo((int) ChronoUnit.DAYS.between(from, today) + 1);
        assertThat(total(daily, "customers")).as("the same customer on both days").isEqualByComparingTo("1");
        assertThat(notes(daily)).contains("Days without activity are not listed.",
                "A customer, invoice or return that is in several rows counts once in the total.");

        JsonNode opens = row(daily, "label", two.toString()).at("/_drill");
        JsonNode sales = run(opens.get("report").asString(), "from=" + opens.at("/params/from").asString() + "&to="
                + opens.at("/params/to").asString() + mine);
        assertThat(sales.get("rows").size()).isEqualTo(1);
        money(total(sales, "revenue"), 200, "the sales of that day");

        String file = new String(downloadBytes("/sales/report-center/export/daily-sales?format=csv&" + halfYear()
                + mine).body(), StandardCharsets.UTF_8);
        assertThat(file.lines().filter(l -> l.matches("\\d{4}-\\d{2}-\\d{2},.*")).toList())
                .as("the file has the same rows").hasSize(2);
        assertThat(file).contains("Days without activity are not listed.");
        // months across: the ones without a sale have no column
        assertThat(columns(run("sales-matrix", halfYear() + mine)).stream().filter(k -> k.startsWith("c_")).toList())
                .isEqualTo(Stream.of(one, two).map(d -> "c_" + d.toString().substring(0, 7)).distinct().toList());
    }

    @Test
    @DisplayName("the total under the slowest products is that of every product sold, however few are listed")
    void slowest() {
        String c = customer();
        invoice(c, product("Slow " + sfx, "warn"), today, 1, 100, false);
        invoice(c, product("Fast " + sfx, "warn"), today, 5, 100, false);
        JsonNode r = run("slow-moving-products", halfYear() + "&partnerId=" + c + "&limit=1");
        assertThat(r.get("rows").size()).isEqualTo(1);
        assertThat(r.at("/rows/0/label").asString()).contains("Slow " + sfx);
        assertThat(r.at("/cut/of").asInt()).isEqualTo(2);
        money(total(r, "revenue"), 600, "100 + 500");
    }

    // ------------------------------------------------------------------ periods

    @Test
    @DisplayName("a month that is not over is compared with the same days of the one before, not with all of it")
    void runningMonth() {
        String c = customer();
        LocalDate first = today.withDayOfMonth(1);
        LocalDate before = first.minusMonths(1);
        invoice(c, goods, before, 1, 100, false);
        invoice(c, goods, first.minusDays(1), 9, 100, false);
        invoice(c, goods, first, 2, 100, false);
        boolean over = today.equals(first.plusMonths(1).minusDays(1));
        // 30 December stands against 1-30 November: the same days are then all of the shorter month before
        boolean allOfBefore = over || today.getDayOfMonth() >= before.lengthOfMonth();
        // 200 against 100 of the same days, or against 1,000 once they reach the last day of the month before
        double growth = allOfBefore ? -80 : 100;
        String mine = halfYear() + "&partnerId=" + c;
        JsonNode monthly = run("monthly-sales", mine);
        JsonNode running = row(monthly, "label", first.toString().substring(0, 7));
        money(running.get("growth").decimalValue(), growth, "growth");
        assertThat(notes(monthly).stream().anyMatch(n -> n.startsWith("The last month is not over"))).isEqualTo(!over);
        JsonNode trend = run("sales-trend", mine);
        JsonNode r = row(trend, "label", first.toString().substring(0, 7));
        money(r.get("mom").decimalValue(), growth, "month on month");
        assertThat(r.get("direction").asString()).isEqualTo(allOfBefore ? "down" : "up");
        assertThat(r.get("movingAverage").isNull()).as("no average over a month that is not over").isEqualTo(!over);
        // the month before the filter is compared with too
        JsonNode one = run("monthly-sales", "from=" + first + "&to=" + today + "&partnerId=" + c);
        money(one.at("/rows/0/growth").decimalValue(), growth, "the same with only this month chosen");
        // a filter that starts within a month has nothing to compare its first part with
        if (today.getDayOfMonth() > 1) {
            JsonNode cut = run("monthly-sales", "from=" + before.plusDays(1) + "&to=" + today + "&partnerId=" + c);
            assertThat(cut.at("/rows/0/growth").isNull()).isTrue();
        }
    }

    @Test
    @DisplayName("a parameter that is no number, or too large, is refused; the older word for the comparison still works")
    void parameters() {
        for (String bad : List.of("abc", "1e9", "9999999999")) {
            Res r = as("GET", "/sales/report-center/run/low-margin-sales?threshold=" + bad, null);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(message(r)).startsWith("threshold must be a number");
        }
        assertThat(as("GET", "/sales/report-center/run/low-margin-sales?threshold=12.5", null).status()).isEqualTo(200);
        String week = "from=" + today.minusDays(6) + "&to=" + today + "&compare=";
        assertThat(run("sales-comparison", week + "previous_period").get("compared")).isEqualTo(run("sales-comparison", week
                + "previous").get("compared"));
    }

    @Test
    @DisplayName("the same days are compared as the month, the quarter, the year or the days they stand for, on every page")
    void whatThePeriodStandsFor() {
        String days = "from=2026-01-01&to=2026-01-20&span=";
        Map<String, List<String>> want = Map.of("month", List.of("2025-12-01", "2025-12-20"), "quarter", List.of("2025-10-01",
                "2025-10-20"), "year", List.of("2025-01-01", "2025-01-20"), "days", List.of("2025-12-12", "2025-12-31"));
        want.forEach((span, before) -> {
            String q = days + span;
            assertThat(span(run("sales-comparison", q).get("compared"), "from", "to")).as("report, " + span).isEqualTo(before);
            assertThat(span(ok(200, "GET", "/sales/report-center/dashboard?" + q, null), "previousFrom", "previousTo"))
                    .as("overview, " + span).isEqualTo(before);
            assertThat(span(ok(200, "GET", "/sales/analytics/kpis?" + q, null).get("compared"), "from", "to"))
                    .as("analytics, " + span).isEqualTo(before);
            JsonNode deck = ok(200, "GET", "/sales/analytics/presentation?" + q, null);
            assertThat(span(deck.get("previousPeriod"), "from", "to")).as("presentation, " + span).isEqualTo(before);
            assertThat(deck.at("/period/span").asString()).isEqualTo(span);
            assertThat(deck.at("/trend/buckets/4/from").asString()).as("the chart steps the same way").isEqualTo(before.getFirst());
        });
        for (String bad : List.of("fortnight", "week")) {
            assertThat(as("GET", "/sales/report-center/run/sales-comparison?" + days + bad, null).status()).as(bad).isEqualTo(400);
        }
    }

    private static List<String> span(JsonNode from, String first, String last) {
        return List.of(from.get(first).asString(), from.get(last).asString());
    }

    // ------------------------------------------------------------------ prices, quantities and cost

    @Test
    @DisplayName("a list price that holds its tax is compared without it: sold at the list price is no variance")
    void listPriceWithTax() {
        String p = product("Taxed list " + sfx, "warn");
        jdbc.sql("UPDATE \"Product\" SET \"salesPrice\" = 118, \"taxInclusive\" = true, \"taxId\" = ? WHERE id = ?").params(vat, p)
                .update();
        invoice(customer(), p, today, 3, 100, true);
        JsonNode r = run("price-variance", "from=" + today + "&to=" + today + "&productId=" + p).get("rows").get(0);
        money(r.get("listPrice").decimalValue(), 100, "list price without tax");
        money(r.get("variance").decimalValue(), 0, "variance");
    }

    @Test
    @DisplayName("slow movers are ranked by product in its base unit, however it was sold")
    void slowMovers() {
        String piece = unit("PC");
        String box = unit("BOX");
        String p = product("Boxed " + sfx, "warn");
        jdbc.sql("UPDATE \"Product\" SET \"uomId\" = ? WHERE id = ?").params(piece, p).update();
        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of(Map.of("uomId", box, "factor", 12, "isPurchase", true,
                "isSales", true))));
        String q = product("Loose " + sfx, "warn");
        String c = customer();
        invoice(c, p, today, 5, 100, false);
        String boxed = ok(200, "POST", "/invoices", body("partnerId", c, "issueDate", today.toString(), "lines", List.of(Map.of(
                "productId", p, "quantity", 1, "unitPrice", 900, "uomId", box)))).get("id").asString();
        ok(200, "POST", "/invoices/" + boxed + "/post", null);
        invoice(c, q, today, 7, 100, false);
        JsonNode r = run("slow-moving-products", "from=" + today + "&to=" + today + "&productId=" + p + "," + q);
        assertThat(r.get("rows").size()).as("one row a product").isEqualTo(2);
        assertThat(r.at("/rows/0/label").asString()).as("7 pieces before 17").contains("Loose");
        money(r.at("/rows/1/baseQty").decimalValue(), 17, "5 pieces and a box of 12");
        assertThat(r.at("/rows/1/unit").asString()).isEqualTo("PC");
    }

    String unit(String code) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, 'unit', 1, 1, 1, now())").params(id, demoOrg,
                        code + "-" + sfx, code).update();
        return id;
    }

    /** Cost of sales of {@code customer}, as the gross-profit report shows it. */
    BigDecimal cost(String customer) {
        return total(run("gp-customer", halfYear() + "&partnerId=" + customer), "cost");
    }

    @Test
    @DisplayName("orders to invoice hold something billable that no posted invoice holds, and the overview counts the same")
    void toInvoice() {
        String c = customer();
        String so = order(c, goods, 10);
        assertThat(run("orders-to-invoice", "partnerId=" + c).get("rows").size()).as("nothing is delivered").isZero();
        deliver(so, 4);
        money(total(run("orders-to-invoice", "partnerId=" + c), "toInvoice"), 472, "4 delivered at 100 and 18 % VAT");

        String p = product("Ahead " + sfx, "warn");
        receive(p, location, 100);
        jdbc.sql("UPDATE \"Product\" SET \"invoicePolicy\" = 'ordered' WHERE id = ?").param(p).update();
        String ahead = order(c, p, 5);
        money(total(run("orders-to-invoice", "partnerId=" + c), "toInvoice"), 1062, "5 ordered of what is billed ahead");
        billed(ahead);
        assertThat(sale(ahead).get("invoiceStatus").asString()).isEqualTo("partial");
        JsonNode list = run("orders-to-invoice", "partnerId=" + c);
        assertThat(list.get("rows").size()).as("invoiced in full, only not delivered").isEqualTo(1);
        assertThat(list.get("rows").get(0).get("_route").asString()).endsWith(so);

        JsonNode now = ok(200, "GET", "/sales/analytics/dashboard?partnerId=" + c, null);
        assertThat(now.get("ordersToInvoice").asInt()).isEqualTo(1);
        money(number(now.get("ordersToInvoiceValue")), 472, "the tile");
        assertThat(now.get("ordersToDeliver").get("count").asInt()).isEqualTo(2);
        assertThat(run("pending-deliveries", "partnerId=" + c).get("rows").size()).isEqualTo(2);

        billed(so);
        assertThat(run("orders-to-invoice", "partnerId=" + c).get("rows").size()).as("6 are still to be delivered").isZero();
    }

    /** The report that a click on {@code row} opens. */
    JsonNode opened(JsonNode row) {
        StringBuilder q = new StringBuilder(halfYear());
        row.get("_drill").get("params").properties().forEach(p -> q.append('&').append(p.getKey()).append('=').append(p.getValue()
                .asString()));
        return run(row.get("_drill").get("report").asString(), q.toString());
    }

    @Test
    @DisplayName("a status opens the orders it counts: a draft that waits for approval is not under Draft as well")
    void ordersBehindAStatus() {
        String c = customer();
        ok(201, "POST", "/sales/orders", orderBody(branch, c, goods, 1));
        String waiting = ok(201, "POST", "/sales/orders", orderBody(branch, c, goods, 2)).get("id").asString();
        inTenant(() -> jdbc.sql("UPDATE \"SalesOrder\" SET \"approvalStatus\" = 'pending' WHERE id = ?").param(waiting)
                .update());
        order(c, goods, 3);
        deliver(order(c, goods, 10), 4);
        String mine = halfYear() + "&partnerId=" + c;
        List<String> seen = new ArrayList<>();
        for (JsonNode r : run("orders-by-status", mine).get("rows")) {
            String status = r.at("/_drill/params/status").asString();
            seen.add(status);
            JsonNode list = run("order-register", mine + "&status=" + status);
            assertThat(list.get("rows").size()).as(status).isEqualTo(r.get("count").asInt()).isEqualTo(1);
            assertThat(total(list, "total")).as(status).isEqualByComparingTo(number(r.get("total")));
        }
        assertThat(seen).containsExactlyInAnyOrder("draft", "pending_approval", "confirmed", "in_fulfilment");
        assertThat(run("order-register", mine + "&status=draft,pending_approval").get("rows").size()).isEqualTo(2);
    }

    @Test
    @DisplayName("a discount opens the lines that add up to it, a conversion rate the quotations it counts")
    void opensWhatItCounts() {
        String c = customer();
        String id = ok(200, "POST", "/invoices", body("partnerId", c, "issueDate", today.toString(), "dueDate", today.toString(),
                "lines", List.of(body("productId", goods, "quantity", 10, "unitPrice", 100, "discountPercent", 10), body(
                        "productId", goods, "quantity", 2, "unitPrice", 100)))).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        for (String by : List.of("discount-by-customer", "discount-by-product", "discount-by-salesperson")) {
            JsonNode row = run(by, halfYear() + "&partnerId=" + c).get("rows").get(0);
            money(number(row.get("discount")), 100, by);
        }
        JsonNode lines = opened(run("discount-by-customer", halfYear() + "&partnerId=" + c).get("rows").get(0));
        assertThat(lines.get("rows").size()).isEqualTo(1);
        money(total(lines, "discount"), 100, "the discounted line");

        for (int i = 0; i < 2; i++) { // the first stays a draft
            String q = ok(201, "POST", "/sales/quotations", Map.of("partnerId", c, "branchId", branch, "lines", List.of(Map.of(
                    "productId", goods, "quantity", 1, "unitPrice", 100)))).get("id").asString();
            if (i == 1) {
                ok(200, "POST", "/sales/quotations/" + q + "/submit", null);
            }
        }
        JsonNode rate = run("quotation-conversion-rate", halfYear() + "&dimension=customer&partnerId=" + c).get("rows").get(0);
        assertThat(rate.get("count").asInt()).isEqualTo(1);
        assertThat(opened(rate).get("rows").size()).isEqualTo(1);
    }

    @Test
    @DisplayName("what was invoiced and never left stock is taken back once, however many credit notes there are")
    void neverDelivered() {
        String p = product("Ordered " + sfx, "warn");
        receive(p, location, 100);
        jdbc.sql("UPDATE \"Product\" SET \"invoicePolicy\" = 'ordered' WHERE id = ?").param(p).update();
        String c = customer();
        String so = order(c, p, 10);
        deliver(so, 6);
        String inv = billed(so);
        money(cost(c), 600, "10 invoiced at 60");
        credit(c, inv, p, 3, true);
        money(cost(c), 420, "3 of the 4 that never left");
        credit(c, inv, p, 3, true);
        money(cost(c), 360, "the last one; the customer kept the other two");
        credit(c, inv, p, 1, true);
        money(cost(c), 360, "none is left: 6 delivered at 60");
    }

    @Test
    @DisplayName("returned goods take their cost back when they are on the shelf again, not when they were thrown away")
    void scrapped() {
        List<BigDecimal> costs = new ArrayList<>();
        List<BigDecimal> commissions = new ArrayList<>();
        for (String disposition : List.of("restock", "scrap")) {
            String c = customer();
            ok(201, "POST", "/sales/commissions/rules", Map.of("name", "Profit " + disposition + " " + sfx, "partnerId", c,
                    "basis", "invoiced", "method", "percent_margin", "rate", 10, "priority", 10));
            String so = order(c, goods, 10);
            deliver(so, 10);
            billed(so);
            String back = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "lines", List.of(Map.of(
                    "orderLineId", line(so), "quantity", 4)))).get("id").asString();
            ok(200, "POST", "/sales/returns/" + back + "/approve", null);
            money("/sales/returns/" + back + "/receive", Map.of());
            String l = ok(200, "GET", "/sales/returns/" + back, null).get("lines").get(0).get("id").asString();
            money("/sales/returns/" + back + "/inspect", Map.of("lines", List.of(Map.of("lineId", l, "disposition",
                    disposition))));
            money("/sales/returns/" + back + "/close", Map.of("outcome", "credit_note"));
            money(total(run("customer-summary", halfYear() + "&partnerId=" + c), "revenue"), 600, "net sales, " + disposition);
            costs.add(cost(c));
            commissions.add(ok(200, "GET", "/sales/commissions/preview", null).get("lines").valueStream().filter(l2 -> c.equals(
                    l2.path("partnerId").asString())).map(l2 -> number(l2.get("amount"))).reduce(BigDecimal.ZERO,
                            BigDecimal::add));
        }
        money(costs.get(0), 360, "4 of 10 are back");
        money(costs.get(1), 600, "all 10 are gone");
        money(commissions.get(0), 24, "commission of 10 % on 600 less 360");
        money(commissions.get(1), 0, "commission of 10 % on 600 less 600");
    }
}
