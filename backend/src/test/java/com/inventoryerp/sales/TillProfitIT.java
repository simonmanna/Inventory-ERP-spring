package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.time.LocalDate;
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
 * Profit and loss of the tills ({@code GET /pos/reports/profit-loss}): its sales are those of the Daily Sales report, an
 * item earns what it earns in the sales reports, its expenses are those of the ledger, and nobody sees what goods cost or
 * what the company spent without the right to.
 */
class TillProfitIT extends SaleTestBase {

    static final String PIN = "4826";

    final LocalDate to = demoToday();
    final LocalDate from = demoSalesFrom().minusDays(1);
    final List<String> registers = new ArrayList<>();
    String warehouse;
    String session;

    @BeforeAll
    void till() {
        warehouse = pinPosWarehouse();
        session = openAdminShift("PL-" + sfx, registers);
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "any")));
    }

    @AfterAll
    void close() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "store_credit")));
        forceCloseSessions(registers);
    }

    static String path(LocalDate from, LocalDate to, String more) {
        return "/pos/reports/profit-loss?fromDate=" + from + "&toDate=" + to + more;
    }

    JsonNode report() {
        return ok(200, "GET", path(from, to, ""), null);
    }

    static BigDecimal n(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asString());
    }

    static JsonNode item(JsonNode report, String id) {
        return report.get("items").valueStream().filter(i -> id.equals(i.path("itemId").asString(""))).findFirst()
                .orElseThrow();
    }

    /** A product with 100 in stock at 60, sold at 100 without tax. */
    String stocked(String name) {
        String id = product(name + " " + sfx, "warn");
        receive(id, warehouse, 100);
        return id;
    }

    String sell(String product, int quantity, int discountPercent) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("productId", product, "description", "Item", "quantity",
                quantity, "unitPrice", 100));
        if (discountPercent > 0) {
            line.put("discountPercent", discountPercent);
            line.put("discountReason", "Loyal customer");
        }
        return money("/pos/checkout", Map.of("cashSessionId", session, "lines", List.of(line), "tenders", List.of(Map.of(
                "method", "cash", "amount", quantity * (100 - discountPercent))))).get("invoiceId").asString();
    }

    void refund(String sale, int quantity, String disposition) {
        String line = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ?").param(sale).query(String.class)
                .single();
        money("/pos/invoices/" + sale + "/refund", Map.of("reason", "Returned", "overrideById", adminId, "overridePin", PIN,
                "stockDisposition", disposition, "cashSessionId", session, "lines", List.of(Map.of("lineId", line,
                        "quantity", quantity))));
    }

    static void figures(JsonNode row, String... fieldsAndValues) {
        for (int i = 0; i < fieldsAndValues.length; i += 2) {
            assertThat(n(row, fieldsAndValues[i])).as(fieldsAndValues[i] + " in " + row)
                    .isEqualByComparingTo(fieldsAndValues[i + 1]);
        }
    }

    /** The difference {@code after − before} of a total. */
    static BigDecimal rise(JsonNode before, JsonNode after, String field) {
        return n(after.get("totals"), field).subtract(n(before.get("totals"), field));
    }

    @Test
    @DisplayName("an item earns its net sales less what the goods cost; only goods back on the shelf take their cost back")
    void profitOfAnItem() {
        JsonNode before = report();
        String shelf = stocked("PL shelf");
        refund(sell(shelf, 4, 0), 1, "restock");
        String bin = stocked("PL bin");
        refund(sell(bin, 4, 0), 1, "waste");
        String cheap = stocked("PL cheap");
        sell(cheap, 5, 10);
        String unknown = stocked("PL unknown");
        sell(unknown, 3, 0);
        money("/pos/returns/no-receipt", Map.of("cashSessionId", session, "reason", "No receipt", "lines", List.of(Map.of(
                "productId", unknown, "quantity", 1, "unitPrice", 100)), "refundTo", "cash", "stockDisposition", "restock",
                "overrideById", adminId, "overridePin", PIN));

        JsonNode r = report();
        figures(item(r, shelf), "grossSales", "400", "returns", "100", "netSales", "300", "costOfSales", "180",
                "grossProfit", "120", "marginPercent", "40", "quantity", "3", "sales", "1", "estimatedLines", "0");
        figures(item(r, bin), "netSales", "300", "costOfSales", "240", "grossProfit", "60");
        figures(item(r, cheap), "grossSales", "500", "discounts", "50", "returns", "0", "netSales", "450", "costOfSales",
                "300", "grossProfit", "150");
        figures(item(r, unknown), "netSales", "200", "costOfSales", "120", "grossProfit", "80");
        assertThat(item(r, shelf).get("name").asString()).contains("PL shelf");

        assertThat(rise(before, r, "netSales")).isEqualByComparingTo("1250");
        assertThat(rise(before, r, "costOfSales")).isEqualByComparingTo("840");
        assertThat(rise(before, r, "grossProfit")).isEqualByComparingTo("410");
        assertThat(rise(before, r, "sales")).isEqualByComparingTo("4");

        // the same item in the sales reports, which have their own days: both take in all of today
        JsonNode sales = ok(200, "GET", "/sales/report-center/run/gp-product?from=" + from + "&to=" + to + "&productId="
                + shelf, null).get("totals");
        assertThat(sales.get("cost").decimalValue()).isEqualByComparingTo(n(item(r, shelf), "costOfSales"));
        assertThat(sales.get("revenue").decimalValue()).isEqualByComparingTo(n(item(r, shelf), "netSales"));
    }

    /**
     * What Daily Sales takes off for the refunds of the period, less what the statement takes off. Daily Sales takes the
     * money handed out, with its rounding, and does not convert the refund of a bill in another currency; the statement
     * takes the goods at their price, in the company's currency. Other suites leave both kinds in the shared company.
     */
    private BigDecimal refundsCountedOtherwise() {
        String today = " AND (%1$s.\"createdAt\" AT TIME ZONE 'UTC' AT TIME ZONE o.timezone - interval '6 hours')::date"
                + " BETWEEN ? AND ?";
        BigDecimal bills = jdbc.sql("SELECT COALESCE(sum(r.amount - s.tax - s.net * v.\"exchangeRate\"), 0) FROM \"PosRefund\" r"
                + " JOIN \"Organization\" o ON o.id = r.\"organizationId\" JOIN \"Invoice\" v ON v.id = r.\"invoiceId\""
                + " CROSS JOIN LATERAL (SELECT COALESCE(sum((e ->> 'taxAmount')::numeric), 0) AS tax,"
                + " COALESCE(sum((e ->> 'subtotal')::numeric) FILTER (WHERE i.id IS NOT NULL AND (c.id IS NULL OR"
                + " c.classification = 'revenue')), 0) AS net FROM jsonb_array_elements(r.items::jsonb) e"
                + " LEFT JOIN \"InvoiceItem\" i ON i.id = e ->> 'lineId' LEFT JOIN \"Account\" a ON a.id = i.\"accountId\""
                + " LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\") s WHERE r.\"organizationId\" = ? AND r.items IS"
                + " NOT NULL" + today.formatted("r")).params(demoOrg, from, to).query(BigDecimal.class).single();
        BigDecimal noReceipt = jdbc.sql("SELECT COALESCE(sum(r.amount - r.subtotal - r.\"taxAmount\"), 0) FROM"
                + " \"PosNoReceiptReturn\" r JOIN \"Organization\" o ON o.id = r.\"organizationId\" WHERE r.\"organizationId\""
                + " = ?" + today.formatted("r")).params(demoOrg, from, to).query(BigDecimal.class).single();
        return bills.add(noReceipt);
    }

    @Test
    @DisplayName("the statement adds up: by period, by category and by item, and with the Daily Sales report")
    void addsUp() {
        sell(stocked("PL sum"), 2, 0);
        for (String by : List.of("day", "week", "month")) {
            JsonNode r = ok(200, "GET", path(from, to, "&groupBy=" + by), null);
            JsonNode t = r.get("totals");
            assertThat(n(t, "grossSales").subtract(n(t, "discounts")).subtract(n(t, "returns")))
                    .isEqualByComparingTo(n(t, "netSales"));
            assertThat(n(t, "netSales").subtract(n(t, "costOfSales"))).isEqualByComparingTo(n(t, "grossProfit"));
            assertThat(n(t, "grossProfit").subtract(n(t, "expenses"))).isEqualByComparingTo(n(t, "netProfit"));
            for (String field : List.of("netSales", "costOfSales", "grossProfit", "expenses", "netProfit")) {
                assertThat(r.get("periods").valueStream().map(p -> n(p, field)).reduce(BigDecimal.ZERO, BigDecimal::add))
                        .as(field + " by " + by).isCloseTo(n(t, field), org.assertj.core.data.Offset.offset(
                                new BigDecimal("0.05")));
            }
            for (String table : List.of("categories", "items")) {
                assertThat(r.get(table).valueStream().map(p -> n(p, "grossProfit")).reduce(BigDecimal.ZERO, BigDecimal::add))
                        .as(table).isCloseTo(n(t, "grossProfit"), org.assertj.core.data.Offset.offset(new BigDecimal("1")));
            }
        }
        // cash rounding is part of the revenue there and an expense of the ledger here
        JsonNode daily = ok(200, "GET", "/pos/reports/sales-summary?fromDate=" + from + "&toDate=" + to + "&groupBy=day",
                null).get("totals");
        BigDecimal rounding = jdbc.sql("SELECT COALESCE(sum(i.subtotal), 0) FROM \"InvoiceItem\" i JOIN \"Invoice\" v ON"
                + " v.id = i.\"invoiceId\" JOIN \"Account\" a ON a.id = i.\"accountId\" JOIN \"AccountCategory\" c ON c.id ="
                + " a.\"categoryId\" WHERE v.\"organizationId\" = ? AND v.\"orderId\" IS NOT NULL AND v.\"businessDate\""
                + " BETWEEN ? AND ? AND c.classification <> 'revenue' AND v.status IN ('posted', 'paid', 'refunded')")
                .params(demoOrg, from, to).query(BigDecimal.class).single();
        assertThat(n(daily, "revenue").subtract(rounding).add(refundsCountedOtherwise()))
                // both reports round to the cent, the rounding lines of the bills have five decimals
                .isCloseTo(n(report().get("totals"), "netSales"), org.assertj.core.data.Offset.offset(
                        new BigDecimal("0.01")));
        assertThat(daily.get("orders").asLong()).isEqualTo(report().at("/totals/sales").asLong());
    }

    /** The id of {@code sale}, billed with this price list (null: with none). */
    String with(String priceList, String sale) {
        jdbc.sql("UPDATE \"Invoice\" SET \"pricelistId\" = ? WHERE id = ?").params(priceList, sale).update();
        return sale;
    }

    /** A figure of the sales with one price list (null: with none); 0 when there are none. */
    static BigDecimal of(JsonNode report, String priceList, String field) {
        return report.get("priceLists").valueStream().filter(l -> priceList == null ? l.get("pricelistId").isNull()
                : priceList.equals(l.get("pricelistId").asString(""))).findFirst().map(l -> n(l, field))
                .orElse(BigDecimal.ZERO);
    }

    @Test
    @DisplayName("the same per price list: a refund belongs to the list of its sale, what has no list is in a row of"
            + " its own, and the lists add up to the total")
    void perPriceList() {
        String product = stocked("PL lists");
        List<String> lists = new ArrayList<>();
        for (String name : List.of("Trade ", "Staff ")) {
            lists.add(ok(201, "POST", "/sales/pricelists", Map.of("code", name.trim() + sfx, "name", name + sfx))
                    .get("id").asString());
        }
        String trade = lists.get(0);
        String staff = lists.get(1);
        JsonNode before = report();
        refund(with(trade, sell(product, 4, 0)), 1, "restock");
        with(trade, sell(product, 2, 10));
        with(staff, sell(product, 1, 0));
        lists.forEach(l -> ok(200, "DELETE", "/sales/pricelists/" + l, null));
        with(null, sell(product, 3, 0));
        money("/pos/returns/no-receipt", Map.of("cashSessionId", session, "reason", "No receipt", "lines",
                List.of(Map.of("productId", product, "quantity", 1, "unitPrice", 100)), "refundTo", "cash",
                "stockDisposition", "restock", "overrideById", adminId, "overridePin", PIN));

        JsonNode r = report();
        JsonNode row = r.get("priceLists").valueStream().filter(l -> trade.equals(l.get("pricelistId").asString("")))
                .findFirst().orElseThrow();
        assertThat(row.get("name").asString()).as("also of a list that is no more").isEqualTo("Trade " + sfx);
        figures(row, "grossSales", "600", "discounts", "20", "returns", "100", "netSales", "480", "costOfSales", "300",
                "grossProfit", "180", "marginPercent", "37.5", "sales", "2");
        assertThat(of(r, staff, "grossProfit")).isEqualByComparingTo("40");
        assertThat(of(r, null, "netSales").subtract(of(before, null, "netSales"))).as("3 sold, 1 brought back without a"
                + " receipt").isEqualByComparingTo("200");
        assertThat(of(r, null, "costOfSales").subtract(of(before, null, "costOfSales"))).isEqualByComparingTo("120");
        for (String field : List.of("grossSales", "discounts", "returns", "netSales", "costOfSales", "grossProfit",
                "sales")) {
            assertThat(r.get("priceLists").valueStream().map(l -> n(l, field)).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as(field).isCloseTo(n(r.get("totals"), field), org.assertj.core.data.Offset.offset(
                            new BigDecimal("0.2")));
        }
    }

    @Test
    @DisplayName("a sale after midnight belongs to the evening it was made on")
    void tradingDay() {
        LocalDate evening = LocalDate.of(2024, 3, 9);
        BigDecimal before = netSales(evening);
        BigDecimal next = netSales(evening.plusDays(1));
        String s = sell(stocked("PL night"), 1, 0);
        // 01:30 in the night to the 10th, in the zone of the company
        jdbc.sql("UPDATE \"Invoice\" SET \"issueDate\" = '2024-03-09 22:30:00', \"businessDate\" = ? WHERE id = ?")
                .params(evening, s).update();
        assertThat(netSales(evening).subtract(before)).isEqualByComparingTo("100");
        assertThat(netSales(evening.plusDays(1))).isEqualByComparingTo(next);
        JsonNode previous = ok(200, "GET", path(evening.plusDays(1), evening.plusDays(1), ""), null).get("previous");
        assertThat(previous.get("fromDate").asString()).isEqualTo(evening.toString());
        assertThat(n(previous.get("totals"), "netSales")).as("the day before").isEqualByComparingTo(netSales(evening));
    }

    BigDecimal netSales(LocalDate day) {
        return n(ok(200, "GET", path(day, day, ""), null).get("totals"), "netSales");
    }

    @Test
    @DisplayName("expenses are those of the ledger; stock taken over is named and is no profit")
    void expensesOfTheLedger() {
        receive(stocked("PL ledger"), warehouse, 5);
        JsonNode before = report();
        Res made = call("POST", "/expenses", Map.of("title", "Rent " + sfx, "amount", 777, "expenseDate",
                to.toString(), "paymentType", "CREDIT", "supplierId", partner("Landlord " + sfx, null)), key(adminToken));
        assertThat(made.status()).as(made.raw().body()).isLessThan(300);
        drainOutboxFully();
        JsonNode r = report();
        assertThat(rise(before, r, "expenses")).isEqualByComparingTo("777");
        assertThat(rise(before, r, "netProfit")).isEqualByComparingTo("-777");
        assertThat(rise(before, r, "grossProfit")).isEqualByComparingTo("0");

        JsonNode books = ok(200, "GET", "/reports/accounting/profit-and-loss?from=" + from + "&to=" + to, null);
        JsonNode e = r.get("expenses");
        assertThat(n(e, "total")).isEqualByComparingTo(n(books, "expense").add(n(books, "otherExpense"))
                .setScale(2, java.math.RoundingMode.HALF_UP));
        assertThat(n(e, "otherIncomeTotal").add(n(e, "stockGains"))).isCloseTo(n(books, "otherIncome"),
                org.assertj.core.data.Offset.offset(new BigDecimal("0.02")));
        assertThat(n(e, "total").subtract(n(e, "otherIncomeTotal"))).isEqualByComparingTo(n(r.get("totals"), "expenses"));
    }

    @Test
    @DisplayName("costs need the right to see them, expenses the right to read the accounts")
    void rights() {
        String p = path(from, to, "");
        assertThat(call("GET", p, null, (String) null).status()).isEqualTo(401);
        assertThat(call("GET", p, null, tokenHolding(Permissions.POS__REPORTS)).status()).isEqualTo(403);
        assertThat(call("GET", p, null, tokenHolding(Permissions.SALES__COST_READ)).status()).isEqualTo(403);
        Res shop = call("GET", p, null, tokenHolding(Permissions.POS__REPORTS, Permissions.SALES__COST_READ));
        assertThat(shop.status()).as(shop.raw().body()).isEqualTo(200);
        assertThat(shop.body().get("expenses").isNull()).isTrue();
        for (JsonNode row : List.of(shop.body().get("totals"), shop.body().get("previous").get("totals"),
                shop.body().get("periods").get(0))) {
            assertThat(row.has("grossProfit")).isTrue();
            assertThat(row.path("expenses").asString("")).as(row.toString()).isEmpty();
            assertThat(row.path("netProfit").asString("")).as(row.toString()).isEmpty();
        }

        Res other = call("GET", p, null, otherToken);
        if (other.status() == 200) {
            assertThat(other.body().at("/totals/netSales").asString()).as("nothing of another company").isEqualTo("0.00");
        } else {
            assertThat(other.status()).isEqualTo(403);
        }
    }

    @Test
    @DisplayName("a period that cannot be answered is refused with a reason")
    void badPeriods() {
        assertThat(call("GET", "/pos/reports/profit-loss", null, adminToken).status()).isEqualTo(400);
        assertThat(call("GET", path(to, to.minusDays(1), ""), null, adminToken).status()).isEqualTo(400);
        assertThat(call("GET", path(to.minusDays(366), to, ""), null, adminToken).status()).isEqualTo(400);
        assertThat(call("GET", path(to, to, "&groupBy=" + UUID.randomUUID()), null, adminToken).status()).isEqualTo(400);
        assertThat(call("GET", path(to.minusDays(365), to, "&groupBy=month"), null, adminToken).status()).isEqualTo(200);
    }
}
