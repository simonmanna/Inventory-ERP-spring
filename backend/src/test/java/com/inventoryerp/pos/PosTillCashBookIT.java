package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.OrgDates;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 section 20: the register page of a till with more than one currency lists every transaction with what came
 * in and what went out of each drawer, as it changed hands. {@link #lines} writes a transaction as the page shows it:
 * {@code sale · USD +25 = 25 · OWN -12500 = 187500} is 25 USD taken, 12,500 of the company's money given back, and what
 * each drawer should hold afterwards.
 */
class PosTillCashBookIT extends PosTillCurrencyRoundingFixtures {

    static final String WALLET = "Wallet";

    /** A wallet the customers know by its name. */
    String namedWallet(Till t) {
        String account = wallet(t);
        okAs(t.b(), 201, "POST", "/accounts/pos-payment-methods", Map.of("code", "MM" + sfx(), "label", WALLET, "kind",
                "mobile_money", "accountId", account));
        return account;
    }

    /** A sale of 100,000 with what was handed over in all, as a till sends it when there is change. */
    JsonNode handed(Till t, List<Map<String, Object>> tenders, int tendered) {
        Map<String, Object> body = sale(t, tenders, null);
        body.put("amountTendered", tendered);
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    void move(Till t, String type, String ccy, Object amount, String counterpart, Manager approver) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", t.sessionId());
        body.put("movementType", type);
        body.put("currency", ccy);
        body.put("amount", amount);
        body.put("reason", "By hand");
        body.put("counterpartAccountId", counterpart);
        if (approver != null) {
            body.put("approvedById", approver.id());
            body.put("managerPin", approver.pin());
        }
        Res r = moneyAs(t.b(), "POST", "/cash-sessions/movement", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }

    JsonNode book(Till t) {
        return okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/movements", null);
    }

    String named(Till t, String currency) {
        return currency.equals(t.usd()) ? "USD" : currency.equals(t.ugx()) ? "UGX" : currency.equals(t.base()) ? "OWN"
                : currency;
    }

    private static String text(JsonNode n) {
        return n == null || n.isNull() ? "?" : n.asString();
    }

    /** The transactions as the page shows them; {@code ?} is an amount the caller is not told. */
    List<String> lines(Till t, JsonNode book) {
        List<String> out = new ArrayList<>();
        for (JsonNode x : book.get("transactions")) {
            StringBuilder line = new StringBuilder(x.get("kind").asString());
            for (JsonNode a : x.get("amounts")) {
                line.append(" · ").append(named(t, a.get("currency").asString()));
                String in = text(a.get("in"));
                String gone = text(a.get("out"));
                line.append("0".equals(in) ? "" : " +" + in).append("0".equals(gone) ? "" : " -" + gone);
                line.append(" = ").append(text(a.get("balance")));
            }
            for (JsonNode o : x.get("other")) {
                line.append(" · ").append(o.get("label").asString()).append(o.get("out").asBoolean() ? " -" : " +")
                        .append(o.get("amount").asString());
            }
            out.add(line.toString());
        }
        return out;
    }

    JsonNode drawer(JsonNode book, String currency) {
        for (JsonNode d : book.get("drawers")) {
            if (currency.equals(d.get("currency").asString())) {
                return d;
            }
        }
        throw new AssertionError("no " + currency + " drawer in " + book.get("drawers"));
    }

    static void figures(JsonNode drawer, String... expected) {
        List<String> found = new ArrayList<>();
        for (String key : List.of("opening", "received", "changeGiven", "refunded", "cashIn", "cashOut", "in", "out",
                "expected")) {
            found.add(key + " " + text(drawer.get(key)));
        }
        assertThat(found).as(drawer.toString()).containsExactly(expected);
    }

    /** Each drawer: opening and what came in, less what went out, is what the shift's own count expects. */
    void addsUp(Till t, JsonNode book) {
        JsonNode rec = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/reconciliation", null);
        Map<String, BigDecimal> expected = new LinkedHashMap<>();
        expected.put(t.base(), of(rec.get("report").get("totals").get("expectedCash")));
        rec.get("currencies").forEach(c -> expected.put(c.get("currency").asString(), of(c.get("expectedCash"))));
        assertThat(book.get("drawers")).hasSize(expected.size());
        for (JsonNode d : book.get("drawers")) {
            BigDecimal holds = of(d.get("opening")).add(of(d.get("in"))).subtract(of(d.get("out")));
            assertThat(holds).as(d.toString()).isEqualByComparingTo(of(d.get("expected")))
                    .isEqualByComparingTo(expected.get(d.get("currency").asString()));
        }
    }

    @Test
    @DisplayName("every transaction of a shift: what was handed over and what was given back, in each currency")
    void everyTransactionPerCurrency() {
        Till t = till();
        allowAllRefundPolicies(t);
        String wallet = namedWallet(t);
        Manager m = manager(t.b(), "5678");

        baseSale(t); // the exact amount
        String note = handed(t, List.of(tender("cash", 100000)), 150000).get("invoiceId").asString();
        String dollars = checkout(t, List.of(tender(t, t.usd(), 100000, 25)), null).get("invoiceId").asString();
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), mobile(wallet, 30000), tender(t, null, 25000, 40000)), null);
        String mixed = handed(t, List.of(mobile(wallet, 60000), tender("cash", 40000)), 110000).get("invoiceId")
                .asString();
        checkout(t, List.of(mobile(wallet, 100000)), null);
        checkout(t, List.of(tender(t, null, 100000, 150000)), List.of(leg(t, t.usd(), 10), leg(t, t.base(), 4000)));
        refund(t, note, null);
        refund(t, dollars, "tender_original");
        refund(t, mixed, null);
        move(t, "pay_in", t.usd(), 100, account(t.b().org(), "3100"), null);
        move(t, "pay_out", t.base(), 500, account(t.b().org(), "5200"), m);
        move(t, "adjustment", t.usd(), -2, mapped(t.b().org(), "cash_short_over"), m);

        JsonNode book = book(t);
        assertThat(lines(t, book)).containsExactly(
                "sale · OWN +100000 = 100000",
                "sale · OWN +150000 -50000 = 200000",
                "sale · USD +25 = 25 · OWN -12500 = 187500",
                "sale · USD +10 = 35 · OWN +40000 -15000 = 212500 · Wallet +30000",
                "sale · OWN +50000 -10000 = 252500 · Wallet +60000",
                "sale · Wallet +100000",
                "sale · USD -10 = 25 · OWN +150000 -4000 = 398500",
                "refund · OWN -100000 = 298500",
                "refund · USD -22 = 3 · OWN -1000 = 297500",
                "refund · OWN -40000 = 257500 · Wallet -60000",
                "pay_in · USD +100 = 103",
                "pay_out · OWN -500 = 257000",
                "adjustment · USD -2 = 101");
        figures(drawer(book, t.usd()), "opening 0", "received 35", "changeGiven 10", "refunded 22", "cashIn 100",
                "cashOut 2", "in 135", "out 34", "expected 101");
        figures(drawer(book, t.base()), "opening 0", "received 490000", "changeGiven 91500", "refunded 141000",
                "cashIn 0", "cashOut 500", "in 490000", "out 233000", "expected 257000");
        figures(drawer(book, t.ugx()), "opening 0", "received 0", "changeGiven 0", "refunded 0", "cashIn 0",
                "cashOut 0", "in 0", "out 0", "expected 0");
        addsUp(t, book);

        JsonNode sale = book.get("transactions").get(2);
        assertThat(sale.get("invoiceId").asString()).isEqualTo(dollars);
        assertThat(sale.get("number").asString()).isEqualTo(okAs(t.b(), 200, "GET", "/pos/receipts/" + dollars, null)
                .get("documentNumber").asString());
        assertThat(book.get("transactions").get(8).get("invoiceId").asString()).as("a refund names its bill")
                .isEqualTo(dollars);
        JsonNode byHand = book.get("transactions").get(10);
        assertThat(byHand.get("reason").asString()).isEqualTo("By hand");
        assertThat(byHand.get("invoiceId").isNull()).isTrue();
        // the drawers are named, the company's own last
        assertThat(drawer(book, t.usd()).get("accountId").asString()).isEqualTo(t.usdDrawer());
        assertThat(drawer(book, t.usd()).get("own").asBoolean()).isFalse();
        JsonNode own = book.get("drawers").get(2);
        assertThat(own.get("own").asBoolean()).isTrue();
        assertThat(own.get("accountId").asString()).isEqualTo(t.baseDrawer());
        assertThat(own.get("accountName").asString()).startsWith("Cash Drawer - MC till");
    }

    @Test
    @DisplayName("a bill paid in parts, rounded cash and a tip: the change is what really went back")
    void partsRoundingAndTips() {
        Till t = nearest100("3750", "3800");
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        okAs(t.b(), 200, "PUT", "/credit-control/customers/" + t.customerId() + "/policy",
                Map.of("creditLimit", 1000000, "reason", "Buys on account"));
        String odd = onCredit(t, 100035);
        pays(t, odd, List.of(tender("cash", 60000)), null, true);
        pays(t, odd, List.of(tender("cash", 40000)), 50000, false);
        String round = onCredit(t, 39285);
        pays(t, round, List.of(tender("cash", 39300)), 40000, false);
        String even = onCredit(t, 39200);
        pays(t, even, List.of(tender("cash", 20000)), null, true);
        pays(t, even, List.of(tender("cash", 19200)), 20000, false);
        String halves = onCredit(t, 100000);
        pays(t, halves, List.of(tender("cash", 30000)), null, true);
        pays(t, halves, List.of(tender(t, t.usd(), 70000, 20)), null, false);

        Map<String, Object> tipped = sale(t, List.of(tender("cash", 100000)), null);
        tipped.put("amountTendered", 120000);
        tipped.put("tip", Map.of("amount", 5000, "method", "cash"));
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", tipped);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        Map<String, Object> both = bill(t, 120875, List.of(tender(t, t.usd(), 18750, 5), tender(t, null, 102100,
                110000)), null);
        both.put("tip", Map.of("amount", 5050, "method", "cash"));
        assertThat(moneyAs(t.b(), "POST", "/pos/checkout", both).status()).isEqualTo(200);
        refund(t, r.body().get("invoiceId").asString(), null);

        JsonNode book = book(t);
        assertThat(lines(t, book)).containsExactly(
                "sale · OWN +60000 = 60000",
                "sale · OWN +50000 -10000 = 100000",
                "sale · OWN +40000 -700 = 139300",
                "sale · OWN +20000 = 159300",
                "sale · OWN +20000 -800 = 178500",
                "sale · OWN +30000 = 208500",
                "sale · USD +20 = 20 · OWN -5000 = 203500",
                "sale · OWN +120000 -15000 = 308500",
                "sale · USD +5 = 25 · OWN +110000 -2900 = 415600",
                "refund · OWN -105000 = 310600");
        assertThat(drawerHolds(t)).isEqualByComparingTo("310600");
        addsUp(t, book);
    }

    String onCredit(Till t, int price) {
        Map<String, Object> body = bill(t, price, List.of(), null);
        body.remove("tenders");
        body.put("settleMode", "credit");
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body().get("invoiceId").asString();
    }

    void pays(Till t, String invoiceId, List<Map<String, Object>> tenders, Integer tendered, boolean part) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", t.sessionId());
        body.put("tenders", tenders);
        if (tendered != null) {
            body.put("amountTendered", tendered);
        }
        if (part) {
            body.put("allowPartial", true);
        }
        Res r = moneyAs(t.b(), "POST", "/pos/invoices/" + invoiceId + "/payments", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().get("settlementStatus").asString()).isEqualTo(part ? "partially_settled" : "settled");
    }

    /** The money of a receipt as its page lists it. */
    List<String> receipt(Till t, String invoiceId) {
        JsonNode view = okAs(t.b(), 200, "GET", "/pos/receipts/" + invoiceId, null);
        List<String> out = new ArrayList<>();
        for (JsonNode l : view.get("cashLines")) {
            out.add(l.get("kind").asString() + " " + named(t, l.get("currency").asString()) + " "
                    + l.get("amount").asString() + (l.has("rate") ? " @ " + l.get("rate").asString() + " = "
                    + l.get("value").asString() : "")
                    + (l.get("drawer").asBoolean() ? "" : " by " + l.get("label").asString()));
        }
        for (JsonNode c : view.get("cashTotals")) {
            out.add(named(t, c.get("currency").asString()) + ": " + c.get("in").asString() + " - "
                    + c.get("out").asString() + " = " + c.get("net").asString());
        }
        return out;
    }

    @Test
    @DisplayName("a receipt names the money that changed hands for it, currency by currency, refunds included")
    void theReceiptNamesTheMoney() {
        Till t = till();
        allowAllRefundPolicies(t);
        String wallet = namedWallet(t);
        String note = handed(t, List.of(tender("cash", 100000)), 150000).get("invoiceId").asString();
        assertThat(receipt(t, note)).containsExactly("received OWN 150000", "change OWN 50000",
                "OWN: 150000 - 50000 = 100000");
        String dollars = checkout(t, List.of(tender(t, t.usd(), 100000, 25)), null).get("invoiceId").asString();
        assertThat(receipt(t, dollars)).containsExactly("received USD 25 @ 4500 = 112500", "change OWN 12500",
                "USD: 25 - 0 = 25", "OWN: 0 - 12500 = -12500");
        String both = checkout(t, List.of(tender(t, null, 100000, 150000)), List.of(leg(t, t.usd(), 10),
                leg(t, t.base(), 4000))).get("invoiceId").asString();
        assertThat(receipt(t, both)).containsExactly("received OWN 150000", "change USD 10 @ 4600 = 46000",
                "change OWN 4000", "USD: 0 - 10 = -10", "OWN: 150000 - 4000 = 146000");
        String mixed = handed(t, List.of(mobile(wallet, 60000), tender("cash", 40000)), 110000).get("invoiceId")
                .asString();
        assertThat(receipt(t, mixed)).containsExactly("received OWN 50000", "received OWN 60000 by Wallet",
                "change OWN 10000", "OWN: 50000 - 10000 = 40000");
        // 10 of the 25 dollars left as change of the sale after it: 15 are there to go back, the rest is the company's
        refund(t, dollars, "tender_original");
        assertThat(receipt(t, dollars)).containsExactly("received USD 25 @ 4500 = 112500", "change OWN 12500",
                "refund USD 15 @ 4500 = 67500", "refund OWN 32500", "USD: 25 - 15 = 10", "OWN: 0 - 45000 = -45000");
    }

    @Test
    @DisplayName("the shift list, the day and the register state each currency: opening, expected, counted")
    void shiftListDayAndRegister() {
        Till t = till();
        baseSale(t);
        checkout(t, List.of(tender(t, t.usd(), 100000, 25)), null);
        move(t, "pay_in", t.usd(), 20, account(t.b().org(), "3100"), null);

        JsonNode register = okAs(t.b(), 200, "GET", "/cash-registers/" + t.registerId() + "/drawer-balance", null);
        List<String> holds = new ArrayList<>();
        register.get("drawers").forEach(d -> holds.add(named(t, d.get("currency").asString()) + " "
                + d.get("ledger").asString() + " " + d.get("own").asBoolean()));
        assertThat(holds).containsExactlyInAnyOrder("USD 45 false", "UGX 0 false", "OWN 87500 true");
        assertThat(register.get("drawers").get(2).get("accountName").asString()).startsWith("Cash Drawer - MC till");

        Map<String, Object> close = new LinkedHashMap<>();
        close.put("sessionId", t.sessionId());
        close.put("closingCounted", 87500);
        close.put("closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 44)));
        close.put("varianceReason", "One note short");
        Res closed = moneyAs(t.b(), "POST", "/cash-sessions/close", close);
        assertThat(closed.status()).as(closed.raw().body()).isEqualTo(200);
        Res next = moneyAs(t.b(), "POST", "/cash-sessions/open", Map.of("cashRegisterId", t.registerId(),
                "openingFloat", 87500));
        assertThat(next.status()).as(next.raw().body()).isEqualTo(200);

        JsonNode shifts = okAs(t.b(), 200, "GET", "/cash-sessions/history?registerId=" + t.registerId(), null)
                .get("data");
        assertThat(shifts).hasSize(2);
        for (JsonNode s : shifts) {
            JsonNode usd = in(s.get("currencies"), t.usd());
            boolean first = s.get("id").asString().equals(t.sessionId());
            assertThat(text(usd.get("openingFloat"))).isEqualTo(first ? "0" : "44");
            assertThat(text(usd.get("closingExpected"))).isEqualTo(first ? "45" : "?");
            assertThat(text(usd.get("closingCounted"))).isEqualTo(first ? "44" : "?");
            assertThat(text(usd.get("closingDifference"))).isEqualTo(first ? "-1" : "?");
        }

        JsonNode day = okAs(t.b(), 200, "GET", "/cash-sessions/report/daily?date=" + OrgDates.tradingDate(Instant.now(),
                ZoneOffset.UTC).atOffset(ZoneOffset.UTC).toLocalDate(), null);
        JsonNode mine = null;
        for (JsonNode s : day.get("sessions")) {
            mine = t.sessionId().equals(s.get("sessionId").asString()) ? s : mine;
        }
        assertThat(mine).as(day.toString()).isNotNull();
        JsonNode usd = in(mine.get("currencies"), t.usd());
        assertThat(List.of(text(usd.get("openingFloat")), text(usd.get("salesTotal")), text(usd.get("payInsTotal")),
                text(usd.get("payOutsTotal")), text(usd.get("refundsTotal")), text(usd.get("bankedAmount")),
                text(usd.get("expectedCash")), text(usd.get("actualCash")), text(usd.get("variance"))))
                .containsExactly("0", "25", "20", "0", "0", "0", "45", "44", "-1");

        JsonNode count = drawer(book(t), t.usd());
        assertThat(List.of(text(count.get("expected")), text(count.get("counted")), text(count.get("difference"))))
                .containsExactly("45", "44", "-1");
    }

    private static JsonNode in(JsonNode currencies, String currency) {
        for (JsonNode c : currencies) {
            if (currency.equals(c.get("currency").asString())) {
                return c;
            }
        }
        throw new AssertionError("no " + currency + " in " + currencies);
    }

    @Test
    @DisplayName("a cashier who closes blind sees the opening balances and what was moved by hand, not the takings")
    void blindCashier() {
        Till t = till();
        baseSale(t);
        checkout(t, List.of(tender(t, t.usd(), 100000, 25)), null);
        move(t, "pay_in", t.usd(), 20, account(t.b().org(), "3100"), null);
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        String role = UUID.randomUUID().toString();
        String[] permissions = {"pos:read", "cash_session:read", "cash_session:open"};
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, t.b().org(), "Cashier-" + role, permissions)
                .update();
        String email = "cashier-" + UUID.randomUUID() + "@blind.test";
        createUser(t.b().org(), email, "Some@12345", role);
        Books cashier = new Books(t.b().org(), t.b().code(), login(t.b().code(), email, "Some@12345"), null);

        JsonNode blind = okAs(cashier, 200, "GET", "/cash-sessions/" + t.sessionId() + "/movements", null);
        assertThat(lines(t, blind)).containsExactly("sale · OWN +? -? = ?", "sale · USD +? -? = ? · OWN +? -? = ?",
                "pay_in · USD +20 = ?");
        figures(drawer(blind, t.usd()), "opening 0", "received ?", "changeGiven ?", "refunded ?", "cashIn 20",
                "cashOut 0", "in ?", "out ?", "expected ?");
        JsonNode register = okAs(cashier, 200, "GET", "/cash-registers/" + t.registerId() + "/drawer-balance", null);
        register.get("drawers").forEach(d -> assertThat(d.get("ledger").isNull()).as(d.toString()).isTrue());
        JsonNode day = okAs(cashier, 200, "GET", "/cash-sessions/report/daily?date=" + OrgDates.tradingDate(
                Instant.now(), ZoneOffset.UTC).atOffset(ZoneOffset.UTC).toLocalDate(), null);
        JsonNode usd = in(day.get("sessions").get(0).get("currencies"), t.usd());
        assertThat(usd.get("salesTotal").isNull()).isTrue();
        assertThat(usd.get("expectedCash").isNull()).isTrue();
        assertThat(text(usd.get("payInsTotal"))).isEqualTo("20");
        // the closing form names what each drawer opened with, and nothing that tells what it should hold
        JsonNode closing = okAs(cashier, 200, "GET", "/cash-sessions/" + t.sessionId() + "/reconciliation", null);
        assertThat(closing.get("blind").asBoolean()).isTrue();
        JsonNode counts = in(closing.get("currencies"), t.usd());
        assertThat(text(counts.get("openingFloat"))).isEqualTo("0");
        for (String secret : List.of("cashCollected", "changeGiven", "payInsTotal", "expectedCash", "ledgerBalance")) {
            assertThat(counts.get(secret).isNull()).as(secret).isTrue();
        }
        // who may approve a difference sees it all
        assertThat(lines(t, book(t))).contains("sale · USD +25 = 25 · OWN -12500 = 87500");
    }

    @Test
    @DisplayName("a company with one currency: none of the answers has anything new")
    void oneCurrencyAnswersAsBefore() {
        Books b = freshBooks();
        String s = sfx();
        String register = okAs(b, 201, "POST", "/cash-registers", Map.of("code", "ONE-" + s, "name", "Till " + s))
                .get("id").asString();
        String product = okAs(b, 201, "POST", "/products", Map.of("code", "ONE-P-" + s, "name", "Meal " + s,
                "productType", "service", "salesPrice", 1000, "costPrice", 0)).get("id").asString();
        String customer = okAs(b, 201, "POST", "/partners", Map.of("code", "ONE-C-" + s, "name", "Guest " + s,
                "isCustomer", true)).get("id").asString();
        Res opened = moneyAs(b, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        String shift = opened.body().get("id").asString();
        Res sold = moneyAs(b, "POST", "/pos/checkout", Map.of("partnerId", customer, "cashSessionId", shift, "lines",
                List.of(Map.of("productId", product, "description", "Meal", "quantity", 1, "unitPrice", 1000)),
                "tenders", List.of(tender("cash", 1000)), "amountTendered", 1500));
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);

        JsonNode moves = okAs(b, 200, "GET", "/cash-sessions/" + shift + "/movements", null);
        assertThat(moves.get("movements")).hasSize(1);
        assertThat(moves.has("drawers") || moves.has("transactions") || moves.has("currencyMovements")).isFalse();
        assertThat(okAs(b, 200, "GET", "/cash-sessions/history?registerId=" + register, null).get("data").get(0)
                .has("currencies")).isFalse();
        assertThat(okAs(b, 200, "GET", "/cash-registers/" + register + "/drawer-balance", null).has("drawers"))
                .isFalse();
        JsonNode day = okAs(b, 200, "GET", "/cash-sessions/report/daily?date=" + OrgDates.tradingDate(Instant.now(),
                ZoneOffset.UTC).atOffset(ZoneOffset.UTC).toLocalDate(), null);
        assertThat(day.get("sessions").get(0).has("currencies")).isFalse();
        JsonNode receipt = okAs(b, 200, "GET", "/pos/receipts/" + sold.body().get("invoiceId").asString(), null);
        assertThat(receipt.has("cashLines") || receipt.has("cashTotals")).isFalse();
    }

    @Test
    @DisplayName("a shop whose cash never goes to a bank: its tills are offered no bank, everything else stays")
    void aShopWithoutABank() {
        Till t = till();
        cashAccount(t.b(), "bank", null);
        String safe = cashAccount(t.b(), "cash", null);
        String targets = "/cash-sessions/" + t.sessionId() + "/drop-targets";
        assertThat(okAs(t.b(), 200, "GET", "/pos/settings", null).get("tillBanking").asBoolean()).isTrue();
        assertThat(okAs(t.b(), 200, "GET", targets, null).get("banks")).isNotEmpty();

        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("tillBanking", false));
        assertThat(okAs(t.b(), 200, "GET", "/pos/settings", null).get("tillBanking").asBoolean()).isFalse();
        JsonNode without = okAs(t.b(), 200, "GET", targets, null);
        assertThat(without.get("banks")).isEmpty();
        List<String> safes = new ArrayList<>();
        without.get("safes").forEach(a -> safes.add(a.get("id").asString()));
        assertThat(safes).contains(safe);
        // another setting saved later does not switch it on again
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("sharedDrawer", true));
        assertThat(okAs(t.b(), 200, "GET", targets, null).get("banks")).isEmpty();
    }
}
