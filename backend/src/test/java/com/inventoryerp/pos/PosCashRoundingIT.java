package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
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
 * Cash rounded to 100 (docs/spec/pos-retail.md "Cash rounding"): only what is paid in cash is rounded, in and out, the
 * difference is in the ledger, and a sale taken back whole gives back exactly what was paid. DEMO's currency is UGX.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosCashRoundingIT extends ApiTestSupport {

    static final String PIN = "4321";

    final List<String> registers = new ArrayList<>();
    String sfx;
    String oddId;
    String evenId;
    String walletId;
    String customerId;
    String sessionId;
    String adminId;
    /** Fixed once, so that before and after are read over the same days. */
    final LocalDate salesFrom = demoSalesFrom();
    BigDecimal varianceBefore;
    BigDecimal gapBefore;

    Res keyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(int status, String path, Object body) {
        Res r = keyed("POST", path, body);
        assertThat(r.status()).as(path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        oddId = product("Odd", 2833);
        evenId = product("Even", 10000);
        walletId = ok(201, "POST", "/accounts", Map.of("code", "CR-MOMO-" + sfx, "name", "Wallet " + sfx, "categoryId",
                jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = 'mobile_money'").query(String.class).single()))
                .get("id").asString();
        customerId = ok(201, "POST", "/partners", Map.of("name", "On account " + sfx, "isCustomer", true)).get("id")
                .asString();
        ok(200, "PUT", "/credit-control/customers/" + customerId + "/policy", Map.of("creditLimit", 1000000, "reason",
                "Regular customer"));
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        sessionId = openAdminShift("CR-" + sfx, registers);
        varianceBefore = variance();
        gapBefore = summaryGap();
        round(100);
    }

    @AfterAll
    void restore() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding", Map.of("increment", 0),
                "noReceiptReturns", "store_credit")));
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    void round(int increment) {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding", Map.of("increment", increment, "mode",
                "nearest", "appliesTo", "cash"))));
    }

    String product(String name, int price) {
        return ok(201, "POST", "/products", Map.of("code", "CR-" + name + "-" + sfx, "name", name + " " + sfx,
                "productType", "service", "salesPrice", price)).get("id").asString();
    }

    static Map<String, Object> line(String productId, int qty, int price) {
        return new LinkedHashMap<>(Map.of("productId", productId, "description", "Item " + price, "quantity", qty,
                "unitPrice", price));
    }

    Map<String, Object> cash(int amount) {
        return Map.of("method", "cash", "amount", amount);
    }

    Map<String, Object> wallet(int amount) {
        return Map.of("method", "mobile_money", "amount", amount, "accountId", walletId, "reference", "T-"
                + UUID.randomUUID());
    }

    @SafeVarargs
    final Map<String, Object> sale(List<Map<String, Object>> lines, Map<String, Object>... tenders) {
        return new LinkedHashMap<>(Map.of("cashSessionId", sessionId, "lines", lines, "tenders", List.of(tenders)));
    }

    String sold(Map<String, Object> body) {
        return money(200, "/pos/checkout", body).get("invoiceId").asString();
    }

    BigDecimal total(String invoiceId) {
        return jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(invoiceId).query(BigDecimal.class)
                .single();
    }

    /** What the bill was rounded by; null without a rounding line. */
    BigDecimal roundingLine(String invoiceId) {
        return jdbc.sql("SELECT subtotal FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"lineKind\" = 'rounding'")
                .param(invoiceId).query(BigDecimal.class).optional().orElse(null);
    }

    /** What a journal entry put on the account "Rounding Differences" (credit less debit), in a balanced entry. */
    BigDecimal posted(String journalEntryId) {
        Map<String, Object> sums = jdbc.sql("SELECT sum(l.debit) AS d, sum(l.credit) AS c, coalesce(sum(l.credit - l.debit)"
                + " FILTER (WHERE a.code = 'ROUNDING'), 0) AS r FROM \"JournalLine\" l JOIN \"Account\" a ON a.id ="
                + " l.\"accountId\" WHERE l.\"journalEntryId\" = ?").param(journalEntryId).query().singleRow();
        assertThat((BigDecimal) sums.get("d")).isEqualByComparingTo((BigDecimal) sums.get("c"));
        return (BigDecimal) sums.get("r");
    }

    BigDecimal postedForSale(String invoiceId) {
        return posted(jdbc.sql("SELECT \"journalEntryId\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(String.class).single());
    }

    BigDecimal paid(String invoiceId, String method) {
        return jdbc.sql("SELECT coalesce(sum(a.amount), 0) FROM \"PaymentAllocation\" a JOIN \"Payment\" p ON p.id ="
                + " a.\"paymentId\" WHERE a.\"invoiceId\" = ? AND p.\"paymentMethod\"::text = ? AND p.direction::text ="
                + " 'inbound'").params(invoiceId, method).query(BigDecimal.class).single();
    }

    /** What went back by a method on a refund. */
    BigDecimal back(String refundId, String method) {
        return jdbc.sql("SELECT coalesce(sum(p.amount), 0) FROM \"PosRefund\" r, jsonb_array_elements(r.payments::jsonb) e"
                + " JOIN \"Payment\" p ON p.id = e->>'paymentId' WHERE r.id = ? AND p.\"paymentMethod\"::text = ?")
                .params(refundId, method).query(BigDecimal.class).single();
    }

    /** The lines of the goods, by their product, as the return screen lists them. */
    String lineOf(String invoiceId, String productId) {
        for (JsonNode l : ok(200, "GET", "/returns/invoices/" + invoiceId, null).get("lines")) {
            if (productId.equals(l.path("productId").asString(null))) {
                assertThat(l.has("lineKind")).isFalse();
                return l.get("id").asString();
            }
        }
        throw new AssertionError("not on the bill: " + productId);
    }

    JsonNode refund(String invoiceId, Object... productAndQty) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < productAndQty.length; i += 2) {
            lines.add(Map.of("lineId", lineOf(invoiceId, (String) productAndQty[i]), "quantity", productAndQty[i + 1]));
        }
        return money(200, "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Returned", "overrideById", adminId,
                "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId, "lines", lines));
    }

    static BigDecimal amount(JsonNode refund) {
        return new BigDecimal(refund.get("amount").asString());
    }

    BigDecimal postedForRefund(JsonNode refund) {
        return posted(jdbc.sql("SELECT \"journalEntryId\" FROM \"PosRefund\" WHERE id = ?")
                .param(refund.get("refundId").asString()).query(String.class).single());
    }

    /** What the till sold and what the ledger booked for it differ by, today. */
    BigDecimal variance() {
        return new BigDecimal(ok(200, "GET", "/reports/accounting/pos-gl-reconciliation?from=" + salesFrom + "&to="
                + demoToday(), null).get("variance").get("revenue").asString());
    }

    /** By what net sales are more than revenue and tax in the summary of the day. */
    BigDecimal summaryGap() {
        JsonNode t = ok(200, "GET", "/pos/reports/sales-summary?groupBy=day&fromDate=" + salesFrom + "&toDate="
                + demoToday(), null).get("totals");
        return new BigDecimal(t.get("netSales").asString()).subtract(new BigDecimal(t.get("revenue").asString()))
                .subtract(new BigDecimal(t.get("taxes").asString()));
    }

    BigDecimal figure(String name) {
        return new BigDecimal(ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + sessionId, null).get("totals")
                .path(name).asString("0"));
    }

    @Test
    @Order(1)
    @DisplayName("a bill of 2,833: 2,800 in cash with 33 on the rounding account; to the shilling by mobile money and on account")
    void onlyCashIsRounded() {
        List<Map<String, Object>> lines = List.of(line(oddId, 1, 2833));
        JsonNode rounding = ok(201, "POST", "/pos/orders/quote", Map.of("lines", lines)).get("rounding");
        assertThat(rounding.get("total").decimalValue()).isEqualByComparingTo("2833");
        assertThat(rounding.get("cashTotal").decimalValue()).isEqualByComparingTo("2800");
        assertThat(rounding.get("increment").asInt()).isEqualTo(100);
        assertThat(rounding.get("mode").asString()).isEqualTo("nearest");

        BigDecimal drawer = figure("expectedCash");
        assertThat(keyed("POST", "/pos/checkout", sale(lines, cash(2833))).status()).isEqualTo(400);
        String inCash = sold(sale(lines, cash(2800)));
        assertThat(total(inCash)).isEqualByComparingTo("2800");
        assertThat(roundingLine(inCash)).isEqualByComparingTo("-33");
        assertThat(postedForSale(inCash)).isEqualByComparingTo("-33");
        assertThat(figure("expectedCash").subtract(drawer)).isEqualByComparingTo("2800");

        String byWallet = sold(sale(lines, wallet(2833)));
        assertThat(total(byWallet)).isEqualByComparingTo("2833");
        assertThat(roundingLine(byWallet)).isNull();
        assertThat(postedForSale(byWallet)).isEqualByComparingTo("0");

        Map<String, Object> account = sale(lines);
        account.remove("tenders");
        account.put("settleMode", "credit");
        account.put("partnerId", customerId);
        String onAccount = sold(account);
        assertThat(total(onAccount)).isEqualByComparingTo("2833");
        assertThat(roundingLine(onAccount)).isNull();
    }

    @Test
    @Order(2)
    @DisplayName("12,833 paid 5,025 by mobile money: that amount stays, and the 7,808 that complete it are 7,800 in cash")
    void onlyTheCashPartIsRounded() {
        List<Map<String, Object>> lines = List.of(line(oddId, 1, 2833), line(evenId, 1, 10000));
        for (int wrong : new int[] {7808, 7775}) { // the exact rest, and the rest of a bill rounded as a whole
            Res refused = keyed("POST", "/pos/checkout", sale(lines, wallet(5025), cash(wrong)));
            assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        }
        Map<String, Object> body = sale(lines, wallet(5025), cash(7800));
        body.put("expectedTotal", 12833); // what the quote said
        String checkout = sold(body);

        JsonNode saved = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", lines));
        String settled = money(200, "/pos/orders/" + saved.get("id").asString() + "/settle", Map.of("cashSessionId",
                sessionId, "tenders", List.of(cash(7800), wallet(5025)))).get("invoiceId").asString();
        for (String id : List.of(checkout, settled)) {
            assertThat(total(id)).isEqualByComparingTo("12825");
            assertThat(roundingLine(id)).isEqualByComparingTo("-8");
            assertThat(postedForSale(id)).isEqualByComparingTo("-8");
            assertThat(paid(id, "mobile_money")).isEqualByComparingTo("5025");
            assertThat(paid(id, "cash")).isEqualByComparingTo("7800");
        }
        // cash that is round already needs no rounding, whatever the other part is
        String round = sold(sale(lines, wallet(5033), cash(7800)));
        assertThat(total(round)).isEqualByComparingTo("12833");
        assertThat(roundingLine(round)).isNull();
    }

    @Test
    @Order(3)
    @DisplayName("goods brought back one by one are paid in round cash, and the last one takes exactly what is left")
    void refundsOneByOne() {
        Map<String, Object> body = sale(List.of(line(evenId, 3, 10000)), cash(29000));
        body.putAll(Map.of("transactionDiscountType", "fixed_amount", "transactionDiscountAmount", 1000, "discountReason",
                "Loyal customer", "overrideById", adminId, "overridePin", PIN));
        String invoiceId = sold(body); // each is worth 9,666.67
        BigDecimal drawer = figure("expectedCash");
        BigDecimal posted = BigDecimal.ZERO;
        for (String expected : List.of("9700", "9700", "9600")) {
            JsonNode refund = refund(invoiceId, evenId, 1);
            assertThat(amount(refund)).isEqualByComparingTo(expected);
            assertThat(back(refund.get("refundId").asString(), "cash")).isEqualByComparingTo(expected);
            posted = posted.add(postedForRefund(refund));
        }
        assertThat(posted.abs()).as("what the first two were rounded by comes back with the last")
                .isLessThan(new BigDecimal("0.00001"));
        assertThat(drawer.subtract(figure("expectedCash"))).isEqualByComparingTo("29000");
        assertThat(jdbc.sql("SELECT status::text FROM \"Invoice\" WHERE id = ? AND \"amountRefunded\" = \"totalAmount\"")
                .param(invoiceId).query(String.class).single()).isEqualTo("refunded");
    }

    @Test
    @Order(4)
    @DisplayName("a rounded bill comes back whole when every item is named: the rounding is no item, and goes with the last")
    void everythingBack() {
        List<Map<String, Object>> lines = List.of(line(oddId, 1, 2833), line(evenId, 1, 10000));
        String atOnce = sold(sale(lines, cash(12800)));
        JsonNode listed = ok(200, "GET", "/returns/invoices/" + atOnce, null).get("lines");
        assertThat(listed).hasSize(3);
        assertThat(listed.get(2).get("lineKind").asString()).isEqualTo("rounding");
        JsonNode whole = refund(atOnce, oddId, 1, evenId, 1);
        assertThat(amount(whole)).isEqualByComparingTo("12800");
        assertThat(whole.get("status").asString()).isEqualTo("refunded");
        assertThat(postedForRefund(whole)).as("the 33 given away at the sale").isEqualByComparingTo("33");

        String inTwo = sold(sale(lines, cash(12800)));
        assertThat(amount(refund(inTwo, oddId, 1))).isEqualByComparingTo("2800");
        JsonNode rest = refund(inTwo, evenId, 1);
        assertThat(amount(rest)).isEqualByComparingTo("10000");
        assertThat(rest.get("status").asString()).isEqualTo("refunded");
    }

    @Test
    @Order(5)
    @DisplayName("a refund over two payments rounds the cash of it only; mobile money goes back to the shilling")
    void refundOverTwoPayments() {
        String mixed = sold(sale(List.of(line(oddId, 1, 2833), line(evenId, 1, 10000)), wallet(5025), cash(7800)));
        JsonNode first = refund(mixed, oddId, 1); // 2,833: 1,110 by mobile money, 1,723 in cash
        assertThat(back(first.get("refundId").asString(), "mobile_money")).isEqualByComparingTo("1110");
        assertThat(back(first.get("refundId").asString(), "cash")).isEqualByComparingTo("1700");
        assertThat(amount(first)).isEqualByComparingTo("2810");
        JsonNode rest = refund(mixed, evenId, 1);
        assertThat(back(rest.get("refundId").asString(), "mobile_money")).isEqualByComparingTo("3915");
        assertThat(back(rest.get("refundId").asString(), "cash")).isEqualByComparingTo("6100");
        assertThat(rest.get("status").asString()).isEqualTo("refunded");

        String byWallet = sold(sale(List.of(line(oddId, 2, 2833)), wallet(5666)));
        assertThat(amount(refund(byWallet, oddId, 1))).isEqualByComparingTo("2833");
    }

    @Test
    @Order(6)
    @DisplayName("goods without a receipt are paid back in round cash too, and the clearing account is empty again")
    void noReceiptReturn() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "any")));
        BigDecimal drawer = figure("expectedCash");
        JsonNode back = money(200, "/pos/returns/no-receipt", Map.of("cashSessionId", sessionId, "reason", "No receipt",
                "lines", List.of(Map.of("productId", oddId, "quantity", 1)), "refundTo", "cash", "stockDisposition",
                "no_return", "overrideById", adminId, "overridePin", PIN));
        assertThat(back.get("amount").decimalValue()).isEqualByComparingTo("2800");
        assertThat(back.get("subtotal").decimalValue().add(back.get("taxAmount").decimalValue())).isEqualByComparingTo("2833");
        assertThat(drawer.subtract(figure("expectedCash"))).isEqualByComparingTo("2800");
        Map<String, Object> row = jdbc.sql("SELECT r.\"journalEntryId\" AS je, m.\"journalEntryId\" AS out FROM"
                + " \"PosNoReceiptReturn\" r JOIN \"CashMovement\" m ON m.id = r.\"cashMovementId\" WHERE r.id = ?")
                .param(back.get("id").asString()).query().singleRow();
        assertThat(posted((String) row.get("je"))).isEqualByComparingTo("33");
        assertThat(jdbc.sql("SELECT sum(l.credit - l.debit) FROM \"JournalLine\" l JOIN \"Account\" a ON a.id ="
                + " l.\"accountId\" WHERE l.\"journalEntryId\" IN (?, ?) AND a.code = '2196'").params(row.get("je"),
                        row.get("out")).query(BigDecimal.class).single()).isEqualByComparingTo("0");
    }

    @Test
    @Order(7)
    @DisplayName("a sale made without a connection is booked at the cash it took, rounded by the device or not")
    void offlineSales() {
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Rounding till " + sfx, "platform",
                "android"));
        int seq = 0;
        for (int took : new int[] {12833, 12800}) {
            String provisional = "CR-OFF-" + sfx + "-" + took;
            Map<String, Object> payload = sale(List.of(line(oddId, 1, 2833), line(evenId, 1, 10000)), cash(took));
            payload.put("clientId", "sale-" + UUID.randomUUID());
            payload.put("provisionalNumber", provisional);
            payload.put("amountTendered", took);
            Map<String, Object> op = Map.of("opId", payload.get("clientId"), "deviceSeq", ++seq, "type", "sale.checkout",
                    "actorUserId", adminId, "occurredAt", Instant.now().minusSeconds(300).toString(), "payload", payload);
            Res r = call("POST", "/sync/push", Map.of("deviceId", device.get("id").asString(), "ops", List.of(op)),
                    Map.of("X-Device-Token", device.get("deviceToken").asString()));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
            assertThat(r.body().get("results").get(0).get("status").asString()).as(r.body().toString()).isEqualTo("applied");
            assertThat(r.raw().body()).doesNotContain("priceVariance");
            Map<String, Object> inv = jdbc.sql("SELECT \"totalAmount\", \"amountResidual\", coalesce(notes, '') AS notes FROM"
                    + " \"Invoice\" WHERE \"organizationId\" = ? AND \"provisionalNumber\" = ?").params(demoOrg, provisional)
                    .query().singleRow();
            assertThat((BigDecimal) inv.get("totalAmount")).isEqualByComparingTo(BigDecimal.valueOf(took));
            assertThat((BigDecimal) inv.get("amountResidual")).isEqualByComparingTo("0");
            assertThat((String) inv.get("notes")).doesNotContain("Offline price difference");
        }
    }

    @Test
    @Order(8)
    @DisplayName("an item that was free keeps nothing back: with all that was paid for returned, the bill is refunded in full")
    void aFreeItemStaysOut() {
        String freeId = product("Free", 0);
        for (int[] bill : new int[][] {{2833, 2800, 33}, {1167, 1200, -33}}) { // rounded down, rounded up
            String id = bill[0] == 2833 ? oddId : product("Other", bill[0]);
            String invoiceId = sold(sale(List.of(line(id, 1, bill[0]), line(freeId, 1, 0)), cash(bill[1])));
            BigDecimal drawer = figure("expectedCash");
            JsonNode back = refund(invoiceId, id, 1); // 2,833 was refused: more than the 2,800 that were paid
            assertThat(amount(back)).isEqualByComparingTo(String.valueOf(bill[1]));
            assertThat(back.get("status").asString()).isEqualTo("refunded");
            assertThat(postedForRefund(back)).isEqualByComparingTo(String.valueOf(bill[2]));
            assertThat(drawer.subtract(figure("expectedCash"))).isEqualByComparingTo(String.valueOf(bill[1]));
        }
    }

    @Test
    @Order(9)
    @DisplayName("goods worth more than what the roundings left of the bill are refunded with what is left, not refused")
    void goodsWorthMoreThanWhatIsLeft() {
        String first = product("First", 9650);
        String second = product("Second", 9650);
        String bag = product("Bag", 10);
        String invoiceId = sold(sale(List.of(line(first, 1, 9650), line(second, 1, 9650), line(bag, 1, 10)), cash(19300)));
        assertThat(amount(refund(invoiceId, first, 1))).as("9,650 in steps of 100").isEqualByComparingTo("9700");
        JsonNode rest = refund(invoiceId, second, 1); // 9,650 of the 9,600 that are left
        assertThat(amount(rest)).isEqualByComparingTo("9600");
        assertThat(rest.get("status").asString()).isEqualTo("refunded");
        assertThat(postedForRefund(rest)).as("the 50 the first one was rounded up by").isEqualByComparingTo("50");

        String down = product("Down", 9635);
        String whole = sold(sale(List.of(line(down, 1, 9635), line(bag, 1, 10)), cash(9600)));
        assertThat(amount(refund(whole, down, 1))).isEqualByComparingTo("9600");
    }

    @Test
    @Order(10)
    @DisplayName("the shift and the ledger agree on all of it: revenue and tax are the net sales, the drawer closes with no difference")
    void theBooksAgree() {
        assertThat(figure("netRevenueAfterRefunds").add(figure("taxAfterRefunds")))
                .isEqualByComparingTo(figure("netSalesAfterRefunds"));
        assertThat(variance()).as("till and ledger differ by no more than before").isEqualByComparingTo(varianceBefore);
        assertThat(summaryGap()).as("nor does the summary of the day").isEqualByComparingTo(gapBefore);

        BigDecimal expected = figure("expectedCash");
        assertThat(expected.remainder(new BigDecimal("100"))).as("12,833 of the device that does not round")
                .isEqualByComparingTo("33");
        money(200, "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", sessionId, "closingCounted", expected)));
        assertThat(jdbc.sql("SELECT \"closingDifference\" FROM \"CashSession\" WHERE id = ? AND status::text = 'closed'")
                .param(sessionId).query(BigDecimal.class).single()).isEqualByComparingTo("0");
    }
}
