package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 and cash rounding together (docs/spec/pos-retail.md "Cash rounding"): money in another currency counts at its
 * exact value and only the shillings next to it are rounded, coming in and going out. The difference is on the account
 * "Rounding Differences", so that the drawer, the shift, the receipt and the ledger all say what really changed hands.
 */
class PosTillCurrencyRoundingIT extends PosTillCurrencyRoundingFixtures {

    // ------------------------------------------------------------------ taking the money

    @Test
    @DisplayName("some dollars, the rest by mobile money: nothing is rounded and the sale settles (it was 50 short)")
    void dollarsAndMobileMoney() {
        Till t = nearest100("3750", "3800");
        String wallet = wallet(t);
        JsonNode s = sold(t, 120875, List.of(tender(t, t.usd(), 18750, 5), mobile(wallet, 102125)), null);
        assertThat(total(t, s)).isEqualByComparingTo("120875");
        assertThat(billRounding(t, s)).as("no shilling notes in the sale: no rounding").isNull();
        assertThat(s.get("change").asInt()).isZero();
        for (JsonNode id : s.get("paymentIds")) {
            balanced(journal(t, id.asString()));
        }
        assertThat(drawerHolds(t)).isEqualByComparingTo("0");
        // the same through a bank account held in dollars: its value is exact too
        String bank = cashAccount(t.b(), "bank", t.usd());
        Map<String, Object> card = tender(t, t.usd(), 18750, 5);
        card.put("method", "bank");
        card.put("accountId", bank);
        JsonNode b = sold(t, 120875, List.of(card, mobile(wallet, 102125)), null);
        assertThat(total(t, b)).isEqualByComparingTo("120875");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("some dollars, the rest in shillings: the shillings are a round amount and the bill follows them")
    void dollarsAndShillings() {
        Till t = nearest100("3755", "3800");
        assertThat(refused(t, bill(t, 120875, List.of(tender(t, t.usd(), 37550, 10), tender("cash", 83325)), null)))
                .as("83,325 cannot be paid in notes").contains("Tenders sum 120875 exceeds amount due 120850");
        JsonNode s = sold(t, 120875, List.of(tender(t, t.usd(), 37550, 10), tender("cash", 83300)), null);
        assertThat(total(t, s)).isEqualByComparingTo("120850");
        assertThat(billRounding(t, s)).isEqualByComparingTo("-25");
        assertThat(s.get("change").asInt()).isZero();
        assertThat(okAs(t.b(), 200, "GET", "/pos/receipts?search=" + s.get("invoiceNumber").asString(), null).get("data")
                .get(0).get("itemCount").asInt()).as("the rounding is no item").isEqualTo(1);
        assertThat(baseMoves(t)).containsExactly("sale 83300");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("what is left of the bill is less than any coin: it is dropped, not asked for")
    void aRestNoCoinCanPay() {
        Till t = nearest100("3750", "3800");
        JsonNode s = sold(t, 120040, List.of(tender(t, t.usd(), 120000, 32)), null);
        assertThat(total(t, s)).isEqualByComparingTo("120000");
        assertThat(billRounding(t, s)).isEqualByComparingTo("-40");
        assertThat(s.get("change").asInt()).isZero();
        assertThat(baseMoves(t)).isEmpty();
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("every total is rounded: the total first, then the shillings next to the dollars")
    void everyTotalIsRounded() {
        Till t = rounded(100, "nearest", "all", "3750", "3800");
        String wallet = wallet(t);
        JsonNode s = sold(t, 120875, List.of(tender(t, t.usd(), 18750, 5), mobile(wallet, 102150)), null);
        assertThat(total(t, s)).isEqualByComparingTo("120900");
        JsonNode c = sold(t, 120875, List.of(tender(t, t.usd(), 18750, 5), tender("cash", 102200)), null);
        assertThat(total(t, c)).isEqualByComparingTo("120950");
        assertThat(baseMoves(t)).containsExactly("sale 102200");
        everythingTies(t);
    }

    // ------------------------------------------------------------------ giving change

    @Test
    @DisplayName("change in shillings is a round amount; the difference is on Rounding Differences and on the receipt")
    void changeInShillings() {
        Till t = nearest100("3750", "3800");
        sold(t, 100000, List.of(tender("cash", 100000)), null);
        JsonNode s = sold(t, 120875, List.of(tender(t, t.usd(), 120875, 35)), null);
        assertThat(s.get("change").asInt()).as("131,250 less 120,875 is 10,375").isEqualTo(10400);
        assertThat(total(t, s)).as("the bill is the bill").isEqualByComparingTo("120875");
        assertThat(billRounding(t, s)).isNull();
        String pay = s.get("paymentIds").get(0).asString();
        List<Line> lines = journal(t, pay);
        balanced(lines);
        assertThat(lines).hasSize(4);
        assertThat(on(lines, t.usdDrawer(), true).baseDebit()).isEqualByComparingTo("131250");
        assertThat(on(lines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("10400");
        assertThat(on(lines, roundingAccount(t), true).baseDebit()).isEqualByComparingTo("25");
        assertThat(baseMoves(t)).containsExactly("sale 100000", "change 10400");
        assertThat(s.get("receiptText").asString()).containsPattern(
                "Cash tendered: +\\S+ 131,250\\n *Rounding: +\\S+ 25\\n *Change: +\\S+ 10,400");
        assertThat(okAs(t.b(), 200, "GET", "/pos/receipts/" + s.get("invoiceId").asString(), null).get("changeGiven")
                .asInt()).isEqualTo(10400);
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("shillings handed over, change partly in dollars: the shillings of the change are a round amount")
    void changeInDollars() {
        Till t = nearest100("3700", "3755");
        baseSale(t);
        // 50 USD = 185,000 for 100,000: 85,000 back, 21 USD at 3,755 = 78,855 of it and 6,145 in shillings
        JsonNode s = checkout(t, List.of(tender(t, t.usd(), 100000, 50)), List.of(leg(t, t.usd(), 21),
                leg(t, t.base(), 6100)));
        assertThat(s.get("changeLines").get(1).get("amount").asInt()).isEqualTo(6100);
        List<Line> lines = journal(t, s.get("paymentIds").get(0).asString());
        balanced(lines);
        assertThat(on(lines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("6100");
        assertThat(on(lines, roundingAccount(t), false).baseCredit()).as("6,145 were due").isEqualByComparingTo("45");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("150,000 shillings for a bill of 120,875 with 5 USD back: 10,300 more in shillings, 25 stay in the till")
    void shillingsWithDollarsBack() {
        Till t = nearest100("3700", "3755");
        // dollars in the drawer first
        String wallet = wallet(t);
        sold(t, 100000, List.of(tender(t, t.usd(), 37000, 10), mobile(wallet, 63000)), null);
        Map<String, Object> cash = tender(t, null, 120900, 150000);
        JsonNode s = sold(t, 120875, List.of(cash), List.of(leg(t, t.usd(), 5), leg(t, t.base(), 10300)));
        assertThat(total(t, s)).isEqualByComparingTo("120900");
        assertThat(billRounding(t, s)).isEqualByComparingTo("25");
        assertThat(s.get("change").asInt()).as("5 USD at 3,755 and 10,300").isEqualTo(29075);
        assertThat(s.get("changeLines")).hasSize(2);
        List<Line> lines = journal(t, s.get("paymentIds").get(0).asString());
        balanced(lines);
        assertThat(on(lines, t.baseDrawer(), true).baseDebit()).as("150,000 in and 10,300 out")
                .isEqualByComparingTo("139700");
        assertThat(on(lines, roundingAccount(t), false).baseCredit()).as("10,325 were due").isEqualByComparingTo("25");
        assertThat(baseMoves(t)).containsExactly("sale 139700");
        assertThat(s.get("receiptText").asString()).containsPattern(
                "Cash tendered: +\\S+ 150,000\\n *Rounding: +-\\S+ 25\\n *Change: +\\S+ 29,075");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("change below half a step is not given: it stays in the till and is on the books")
    void changeTooSmallToGive() {
        Till t = nearest100("3750", "3800");
        JsonNode s = sold(t, 119960, List.of(tender(t, t.usd(), 119960, 32)), null);
        assertThat(s.get("change").asInt()).isZero();
        assertThat(total(t, s)).isEqualByComparingTo("119960");
        List<Line> lines = journal(t, s.get("paymentIds").get(0).asString());
        balanced(lines);
        assertThat(on(lines, t.usdDrawer(), true).baseDebit()).isEqualByComparingTo("120000");
        assertThat(on(lines, roundingAccount(t), false).baseCredit()).isEqualByComparingTo("40");
        assertThat(baseMoves(t)).isEmpty();
        assertThat(s.get("receiptText").asString()).containsPattern("Rounding: +-\\S+ 40\\n *Change: +\\S+ 0");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("the setting's direction holds for change too; an amount that is neither exact nor round is refused")
    void directionAndRefusal() {
        Till down = rounded(100, "down", "cash", "3750", "3800");
        sold(down, 100000, List.of(tender("cash", 100000)), null);
        assertThat(sold(down, 120875, List.of(tender(down, down.usd(), 120875, 35)), null).get("change").asInt())
                .isEqualTo(10300);
        everythingTies(down);

        Till up = rounded(50, "up", "cash", "3750", "3800");
        sold(up, 100000, List.of(tender("cash", 100000)), null);
        assertThat(sold(up, 120860, List.of(tender(up, up.usd(), 120860, 35)), null).get("change").asInt())
                .as("10,390 due").isEqualTo(10400);
        assertThat(refused(up, bill(up, 120860, List.of(tender(up, up.usd(), 120860, 35)),
                List.of(leg(up, up.base(), 10350))))).contains("The change adds up to").contains("the change due is");
        assertThat(sold(up, 120860, List.of(tender(up, up.usd(), 120860, 35)), List.of(leg(up, up.base(), 10390)))
                .get("change").asInt()).as("the exact amount is never wrong").isEqualTo(10390);
        everythingTies(up);
    }

    @Test
    @DisplayName("a tip out of the cash handed over: the change is what is left, rounded")
    void tipOutOfTheCash() {
        Till t = nearest100("3750", "3800");
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        // 5 USD = 18,750; 102,100 of the 110,000 shillings complete the bill at 120,850: 7,900 less the tip of 5,050
        Map<String, Object> body = bill(t, 120875, List.of(tender(t, t.usd(), 18750, 5), tender(t, null, 102100, 110000)),
                null);
        body.put("tip", Map.of("amount", 5050, "method", "cash"));
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().get("change").asInt()).as("2,850 due").isEqualTo(2900);
        assertThat(drawerHolds(t)).as("110,000 in, 2,900 out").isEqualByComparingTo("107100");
        everythingTies(t);
        closes(t);
    }

    // ------------------------------------------------------------------ giving money back

    @Test
    @DisplayName("a refund hands out round shillings under each of the three rules, and the bill is refunded exactly")
    void refundRules() {
        Till t = nearest100("3750", "3800");
        allowAllRefundPolicies(t);
        for (int i = 0; i < 2; i++) {
            sold(t, 100000, List.of(tender("cash", 100000)), null);
        }
        List<JsonNode> sales = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            sales.add(sold(t, 120875, List.of(tender(t, t.usd(), 120875, 35)), null));
        }
        Object[][] rules = {{"base_original", null, 0, 120900}, {"tender_original", 32, 120000, 900},
            {"tender_current", 31, 117800, 3100}};
        for (int i = 0; i < rules.length; i++) {
            JsonNode back = refund(t, sales.get(i).get("invoiceId").asString(), (String) rules[i][0]);
            assertThat(back.get("amount").asInt()).as("the value refunded is the same").isEqualTo(120875);
            assertThat(back.get("status").asString()).isEqualTo("refunded");
            JsonNode paid = back.get("payoutLines");
            JsonNode shillings = paid.get(paid.size() - 1);
            assertThat(shillings.get("currency").asString()).isEqualTo(t.base());
            assertThat(shillings.get("amount").asInt()).as((String) rules[i][0]).isEqualTo(rules[i][3]);
            if (rules[i][1] != null) {
                assertThat(paid.get(0).get("amount").asInt()).isEqualTo(rules[i][1]);
                assertThat(paid.get(0).get("value").asInt()).isEqualTo(rules[i][2]);
            }
            List<Line> lines = journal(t, back.get("payments").get(0).get("paymentId").asString());
            balanced(lines);
            assertThat(on(lines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo(rules[i][3].toString());
            assertThat(on(lines, roundingAccount(t), true).baseDebit()).isEqualByComparingTo("25");
        }
        assertThat(baseMoves(t)).endsWith("refund 120900", "refund 900", "refund 3100");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("one refund of a sale paid with three kinds of cash hands out one round amount")
    void refundOfMixedCash() {
        Till t = nearest100("3755", "3800");
        // 5 USD = 18,775 and 10,055 of the other currency at 1.2 = 12,066; the rest of 120,875 in shillings
        JsonNode s = sold(t, 120875, List.of(tender(t, t.usd(), 18775, 5), tender(t, t.ugx(), 12066, 10055),
                tender("cash", 90000)), null);
        assertThat(total(t, s)).as("30,841 and 90,034 to pay").isEqualByComparingTo("120841");
        sold(t, 100000, List.of(tender("cash", 100000)), null);
        JsonNode back = refund(t, s.get("invoiceId").asString(), "base_original");
        assertThat(back.get("amount").asInt()).isEqualTo(120841);
        assertThat(back.get("payoutLines")).hasSize(1);
        assertThat(back.get("payoutLines").get(0).get("amount").asInt()).as("one amount to hand over").isEqualTo(120800);
        BigDecimal out = BigDecimal.ZERO;
        for (JsonNode p : back.get("payments")) {
            List<Line> lines = journal(t, p.get("paymentId").asString());
            balanced(lines);
            out = out.add(lines.stream().filter(l -> l.account().equals(t.baseDrawer())).map(Line::baseCredit)
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        assertThat(out).isEqualByComparingTo("120800");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("goods come back in parts: every pay-out is round and together they give back the bill")
    void partialRefunds() {
        Till t = nearest100("3750", "3800");
        String productId = okAs(t.b(), 201, "POST", "/products", Map.of("code", "RND-" + sfx(), "name", "Bottle",
                "productType", "service", "salesPrice", 40333, "costPrice", 0)).get("id").asString();
        sold(t, 200000, List.of(tender("cash", 200000)), null);
        // all in dollars, and dollars with shillings: 18,750 and 102,249 to pay
        List<List<Map<String, Object>>> ways = List.of(List.of(tender(t, t.usd(), 120999, 35)),
                List.of(tender(t, t.usd(), 18750, 5), tender("cash", 102200)));
        for (List<Map<String, Object>> tenders : ways) {
            Map<String, Object> body = sale(t, tenders, null);
            body.put("lines", List.of(Map.of("productId", productId, "description", "Bottle", "quantity", 3, "unitPrice",
                    40333)));
            Res sold = moneyAs(t.b(), "POST", "/pos/checkout", body);
            assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
            String invoiceId = sold.body().get("invoiceId").asString();
            String lineId = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE"
                    + " \"invoiceId\" = ? AND \"productId\" = ?").params(invoiceId, productId).query(String.class).single());
            BigDecimal value = BigDecimal.ZERO;
            for (int i = 0; i < 3; i++) {
                int before = baseMoves(t).size();
                Map<String, Object> back = new LinkedHashMap<>(Map.of("reason", "Broken seal", "overrideById",
                        t.b().ownerId(), "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId",
                        t.sessionId(), "lines", List.of(Map.of("lineId", lineId, "quantity", 1))));
                Res r = moneyAs(t.b(), "POST", "/pos/invoices/" + invoiceId + "/refund", back);
                assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
                value = value.add(of(r.body().get("amount")));
                List<String> moves = baseMoves(t);
                BigDecimal out = moves.subList(before, moves.size()).stream()
                        .map(m -> new BigDecimal(m.substring("refund ".length()))).reduce(BigDecimal.ZERO, BigDecimal::add);
                assertThat(out.remainder(new BigDecimal(100))).as("handed out for part %d: %s", i + 1, out).isZero();
                assertThat(out.subtract(new BigDecimal(40333)).abs()).as("part %d: %s", i + 1, out)
                        .isLessThanOrEqualTo(new BigDecimal(100));
            }
            assertThat(value).as("the bill, given back").isEqualByComparingTo(total(t, sold.body()));
        }
        everythingTies(t);
        closes(t);
    }

    /** Sells {@code pieces} at {@code price} for {@code dollars} at 3,750 and {@code cash} next to them; the invoice. */
    private String pieces(Till t, int price, int pieces, int dollars, int cash) {
        Map<String, Object> foreign = tender(t, t.usd(), Math.min(price * pieces, dollars * 3750), dollars);
        Map<String, Object> body = bill(t, price, cash == 0 ? List.of(foreign) : List.of(foreign, tender("cash", cash)),
                null);
        @SuppressWarnings("unchecked")
        Map<String, Object> line = new LinkedHashMap<>(((List<Map<String, Object>>) body.get("lines")).getFirst());
        line.put("quantity", pieces);
        body.put("lines", List.of(line));
        Res sold = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        return sold.body().get("invoiceId").asString();
    }

    /** Takes {@code pieces} of the bill's one item back; what the server says to hand over for them. */
    private String handedBack(Till t, String invoiceId, int pieces, String policy) {
        String line = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE"
                + " \"invoiceId\" = ? AND \"productId\" IS NOT NULL").param(invoiceId).query(String.class).single());
        Res r = moneyAs(t.b(), "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Broken seal",
                "overrideById", t.b().ownerId(), "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId",
                t.sessionId(), "refundPolicy", policy, "lines", List.of(Map.of("lineId", line, "quantity", pieces))));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        if (!r.body().has("payoutLines")) {
            return r.body().get("amountReturned").asString(); // named per currency only when it is not that amount
        }
        List<String> out = new ArrayList<>();
        r.body().get("payoutLines").forEach(l -> out.add(l.get("amount").asString()));
        return String.join(" + ", out);
    }

    @Test
    @DisplayName("goods come back one at a time, each rounded up: together no more than the cash of the bill, rounded once")
    void manySmallRefunds() {
        Till t = rounded(100, "up", "cash", "3750", "3800");
        allowAllRefundPolicies(t);
        sold(t, 100000, List.of(tender("cash", 100000)), null);
        for (String policy : List.of("base_original", "tender_original")) {
            assertThat(oneAtATime(t, pieces(t, 750, 5, 1, 0), 5, policy)).as(policy + ": 3,800 for 3,750")
                    .containsExactly("800", "800", "800", "800", "600");
        }
        assertThat(oneAtATime(t, pieces(t, 800, 10, 1, 4300), 10, "tender_original"))
                .as("8,100 for 8,050; the 4,300 shillings go back as they came").containsExactly("900", "900", "900",
                        "900", "900", "900", "900", "900", "700", "200");
        String ten = pieces(t, 750, 10, 2, 0);
        assertThat(handedBack(t, ten, 5, "tender_original")).as("one of the two notes").isEqualTo("1");
        assertThat(oneAtATime(t, ten, 5, "tender_original")).as("3,800 for the other")
                .containsExactly("800", "800", "800", "800", "600");
        List<String> small = oneAtATime(t, pieces(t, 250, 15, 1, 0), 15, "tender_original");
        assertThat(small.subList(0, 12)).containsOnly("300");
        assertThat(small.subList(12, 15)).as("200 are left, then nothing").containsExactly("200", "", "");

        rounded(t, 100, "nearest", "cash", "3750", "3800");
        for (String policy : List.of("base_original", "tender_original")) {
            assertThat(oneAtATime(t, pieces(t, 1870, 4, 2, 0), 4, policy)).as(policy + ": 7,500 for 7,480")
                    .containsExactly("1900", "1900", "1900", "1800");
        }
        everythingTies(t);
        closes(t);
    }

    private List<String> oneAtATime(Till t, String invoiceId, int pieces, String policy) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < pieces; i++) {
            out.add(handedBack(t, invoiceId, 1, policy));
        }
        return out;
    }

    // ------------------------------------------------------------------ offline, split bills, shillings only

    @Test
    @DisplayName("a sale made without a connection is booked at what the till took and gave, with no price difference")
    void offlineSales() {
        Till t = nearest100("3750", "3800");
        sold(t, 100000, List.of(tender("cash", 100000)), null);
        List<Map<String, Object>> bodies = new ArrayList<>();
        Map<String, Object> named = bill(t, 120875, List.of(tender(t, t.usd(), 120875, 35)),
                List.of(leg(t, t.base(), 10400)));
        named.put("expectedTotal", 120875);
        bodies.add(named);
        Map<String, Object> small = bill(t, 120040, List.of(tender(t, t.usd(), 120000, 32)), null);
        small.put("expectedTotal", 120000);
        bodies.add(small);
        Map<String, Object> mixed = bill(t, 120860, List.of(tender(t, t.usd(), 18750, 5), tender("cash", 102100)), null);
        mixed.put("expectedTotal", 120850);
        bodies.add(mixed);
        for (Map<String, Object> body : bodies) {
            Map<String, Object> result = new LinkedHashMap<>();
            TenantContext.run(TenantStore.user(t.b().org(), t.b().ownerId()),
                    () -> result.putAll(OfflineReplay.run(() -> pos.checkout(body))));
            assertThat(result).doesNotContainKey("priceVariance");
        }
        assertThat(baseMoves(t)).containsExactly("sale 100000", "change 10400", "sale 102100");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("change a till rounded without a connection stands when the company stopped rounding meanwhile")
    void offlineChangeOfTheOldRule() {
        Till t = nearest100("3750", "3800");
        sold(t, 100000, List.of(tender("cash", 100000)), null);
        Map<String, Object> usd = tender(t, t.usd(), 120875, 35);
        Map<String, Object> more = bill(t, 120875, List.of(usd), List.of(leg(t, t.base(), 10400)));
        Map<String, Object> less = bill(t, 120910, List.of(tender(t, t.usd(), 120910, 35)),
                List.of(leg(t, t.base(), 10300)));
        Map<String, Object> wrong = bill(t, 120875, List.of(usd), List.of(leg(t, t.base(), 10600)));
        for (int increment : new int[] {500, 0}) {
            okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding",
                    Map.of("increment", increment))));
        }
        assertThat(okAs(t.b(), 200, "GET", "/pos/settings", null).get("retail").has("earlierCashRounding"))
                .as("the rules of before are the server's own note").isFalse();
        assertThat(refused(t, more)).as("at the counter the till is asked again").contains("The change adds up to");
        TenantContext.run(TenantStore.user(t.b().org(), t.b().ownerId()), () -> {
            OfflineReplay.run(() -> pos.checkout(more));
            OfflineReplay.run(() -> pos.checkout(less));
            assertThatThrownBy(() -> OfflineReplay.run(() -> pos.checkout(wrong)))
                    .as("10,375 was never 10,600").hasMessageContaining("The change adds up to");
        });
        assertThat(baseMoves(t)).containsExactly("sale 100000", "change 10400", "change 10300");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("a split bill is rounded like any other bill, in shillings and next to dollars, and frees the table")
    void splitBills() {
        Till t = nearest100("3755", "3800");
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        String productId = okAs(t.b(), 201, "POST", "/products", Map.of("code", "RND-" + sfx(), "name", "Platter",
                "productType", "service", "salesPrice", 133332, "costPrice", 0)).get("id").asString();
        int number = 700_000 + (int) (Math.random() * 100_000);
        String table = okAs(t.b(), 201, "POST", "/pos/tables", Map.of("name", "S " + number, "number", number)).get("id")
                .asString();
        okAs(t.b(), 201, "POST", "/pos/tabs/" + table + "/save", Map.of("cashSessionId", t.sessionId(), "lines",
                List.of(Map.of("productId", productId, "description", "Platter", "quantity", 1, "unitPrice", 133332)),
                "newRound", true));
        JsonNode state = okAs(t.b(), 201, "POST", "/pos/tabs/" + table + "/split/equal", Map.of("count", 4));
        JsonNode bills = state.get("bills");
        assertThat(bills.get(0).get("totalAmount").asInt()).isEqualTo(33333);
        assertThat(bills.get(0).get("rounding").get("cashTotal").asInt()).as("the till is told").isEqualTo(33300);

        JsonNode cash = settle(t, bills.get(0), List.of(tender("cash", 33300)));
        assertThat(total(t, cash)).isEqualByComparingTo("33300");
        // 5 USD at 3,755 = 18,775 and the rest in shillings: 14,558 → 14,600
        JsonNode mixed = settle(t, bills.get(1), List.of(tender(t, t.usd(), 18775, 5), tender("cash", 14600)));
        assertThat(total(t, mixed)).isEqualByComparingTo("33375");
        // 10 USD at 3,755 = 37,550 for 33,333: 4,217 back → 4,200
        JsonNode over = settle(t, bills.get(2), List.of(tender(t, t.usd(), 33333, 10)));
        assertThat(over.get("change").asInt()).isEqualTo(4200);
        String wallet = wallet(t);
        JsonNode exact = settle(t, bills.get(3), List.of(mobile(wallet, 33333)));
        assertThat(total(t, exact)).as("mobile money pays to the shilling").isEqualByComparingTo("33333");
        assertThat(okAs(t.b(), 200, "GET", "/pos/tables/" + table, null).get("status").asString()).isEqualTo("available");
        assertThat(baseMoves(t)).containsExactly("sale 33300", "sale 14600", "change 4200");
        everythingTies(t);
        closes(t);
    }

    JsonNode settle(Till t, JsonNode bill, List<Map<String, Object>> tenders) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashSessionId", t.sessionId(), "expectedTotal",
                bill.get("totalAmount").asInt(), "tenders", tenders));
        Res r = moneyAs(t.b(), "POST", "/pos/split-bills/" + bill.get("id").asString() + "/settle", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    @Test
    @DisplayName("a sale in shillings only posts what it posted before: two lines, no rounding on its payment")
    void shillingsOnly() {
        Till t = nearest100("3750", "3800");
        Map<String, Object> body = bill(t, 120875, List.of(tender("cash", 120900)), null);
        body.put("amountTendered", 150000);
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().get("change").asInt()).isEqualTo(29100);
        assertThat(r.body().has("changeLines")).isFalse();
        List<Line> lines = journal(t, r.body().get("paymentIds").get(0).asString());
        assertThat(lines).hasSize(2);
        assertThat(on(lines, t.baseDrawer(), true).baseDebit()).isEqualByComparingTo("120900");
        assertThat(baseMoves(t)).containsExactly("sale 120900");
        JsonNode receipt = okAs(t.b(), 200, "GET", "/pos/receipts/" + r.body().get("invoiceId").asString(), null);
        assertThat(receipt.has("changeGiven")).isFalse();
        assertThat(receipt.has("changeRounding")).isFalse();
        JsonNode back = refund(t, r.body().get("invoiceId").asString(), null);
        assertThat(back.has("payoutLines")).as("120,900 came in and 120,900 go back").isFalse();
        assertThat(baseMoves(t)).containsExactly("sale 120900", "refund 120900");
        everythingTies(t);
        closes(t);
    }

    String refused(Till t, Map<String, Object> body) {
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        return r.raw().body();
    }
}
