package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.pos.application.PosReceiptsService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 section 18: a bill sold on credit is paid later at a till, in the company's currency or in another. Its
 * total cannot change any more, so what the cash is rounded by goes to "Rounding Differences" with the payment. Every
 * test ends with the drawer, the shift and the ledger in agreement.
 */
class PosCreditBillCurrencyIT extends PosTillCurrencyRoundingFixtures {

    @Autowired
    PosReceiptsService receipts;

    /** A bill of {@code price} sold on credit. */
    String onCredit(Till t, int price) {
        okAs(t.b(), 200, "PUT", "/credit-control/customers/" + t.customerId() + "/policy",
                Map.of("creditLimit", 1000000, "reason", "Buys on account"));
        Map<String, Object> body = bill(t, price, List.of(), null);
        body.remove("tenders");
        body.put("settleMode", "credit");
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        String id = r.body().get("invoiceId").asString();
        assertThat(open(t, id)).isEqualByComparingTo(BigDecimal.valueOf(price));
        return id;
    }

    BigDecimal open(Till t, String invoice) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"amountResidual\" FROM \"Invoice\""
                + " WHERE id = ?").param(invoice).query(BigDecimal.class).single());
    }

    Map<String, Object> paying(Till t, List<Map<String, Object>> tenders, List<Map<String, Object>> change) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", t.sessionId());
        body.put("tenders", tenders);
        if (change != null) {
            body.put("change", change);
        }
        return body;
    }

    Res pay(Till t, String invoice, Map<String, Object> body) {
        return moneyAs(t.b(), "POST", "/pos/invoices/" + invoice + "/payments", body);
    }

    JsonNode paid(Till t, String invoice, Map<String, Object> body) {
        Res r = pay(t, invoice, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    /** Closes the bill and leaves nothing open on it. */
    JsonNode closed(Till t, String invoice, Map<String, Object> body) {
        JsonNode r = paid(t, invoice, body);
        assertThat(r.get("settlementStatus").asString()).as(r.toString()).isEqualTo("settled");
        assertThat(open(t, invoice)).isEqualByComparingTo("0");
        for (JsonNode id : r.get("paymentIds")) {
            balanced(journal(t, id.asString()));
        }
        return r;
    }

    String refused(Till t, int status, String invoice, Map<String, Object> body) {
        BigDecimal before = open(t, invoice);
        List<String> moves = baseMoves(t);
        Res r = pay(t, invoice, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(open(t, invoice)).as("nothing was paid").isEqualByComparingTo(before);
        assertThat(baseMoves(t)).isEqualTo(moves);
        return r.raw().body();
    }

    /** What the payment was rounded by: more given to the customer than was due ({@code > 0}), or less. */
    BigDecimal roundedBy(Till t, JsonNode result) {
        String account = roundingAccount(t);
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode id : result.get("paymentIds")) {
            for (Line l : journal(t, id.asString())) {
                if (l.account().equals(account)) {
                    sum = sum.add(l.baseDebit()).subtract(l.baseCredit());
                }
            }
        }
        return sum;
    }

    String receipt(Till t, String invoice) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> receipts.buildTextReceipt(invoice));
    }

    // ------------------------------------------------------------------ in the company's own cash

    @Test
    @DisplayName("an odd credit bill is closed with cash in whole steps, up and down; the exact amount still closes it")
    void anOddBillInCash() {
        Till t = nearest100("3750", "3800");
        String up = onCredit(t, 39285);
        assertThat(refused(t, 400, up, paying(t, List.of(tender("cash", 39290)), null)))
                .contains("Tenders sum 39290 exceeds amount due 39285");
        assertThat(refused(t, 400, up, paying(t, List.of(tender("cash", 39200)), null)))
                .as("85 too little is no rounding").contains("Tenders sum 39200 does not match amount due 39285");
        Map<String, Object> body = paying(t, List.of(tender("cash", 39300)), null);
        body.put("amountTendered", 40000);
        JsonNode r = closed(t, up, body);
        assertThat(r.get("change").asInt()).isEqualTo(700);
        assertThat(roundedBy(t, r)).as("the company got 15 more than the bill").isEqualByComparingTo("-15");
        Map<String, Object> payment = payment(t, r.get("paymentIds").get(0).asString());
        assertThat(dec(payment.get("amount"))).as("the payment pays the bill").isEqualByComparingTo("39285");
        assertThat(payment.get("tenderCurrencyId")).isNull();

        String down = onCredit(t, 39235);
        JsonNode d = closed(t, down, paying(t, List.of(tender("cash", 39200)), null));
        assertThat(d.get("change").asInt()).isZero();
        assertThat(roundedBy(t, d)).isEqualByComparingTo("35");

        // a client that knows nothing of rounding pays what is open, with a tender or without
        String exact = onCredit(t, 39285);
        assertThat(roundedBy(t, closed(t, exact, paying(t, List.of(tender("cash", 39285)), null))))
                .isEqualByComparingTo("0");
        String plain = onCredit(t, 39285);
        closed(t, plain, new LinkedHashMap<>(Map.of("cashSessionId", t.sessionId(), "paymentMethod", "cash")));
        assertThat(baseMoves(t)).containsExactly("sale 39300", "sale 39200", "sale 39285", "sale 39285");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("the receipt of a credit bill closed in whole steps: what was handed over, the rounding, the change")
    void theReceiptAddsUp() {
        Till t = nearest100("3750", "3800");
        String up = onCredit(t, 39285);
        Map<String, Object> body = paying(t, List.of(tender("cash", 39300)), null);
        body.put("amountTendered", 40000);
        closed(t, up, body);
        JsonNode view = okAs(t.b(), 200, "GET", "/pos/receipts/" + up, null);
        assertThat(view.get("changeRounding").asInt()).as(view.toString()).isEqualTo(-15);
        assertThat(view.get("changeGiven").asInt()).isEqualTo(700);
        assertThat(receipt(t, up)).containsPattern("Paid: +\\S+ 39,285\\n *Cash tendered: +\\S+ 40,000\\n *Rounding:"
                + " +-\\S+ 15\\n *Change: +\\S+ 700");
        // less than the bill was handed over, and it is paid
        String down = onCredit(t, 39235);
        closed(t, down, paying(t, List.of(tender("cash", 39200)), null));
        assertThat(receipt(t, down)).containsPattern("Paid: +\\S+ 39,235\\n *Cash tendered: +\\S+ 39,200\\n *Rounding:"
                + " +\\S+ 35\\n *Change: +\\S+ 0");
        // paid to the shilling: a receipt as before
        String exact = onCredit(t, 39285);
        closed(t, exact, paying(t, List.of(tender("cash", 39285)), null));
        assertThat(receipt(t, exact)).containsPattern("Paid: +\\S+ 39,285").doesNotContain("Rounding")
                .doesNotContain("Cash tendered").doesNotContain("Change:");
        assertThat(okAs(t.b(), 200, "GET", "/pos/receipts/" + exact, null).has("changeRounding")).isFalse();
        // paid in dollars: the dollars, and what no coin could pay
        String dollars = onCredit(t, 120040);
        closed(t, dollars, paying(t, List.of(tender(t, t.usd(), 120000, 32)), null));
        assertThat(receipt(t, dollars)).contains(t.usd() + " 32 @ 3,750").containsPattern("Rounding: +\\S+ 40");
    }

    @Test
    @DisplayName("part of it now, the rest later: only the payment that closes the bill is rounded")
    void inParts() {
        Till t = nearest100("3750", "3800");
        String invoice = onCredit(t, 100035);
        Map<String, Object> part = paying(t, List.of(tender("cash", 60000)), null);
        part.put("allowPartial", true);
        JsonNode first = paid(t, invoice, part);
        assertThat(first.get("settlementStatus").asString()).isEqualTo("partially_settled");
        assertThat(open(t, invoice)).isEqualByComparingTo("40035");
        JsonNode last = closed(t, invoice, paying(t, List.of(tender("cash", 40000)), null));
        assertThat(roundedBy(t, last)).isEqualByComparingTo("35");
        assertThat(baseMoves(t)).containsExactly("sale 60000", "sale 40000");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("no rounding, rounding down and rounding up: a bill closes with what the company's rule says")
    void otherRules() {
        Till none = till();
        String bill = onCredit(none, 39285);
        assertThat(refused(none, 400, bill, paying(none, List.of(tender("cash", 39300)), null)))
                .contains("Tenders sum 39300 exceeds amount due 39285");
        closed(none, bill, paying(none, List.of(tender("cash", 39285)), null));
        everythingTies(none);

        Till down = rounded(100, "down", "cash", "3750", "3800");
        String low = onCredit(down, 39285);
        assertThat(refused(down, 400, low, paying(down, List.of(tender("cash", 39300)), null)))
                .contains("exceeds amount due 39285");
        assertThat(roundedBy(down, closed(down, low, paying(down, List.of(tender("cash", 39200)), null))))
                .isEqualByComparingTo("85");
        everythingTies(down);

        Till up = rounded(500, "up", "cash", "3750", "3800");
        String high = onCredit(up, 39285);
        // money that is not cash pays the bill to the shilling, whatever the rule
        assertThat(refused(up, 400, high, paying(up, List.of(mobile(wallet(up), 39500)), null)))
                .contains("exceeds amount due 39285");
        assertThat(roundedBy(up, closed(up, high, paying(up, List.of(tender("cash", 39500)), null))))
                .isEqualByComparingTo("-215");
        everythingTies(up);
    }

    // ------------------------------------------------------------------ in another currency

    @Test
    @DisplayName("some dollars now, the rest later in shillings or by mobile money")
    void dollarsInPart() {
        Till t = nearest100("3750", "3800");
        String wallet = wallet(t);
        for (boolean cash : new boolean[] {true, false}) {
            String invoice = onCredit(t, 120875);
            Map<String, Object> body = paying(t, List.of(tender(t, t.usd(), 75000, 20)), null);
            assertThat(refused(t, 400, invoice, body)).contains("Tenders sum 75000 does not match amount due 120875");
            body.put("allowPartial", true);
            JsonNode part = paid(t, invoice, body);
            assertThat(part.get("settlementStatus").asString()).isEqualTo("partially_settled");
            assertThat(open(t, invoice)).isEqualByComparingTo("45875");
            String usd = part.get("paymentIds").get(0).asString();
            assertThat(currencyMoves(t, usd)).containsExactly("sale " + t.usd() + " 20 75000");
            JsonNode rest = closed(t, invoice, paying(t, List.of(cash ? tender("cash", 45900) : mobile(wallet, 45875)),
                    null));
            assertThat(roundedBy(t, rest)).isEqualByComparingTo(cash ? "-25" : "0");
            String paper = receipt(t, invoice);
            assertThat(paper).containsPattern("Paid: +\\S+ 120,875\\n +" + t.usd() + " 20 @ 3,750: +\\S+ 75,000");
            if (cash) {
                assertThat(paper).as("what was handed over in both payments").containsPattern("Cash tendered: +\\S+"
                        + " 120,900\\n *Rounding: +-\\S+ 25\\n *Change: +\\S+ 0");
            } else {
                assertThat(paper).doesNotContain("Cash tendered").doesNotContain("Rounding").doesNotContain("Change:");
            }
        }
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("40");
        assertThat(baseMoves(t)).containsExactly("sale 45900");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("dollars and shillings in one payment, and more shillings than needed")
    void dollarsNextToShillings() {
        Till t = nearest100("3750", "3800");
        String invoice = onCredit(t, 120875);
        assertThat(refused(t, 400, invoice, paying(t, List.of(tender(t, t.usd(), 18750, 5), tender("cash", 102150)),
                null))).contains("Tenders sum 120900 exceeds amount due 120875");
        // 18,750 in dollars leave 102,125: 102,100 in notes, out of 110,000
        JsonNode r = closed(t, invoice, paying(t, List.of(tender(t, t.usd(), 18750, 5),
                tender(t, null, 102100, 110000)), null));
        assertThat(r.get("change").asInt()).isEqualTo(7900);
        assertThat(roundedBy(t, r)).isEqualByComparingTo("25");
        assertThat(baseMoves(t)).containsExactly("sale 102100");
        assertThat(dec(payment(t, paymentIn(t, r, t.usd())).get("amount"))).as("the dollars pay what they are worth")
                .isEqualByComparingTo("18750");
        assertThat(dec(payment(t, paymentIn(t, r, null)).get("amount"))).isEqualByComparingTo("102125");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("more dollars than the bill: change in shillings, or in dollars and shillings, in round amounts")
    void changeForDollars() {
        Till t = nearest100("3750", "3800");
        sold(t, 100000, List.of(tender("cash", 100000)), null);
        // 131,250 for 120,875: 10,375 back
        String first = onCredit(t, 120875);
        JsonNode inShillings = closed(t, first, paying(t, List.of(tender(t, t.usd(), 120875, 35)), null));
        assertThat(inShillings.get("change").asInt()).isEqualTo(10400);
        assertThat(roundedBy(t, inShillings)).isEqualByComparingTo("25");
        // 2 USD at 3,800 and 2,775 in shillings, given as 2,800
        String second = onCredit(t, 120875);
        JsonNode inBoth = closed(t, second, paying(t, List.of(tender(t, t.usd(), 120875, 35)),
                List.of(leg(t, t.usd(), 2), leg(t, t.base(), 2800))));
        assertThat(inBoth.get("change").asInt()).isEqualTo(10400);
        assertThat(inBoth.get("changeLines")).hasSize(2);
        assertThat(currencyMoves(t, inBoth.get("paymentIds").get(0).asString())).anyMatch(m -> m.startsWith("change "
                + t.usd() + " 2 "));
        assertThat(baseMoves(t)).containsExactly("sale 100000", "change 10400", "change 2800");
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("68");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("50,000 in shillings with 2 dollars back for an odd bill: one rounding for the bill and the change")
    void dollarsBackForShillings() {
        Till t = nearest100("3750", "3820");
        sold(t, 112500, List.of(tender(t, t.usd(), 112500, 30)), null);
        String invoice = onCredit(t, 39285);
        // closed with 39,300: 10,700 back, which are 2 USD at 3,820 and 3,060 in shillings, given as 3,100
        JsonNode r = closed(t, invoice, paying(t, List.of(tender(t, null, 39300, 50000)), List.of(leg(t, t.usd(), 2),
                leg(t, t.base(), 3100))));
        assertThat(r.get("change").asInt()).isEqualTo(10740);
        assertThat(roundedBy(t, r)).as("50,000 less 10,740 is 25 less than the bill").isEqualByComparingTo("25");
        assertThat(baseMoves(t)).as("50,000 in, 3,100 out").containsExactly("sale 46900");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("what the dollars leave open is less than any coin: the bill is closed without it")
    void aRestNoCoinCanPay() {
        Till t = nearest100("3750", "3800");
        String invoice = onCredit(t, 120040);
        JsonNode r = closed(t, invoice, paying(t, List.of(tender(t, t.usd(), 120000, 32)), null));
        assertThat(roundedBy(t, r)).isEqualByComparingTo("40");
        Map<String, Object> p = payment(t, r.get("paymentIds").get(0).asString());
        assertThat(dec(p.get("amount"))).isEqualByComparingTo("120040");
        assertThat(dec(p.get("tenderAmount"))).isEqualByComparingTo("32");
        BigDecimal[] drawer = held(t, t.usdDrawer());
        assertThat(drawer[0]).isEqualByComparingTo("32");
        assertThat(drawer[1]).as("the drawer has what the dollars are worth").isEqualByComparingTo("120000");
        assertThat(baseMoves(t)).isEmpty();
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("the rate changed after the till showed it: refused, nothing written, it may be sent again")
    void theRateChanged() {
        Till t = nearest100("3750", "3800");
        String invoice = onCredit(t, 120875);
        Map<String, Object> body = paying(t, List.of(tender(t, t.usd(), 75000, 20)), null);
        body.put("allowPartial", true);
        tillRate(t.b(), t.usd(), "3700", "3750");
        BigDecimal before = open(t, invoice);
        Res stale = pay(t, invoice, body);
        assertThat(stale.status()).as(stale.raw().body()).isEqualTo(409);
        assertThat(stale.body().get("code").asString()).isEqualTo("TILL_RATE_CHANGED");
        assertThat(stale.body().get("safeToRetry").asBoolean()).as("nothing of the attempt was kept").isTrue();
        assertThat(open(t, invoice)).isEqualByComparingTo(before);
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("0");
        body.put("tenders", List.of(tender(t, t.usd(), 74000, 20)));
        paid(t, invoice, body);
        assertThat(open(t, invoice)).isEqualByComparingTo("46875");
        everythingTies(t);
        closes(t);
    }

    // ------------------------------------------------------------------ taking it back

    @Test
    @DisplayName("goods come back on a credit bill closed in whole steps: the customer gets back what they paid")
    void refunded() {
        Till t = nearest100("3750", "3800");
        List<String> bills = new ArrayList<>();
        for (int[] c : new int[][] {{39285, 39300}, {39235, 39200}}) {
            String invoice = onCredit(t, c[0]);
            closed(t, invoice, paying(t, List.of(tender("cash", c[1])), null));
            bills.add(invoice);
        }
        for (int i = 0; i < 2; i++) {
            JsonNode back = refund(t, bills.get(i), null);
            assertThat(back.get("amount").asInt()).as("the bill is refunded exactly").isEqualTo(i == 0 ? 39285 : 39235);
            assertThat(back.get("payoutLines").get(0).get("amount").asInt()).as("the till is told what to hand out")
                    .isEqualTo(i == 0 ? 39300 : 39200);
        }
        assertThat(baseMoves(t)).containsExactly("sale 39300", "sale 39200", "refund 39300", "refund 39200");
        assertThat(held(t, roundingAccount(t))[1]).as("nothing stays on the rounding account")
                .isEqualByComparingTo("0");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("goods of such a bill come back one by one: each time a round amount, together what was paid")
    void refundedInParts() {
        Till t = nearest100("3750", "3800");
        onCredit(t, 100); // the customer has credit
        String productId = okAs(t.b(), 201, "POST", "/products", Map.of("code", "RND-" + sfx(), "name", "Bottle",
                "productType", "service", "salesPrice", 13095, "costPrice", 0)).get("id").asString();
        Map<String, Object> body = sale(t, List.of(), null);
        body.remove("tenders");
        body.put("settleMode", "credit");
        body.put("lines", List.of(Map.of("productId", productId, "description", "Bottle", "quantity", 3, "unitPrice",
                13095)));
        Res sold = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        String invoice = sold.body().get("invoiceId").asString();
        closed(t, invoice, paying(t, List.of(tender("cash", 39300)), null));
        String lineId = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE"
                + " \"invoiceId\" = ? AND \"productId\" = ?").params(invoice, productId).query(String.class).single());
        for (int i = 0; i < 3; i++) {
            Res r = moneyAs(t.b(), "POST", "/pos/invoices/" + invoice + "/refund", new LinkedHashMap<>(Map.of("reason",
                    "Broken seal", "overrideById", t.b().ownerId(), "overridePin", PIN, "stockDisposition",
                    "no_return", "cashSessionId", t.sessionId(), "lines", List.of(Map.of("lineId", lineId, "quantity",
                            1)))));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        }
        assertThat(baseMoves(t)).containsExactly("sale 39300", "refund 13100", "refund 13100", "refund 13100");
        assertThat(held(t, roundingAccount(t))[1]).as("nothing stays on the rounding account")
                .isEqualByComparingTo("0");
        everythingTies(t);
        closes(t);
    }

    // ------------------------------------------------------------------ the list of receipts

    JsonNode listed(Till t, String query) {
        return okAs(t.b(), 200, "GET", "/pos/receipts" + query, null);
    }

    List<String> each(JsonNode list, String field) {
        List<String> out = new ArrayList<>();
        list.get("data").forEach(r -> out.add(r.get(field).asString()));
        return out;
    }

    @Test
    @DisplayName("what a customer pays later on a credit sale is a receipt of its own in the list; a client that does not ask sees the sales")
    void paymentsStandAmongTheReceipts() {
        Till t = nearest100("3750", "3800");
        String cash = sold(t, 5000, List.of(tender("cash", 5000)), null).get("invoiceId").asString();
        String first = onCredit(t, 100000);
        String second = onCredit(t, 120000);
        Map<String, Object> part = paying(t, List.of(tender("cash", 60000)), null);
        part.put("allowPartial", true);
        paid(t, first, part);
        closed(t, second, paying(t, List.of(tender(t, t.usd(), 120000, 32)), null));

        JsonNode sales = listed(t, "");
        assertThat(each(sales, "id")).containsExactly(second, first, cash);
        assertThat(sales.get("data").get(0).has("kind")).as("the answer of before").isFalse();

        JsonNode all = listed(t, "?kind=all");
        assertThat(each(all, "kind")).containsExactly("payment", "payment", "sale", "sale", "sale");
        assertThat(all.get("meta").get("total").asInt()).isEqualTo(5);
        JsonNode dollars = all.get("data").get(0);
        assertThat(dollars.get("invoiceId").asString()).isEqualTo(second);
        assertThat(dollars.get("documentNumber").asString()).startsWith("PAY-");
        assertThat(new BigDecimal(dollars.get("totalAmount").asString())).isEqualByComparingTo("120000");
        assertThat(dollars.get("tenderCurrency").asString()).isEqualTo(t.usd());
        assertThat(new BigDecimal(dollars.get("tenderAmount").asString())).isEqualByComparingTo("32");
        assertThat(dollars.get("settlementStatus").asString()).isEqualTo("settled");
        assertThat(dollars.get("partner").get("id").asString()).isEqualTo(t.customerId());
        JsonNode partly = all.get("data").get(1);
        assertThat(partly.get("invoiceId").asString()).isEqualTo(first);
        assertThat(new BigDecimal(partly.get("totalAmount").asString())).isEqualByComparingTo("60000");
        assertThat(partly.get("settlementStatus").asString()).isEqualTo("partially_settled");
        assertThat(partly.has("tenderCurrency")).isFalse();

        // pages run on through both kinds
        assertThat(each(listed(t, "?kind=all&pageSize=2&page=1"), "kind")).containsExactly("payment", "payment");
        assertThat(each(listed(t, "?kind=all&pageSize=2&page=2"), "id")).containsExactly(second, first);

        // the filters: number of the payment or of its sale, method, what is left open, day
        assertThat(each(listed(t, "?kind=all&search=" + partly.get("documentNumber").asString()), "invoiceId"))
                .containsExactly(first);
        assertThat(each(listed(t, "?kind=all&search=" + partly.get("invoiceNumber").asString()), "kind"))
                .containsExactly("payment", "sale");
        assertThat(each(listed(t, "?kind=payment"), "invoiceId")).containsExactly(second, first);
        assertThat(each(listed(t, "?kind=all&paymentMode=cash"), "kind")).containsExactly("payment", "payment", "sale");
        assertThat(each(listed(t, "?kind=all&paymentMode=credit"), "kind")).containsExactly("sale", "sale");
        assertThat(each(listed(t, "?kind=payment&settlementStatus=partially_settled"), "invoiceId")).containsExactly(first);
        assertThat(each(listed(t, "?kind=payment&dateFrom=2001-01-01&dateTo=2001-01-31"), "id")).isEmpty();

        // another company sees none of them
        assertThat(each(listed(till(), "?kind=all"), "id")).isEmpty();
    }

    // ------------------------------------------------------------------ paid in the back office, past the till

    /** Records what the customer pays in the back office (Payments), not at the till. */
    String office(Till t, String invoice, int amount) {
        Res r = moneyAs(t.b(), "POST", "/payments", new LinkedHashMap<>(Map.of("partnerId", t.customerId(), "paymentDate",
                demoToday().toString(), "amount", amount, "paymentMethod", "cash", "allocations",
                List.of(Map.of("invoiceId", invoice, "amount", amount)))));
        assertThat(r.status()).as(r.raw().body()).isIn(200, 201);
        return r.body().get("id").asString();
    }

    /** The bills on Point of Sale > Receivables, and how the bill stands in the list of receipts. */
    void stands(Till t, String invoice, String status, String... owed) {
        List<String> rows = new ArrayList<>();
        okAs(t.b(), 200, "GET", "/pos/credit/open", null).get("rows").forEach(r -> rows.add(r.get("invoiceId").asString()));
        assertThat(rows).as("receivables").containsExactlyInAnyOrder(owed);
        listed(t, "").get("data").forEach(r -> {
            if (invoice.equals(r.get("id").asString())) {
                assertThat(r.get("settlementStatus").asString()).isEqualTo(status);
            }
        });
    }

    @Test
    @DisplayName("a credit bill paid in the back office leaves the receivables, whether in one payment or in parts")
    void paidInTheOffice() {
        Till t = nearest100("3750", "3800");
        String other = onCredit(t, 50000);
        String bill = onCredit(t, 100000);
        stands(t, bill, "unsettled", bill, other);
        office(t, bill, 60000);
        stands(t, bill, "partially_settled", bill, other);
        String rest = office(t, bill, 40000);
        assertThat(open(t, bill)).isEqualByComparingTo("0");
        stands(t, bill, "settled", other);
        Res back = moneyAs(t.b(), "POST", "/payments/" + rest + "/void", new LinkedHashMap<>(Map.of("reason", "Wrong")));
        assertThat(back.status()).as("such a payment is not voided, the sale is refunded").isEqualTo(400);
        stands(t, bill, "settled", other);
        // the other one in part in the office, the rest at the till
        office(t, other, 20000);
        stands(t, other, "partially_settled", other);
        closed(t, other, paying(t, List.of(tender("cash", 30000)), null));
        stands(t, other, "settled");
        everythingTies(t);
    }

    @Test
    @DisplayName("a credit bill paid in part whose rest is brought back is settled")
    void theRestBroughtBack() {
        Till t = nearest100("3750", "3800");
        onCredit(t, 100); // the customer has credit
        String productId = okAs(t.b(), 201, "POST", "/products", Map.of("code", "BCK-" + sfx(), "name", "Bottle",
                "productType", "service", "salesPrice", 10000, "costPrice", 0)).get("id").asString();
        Map<String, Object> body = sale(t, List.of(), null);
        body.remove("tenders");
        body.put("settleMode", "credit");
        body.put("lines", List.of(Map.of("productId", productId, "description", "Bottle", "quantity", 2, "unitPrice", 10000)));
        Res sold = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        String bill = sold.body().get("invoiceId").asString();
        office(t, bill, 10000);
        String lineId = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE"
                + " \"invoiceId\" = ? AND \"productId\" = ?").params(bill, productId).query(String.class).single());
        Res r = moneyAs(t.b(), "POST", "/pos/invoices/" + bill + "/refund", new LinkedHashMap<>(Map.of("reason", "Broken seal",
                "overrideById", t.b().ownerId(), "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId",
                t.sessionId(), "lines", List.of(Map.of("lineId", lineId, "quantity", 1)))));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(open(t, bill)).isEqualByComparingTo("0");
        assertThat(statusOf(t, bill)).isEqualTo("settled");
        everythingTies(t);
    }

    String statusOf(Till t, String invoice) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"settlementStatus\"::text FROM \"Invoice\""
                + " WHERE id = ?").param(invoice).query(String.class).single());
    }

    @Test
    @DisplayName("V887.11 brings the status of earlier credit bills in step with what is owed, and leaves the others alone")
    void earlierBills() throws java.io.IOException {
        Till t = nearest100("3750", "3800");
        String paid = onCredit(t, 100000);
        office(t, paid, 100000);
        String owed = onCredit(t, 50000);
        String off = onCredit(t, 30000);
        String cash = sold(t, 5000, List.of(tender("cash", 5000)), null).get("invoiceId").asString();
        String repair;
        try (var in = getClass().getResourceAsStream("/db/migration/V887_11__credit_bills_settled_as_owed.sql")) {
            repair = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        inTenant(t.b().org(), t.b().ownerId(), () -> {
            String set = "UPDATE \"Invoice\" SET \"settlementStatus\" = ?::\"InvoiceSettlementStatus\" WHERE id = ?";
            jdbc.sql(set).params("unsettled", paid).update();
            jdbc.sql(set).params("settled", owed).update();
            jdbc.sql(set).params("written_off", off).update();
            jdbc.sql(set).params("unsettled", cash).update();
            return jdbc.sql(repair).update();
        });
        assertThat(List.of(statusOf(t, paid), statusOf(t, owed), statusOf(t, off), statusOf(t, cash)))
                .containsExactly("settled", "unsettled", "written_off", "unsettled");
    }
}
