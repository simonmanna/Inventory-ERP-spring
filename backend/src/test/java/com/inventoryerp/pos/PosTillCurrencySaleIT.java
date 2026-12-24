package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 (MC-2): a till takes payment in other currencies, gives change in them and refunds them. Every test runs in
 * its own company with two till currencies: {@code usd} (buy 4,500, sell 4,600, whole notes) and {@code ugx} (buy 1.2,
 * sell 1.25). The numbers are the worked examples A, B and C of the ADR, proved to the unit.
 */
class PosTillCurrencySaleIT extends PosTillCurrencyFixtures {

    // ------------------------------------------------------------------ example A

    @Test
    @DisplayName("example A: 10 USD + 20,000 UGX + 40,000 cash pay a 100,000 bill; change 9,000")
    void threeCurrenciesIn() {
        Till t = till();
        JsonNode r = checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender(t, t.ugx(), 24000, 20000),
                tender(t, null, 31000, 40000)), null);
        assertThat(r.get("total").asInt()).isEqualTo(100000);
        assertThat(r.get("change").asInt()).isEqualTo(9000);
        assertThat(r.get("changeLines")).hasSize(1);
        assertThat(r.get("changeLines").get(0).get("currency").asString()).isEqualTo(t.base());
        assertThat(r.get("changeLines").get(0).get("amount").asInt()).isEqualTo(9000);
        assertThat(r.get("paymentIds")).hasSize(3);

        String usdPay = paymentIn(t, r, t.usd());
        Map<String, Object> p = payment(t, usdPay);
        assertThat(dec(p.get("amount"))).as("the payment stays in the company's currency").isEqualByComparingTo("45000");
        assertThat(dec(p.get("tenderAmount"))).isEqualByComparingTo("10");
        assertThat(dec(p.get("tenderRate"))).isEqualByComparingTo("4500");
        assertThat(p.get("tenderRateId")).isEqualTo(rateId(t, t.usd(), "buy"));
        assertThat(p.get("accountId")).isEqualTo(t.usdDrawer());
        List<Line> usd = journal(t, usdPay);
        balanced(usd);
        Line in = on(usd, t.usdDrawer(), true);
        assertThat(in.debit()).isEqualByComparingTo("10");
        assertThat(in.baseDebit()).isEqualByComparingTo("45000");
        assertThat(in.currency()).isEqualTo(t.usd());
        assertThat(currencyMoves(t, usdPay)).containsExactly("sale " + t.usd() + " 10 45000");

        String ugxPay = paymentIn(t, r, t.ugx());
        Line ugxIn = on(journal(t, ugxPay), t.ugxDrawer(), true);
        assertThat(ugxIn.debit()).isEqualByComparingTo("20000");
        assertThat(ugxIn.baseDebit()).isEqualByComparingTo("24000");

        String basePay = paymentIn(t, r, null);
        List<Line> base = journal(t, basePay);
        balanced(base);
        assertThat(on(base, t.baseDrawer(), true).baseDebit()).as("40,000 in, 9,000 change back")
                .isEqualByComparingTo("31000");
        assertThat(baseMoves(t)).containsExactly("sale 31000");

        Map<String, Object> inv = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"amountTendered\","
                + " \"amountResidual\", \"amountPaid\" FROM \"Invoice\" WHERE id = ?").param(r.get("invoiceId").asString())
                .query().singleRow());
        assertThat(dec(inv.get("amountTendered"))).as("the value handed over").isEqualByComparingTo("109000");
        assertThat(dec(inv.get("amountResidual"))).isEqualByComparingTo("0");
        assertThat(dec(inv.get("amountPaid"))).isEqualByComparingTo("100000");
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("10");
        assertThat(held(t, t.ugxDrawer())[0]).isEqualByComparingTo("20000");
        String receipt = r.get("receiptText").asString();
        assertThat(receipt).contains(t.usd() + " 10 @ 4,500:").contains(t.ugx() + " 20,000 @ 1.2:")
                .contains(t.base() + " 45,000").contains(t.base() + " 24,000");
        reconciles(t);
    }

    // ------------------------------------------------------------------ example B

    @Test
    @DisplayName("example B: 100 USD pay 100,000; change 76 USD at the sell rate + 400, the difference is an FX gain")
    void changeAtTheSellRate() {
        Till t = till();
        baseSale(t);
        JsonNode r = checkout(t, List.of(tender(t, t.usd(), 100000, 100)), List.of(leg(t, t.usd(), 76),
                leg(t, t.base(), 400)));
        assertThat(r.get("change").asInt()).as("the value of the change").isEqualTo(350000);
        assertThat(r.get("changeLines")).hasSize(2);
        JsonNode usdLeg = r.get("changeLines").get(0);
        assertThat(usdLeg.get("currency").asString()).isEqualTo(t.usd());
        assertThat(usdLeg.get("amount").asInt()).isEqualTo(76);
        assertThat(usdLeg.get("value").asInt()).isEqualTo(349600);
        assertThat(usdLeg.get("rate").asInt()).isEqualTo(4600);
        assertThat(r.get("changeLines").get(1).get("amount").asInt()).isEqualTo(400);
        // the drawer's trail lists the notes that came in before the change of the same sale: never below zero
        JsonNode trail = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/movements", null)
                .get("currencyMovements");
        assertThat(trail.get(0).get("movementType").asString()).isEqualTo("sale");
        assertThat(trail.get(0).get("runningTotal").asString()).isEqualTo("100");
        assertThat(trail.get(1).get("runningTotal").asString()).isEqualTo("24");

        String pay = r.get("paymentIds").get(0).asString();
        List<Line> lines = journal(t, pay);
        balanced(lines);
        assertThat(lines).hasSize(5);
        Line in = on(lines, t.usdDrawer(), true);
        assertThat(in.debit()).isEqualByComparingTo("100");
        assertThat(in.baseDebit()).isEqualByComparingTo("450000");
        Line out = on(lines, t.usdDrawer(), false);
        assertThat(out.credit()).isEqualByComparingTo("76");
        assertThat(out.baseCredit()).as("76 USD leave at the drawer's carrying value").isEqualByComparingTo("342000");
        assertThat(on(lines, mapped(t.b().org(), "fx_gain"), false).baseCredit()).as("76 × (4,600 − 4,500)")
                .isEqualByComparingTo("7600");
        assertThat(on(lines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("400");
        assertThat(lines.stream().filter(l -> !List.of(t.usdDrawer(), t.baseDrawer(), mapped(t.b().org(), "fx_gain"))
                .contains(l.account())).map(Line::baseCredit).reduce(BigDecimal.ZERO, BigDecimal::add))
                .as("the receivable is cleared for the bill").isEqualByComparingTo("100000");

        Map<String, Object> p = payment(t, pay);
        assertThat(dec(p.get("amount"))).isEqualByComparingTo("100000");
        assertThat(dec(p.get("fxAmount"))).isEqualByComparingTo("7600");
        assertThat(currencyMoves(t, pay)).containsExactly("sale " + t.usd() + " 100 450000",
                "change " + t.usd() + " 76 342000");
        assertThat(baseMoves(t)).containsExactly("sale 100000", "change 400");
        BigDecimal[] usd = held(t, t.usdDrawer());
        assertThat(usd[0]).isEqualByComparingTo("24");
        assertThat(usd[1]).isEqualByComparingTo("108000");
        List<Map<String, Object>> out2 = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT kind,"
                + " \"currencyCode\", amount, rate, \"baseAmount\", \"carryingAmount\" FROM \"PosCashOutLine\" WHERE"
                + " \"paymentId\" = ? ORDER BY \"baseAmount\" DESC").param(pay).query().listOfRows());
        assertThat(out2).hasSize(2);
        assertThat(dec(out2.get(0).get("baseAmount"))).isEqualByComparingTo("349600");
        assertThat(dec(out2.get(0).get("carryingAmount"))).isEqualByComparingTo("342000");
        assertThat(r.get("receiptText").asString()).contains(t.usd() + " 100 @ 4,500:").contains("Change:")
                .contains("  " + t.usd() + " 76 @ 4,600").contains("  " + t.base() + " 400");
        reconciles(t);
    }

    @Test
    @DisplayName("example B with one rate for both directions: 77 USD + 3,500, no exchange difference")
    void changeWithOneRate() {
        Till t = till();
        okAs(t.b(), 200, "PUT", "/pos/till-currencies/" + t.usd(), Map.of("rateMode", "single"));
        baseSale(t);
        JsonNode r = checkout(t, List.of(tender(t, t.usd(), 100000, 100)), List.of(leg(t, t.usd(), 77),
                leg(t, t.base(), 3500)));
        assertThat(r.get("change").asInt()).isEqualTo(350000);
        String pay = r.get("paymentIds").get(0).asString();
        List<Line> lines = journal(t, pay);
        balanced(lines);
        assertThat(lines).as("no gain or loss line").hasSize(4);
        assertThat(on(lines, t.usdDrawer(), false).baseCredit()).isEqualByComparingTo("346500");
        assertThat(dec(payment(t, pay).get("fxAmount"))).isEqualByComparingTo("0");
        reconciles(t);
    }

    @Test
    @DisplayName("cash in the company's currency, change in USD: the drawer must hold the notes")
    void changeInAnotherCurrencyFromBaseCash() {
        Till t = till();
        // 100,000 bill, 330,000 handed over, change 230,000 = 50 USD at 4,600
        assertThat(refused(t, 400, List.of(tender(t, null, 100000, 330000)), List.of(leg(t, t.usd(), 50))))
                .contains("The " + t.usd() + " drawer holds only 0; give the rest of the change in " + t.base());
        for (int i = 0; i < 3; i++) {
            checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        }
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("60");

        JsonNode r = checkout(t, List.of(tender(t, null, 100000, 330000)), List.of(leg(t, t.usd(), 50)));
        assertThat(r.get("change").asInt()).isEqualTo(230000);
        String pay = r.get("paymentIds").get(0).asString();
        List<Line> lines = journal(t, pay);
        balanced(lines);
        assertThat(on(lines, t.baseDrawer(), true).baseDebit()).as("all the cash handed over stays in the drawer")
                .isEqualByComparingTo("330000");
        Line out = on(lines, t.usdDrawer(), false);
        assertThat(out.credit()).isEqualByComparingTo("50");
        assertThat(out.baseCredit()).isEqualByComparingTo("225000");
        assertThat(on(lines, mapped(t.b().org(), "fx_gain"), false).baseCredit()).isEqualByComparingTo("5000");
        assertThat(payment(t, pay).get("tenderCurrencyId")).as("the tender was in the company's currency").isNull();
        assertThat(currencyMoves(t, pay)).containsExactly("change " + t.usd() + " 50 225000");
        assertThat(baseMoves(t)).endsWith("sale 330000");
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("10");
        reconciles(t);
    }

    @Test
    @DisplayName("a cashier who closes blind is not told what a drawer holds by a refused change; a supervisor is")
    void blindCashierIsNotToldWhatTheDrawerHolds() {
        Till t = till();
        okAs(t.b(), 200, "PATCH", "/pos/settings",
                Map.of("sharedDrawer", true, "capabilities", Map.of("blindClose", true)));
        String role = UUID.randomUUID().toString();
        String[] permissions = {"pos:checkout", "pos:read", "cash_session:read"};
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, ?, false, ?, now())")
                .params(role, t.b().org(), "Cashier-" + role, permissions).update();
        String email = "cashier-" + UUID.randomUUID() + "@blind.test";
        createUser(t.b().org(), email, "Some@12345", role);
        Books cashier = new Books(t.b().org(), t.b().code(), login(t.b().code(), email, "Some@12345"), null);

        // 100,000 bill, 330,000 handed over, change asked as 50 USD from an empty USD drawer
        Res blind = moneyAs(cashier, "POST", "/pos/checkout",
                sale(t, List.of(tender(t, null, 100000, 330000)), List.of(leg(t, t.usd(), 50))));
        assertThat(blind.status()).as(blind.raw().body()).isEqualTo(400);
        assertThat(blind.body().get("message").asString()).isEqualTo(
                "The " + t.usd() + " drawer does not hold that much; give the rest of the change in " + t.base());
        assertThat(refused(t, 400, List.of(tender(t, null, 100000, 330000)), List.of(leg(t, t.usd(), 50))))
                .as("the owner may approve a difference, so the drawer is not hidden from them")
                .contains("The " + t.usd() + " drawer holds only 0");

        // 25 USD (112,500) on a bill of 100,000: what the company's own drawer gave as change is part of its takings
        baseSale(t);
        checkout(t, List.of(tender(t, t.usd(), 100000, 25)), null);
        String view = "/cash-sessions/" + t.sessionId() + "/reconciliation";
        JsonNode hidden = okAs(cashier, 200, "GET", view, null).get("report").get("totals");
        assertThat(hidden.get("cashCollected").isNull()).isTrue();
        assertThat(hidden.get("changeForOtherCurrencies").isNull()).as(hidden.toString()).isTrue();
        assertThat(okAs(t.b(), 200, "GET", view, null).get("report").get("totals").get("changeForOtherCurrencies")
                .asString()).isEqualTo("12500");
    }

    // ------------------------------------------------------------------ refusals

    @Test
    @DisplayName("refused: change that does not add up, a tender worth less than it pays, too many decimals, an"
            + " over-paid mobile-money tender, a currency the till does not take, a register without that drawer")
    void refusals() {
        Till t = till();
        baseSale(t);
        assertThat(refused(t, 400, List.of(tender(t, t.usd(), 100000, 100)), List.of(leg(t, t.usd(), 76))))
                .contains("The change adds up to " + t.base() + " 349600; the change due is " + t.base() + " 350000");
        assertThat(refused(t, 400, List.of(tender(t, t.usd(), 100000, 100)), List.of(leg(t, t.usd(), 76),
                leg(t, t.usd(), 1)))).contains("Change names " + t.usd() + " twice");
        assertThat(refused(t, 400, List.of(tender(t, t.usd(), 100000, 10)), null))
                .contains(t.usd() + " 10 is worth " + t.base() + " 45000; it cannot pay " + t.base() + " 100000");
        assertThat(refused(t, 400, List.of(tender(t, t.usd(), 100000, new BigDecimal("25.123"))), null))
                .contains(t.usd() + " amounts take at most 2 decimals");
        assertThat(refused(t, 400, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)),
                List.of(leg(t, t.base(), 500)))).contains("No change is due for these tenders");

        String wallet = cashAccount(t.b(), "mobile_money", t.usd());
        Map<String, Object> mm = tender(t, t.usd(), 90000, 25);
        mm.put("method", "mobile_money");
        mm.put("accountId", wallet);
        assertThat(refused(t, 400, List.of(mm, tender("cash", 10000)), null))
                .contains("Only one tender may be more than what is owed, and it must be cash");
        Map<String, Object> card = tender(t, t.usd(), 90000, 20);
        card.put("method", "card");
        assertThat(refused(t, 400, List.of(card, tender("cash", 10000)), null)).contains("A card payment is taken in "
                + t.base() + " only");

        String other = testCurrency();
        Map<String, Object> unknown = tender("cash", 100000);
        unknown.put("tenderCurrency", other);
        unknown.put("tenderAmount", 50);
        unknown.put("rateId", UUID.randomUUID().toString());
        assertThat(refused(t, 400, List.of(unknown), null)).contains(other + " is not one of the company's till currencies");
        okAs(t.b(), 200, "PUT", "/pos/till-currencies/" + other, Map.of());
        tillRate(t.b(), other, "3000", "3100");
        assertThat(refused(t, 400, List.of(tender(t, other, 90000, 30), tender("cash", 10000)), null))
                .contains("has no " + other + " drawer");

        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"Payment\" WHERE"
                + " \"tenderCurrencyId\" IS NOT NULL").query(Long.class).single())).as("nothing was taken").isZero();
        assertThat(baseMoves(t)).containsExactly("sale 100000");
    }

    @Test
    @DisplayName("the rate changed after the till showed it: refused with a code, nothing written, then accepted")
    void rateChanged() {
        Till t = till();
        Map<String, Object> stale = tender(t, t.usd(), 90000, 20);
        tillRate(t.b(), t.usd(), "4600", "4700");
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", sale(t, List.of(stale, tender("cash", 10000)), null));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(409);
        assertThat(r.raw().body()).contains("The " + t.usd() + " rate has changed. Check the amount with the customer"
                + " again").contains("TILL_RATE_CHANGED");
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"Invoice\"")
                .query(Long.class).single())).as("no sale was written").isZero();
        // 20 USD are now worth 92,000
        JsonNode ok = checkout(t, List.of(tender(t, t.usd(), 92000, 20), tender("cash", 8000)), null);
        assertThat(dec(payment(t, paymentIn(t, ok, t.usd())).get("tenderRate"))).isEqualByComparingTo("4600");
        reconciles(t);
    }

    @Test
    @DisplayName("a refused sale leaves the request free: the answer says it may be sent again, on a counter sale and"
            + " on a saved order alike")
    void refusedSaleMayBeSentAgain() {
        Till t = till();
        // a saved order (the cafe till's way): the change asks for more of the company's currency than the drawer holds
        String orderId = okAs(t.b(), 201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", t.sessionId(), "lines", List.of(Map.of("productId", t.productId(), "description",
                        "Meal", "quantity", 1, "unitPrice", 100000)))).get("id").asString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", t.sessionId());
        body.put("tenders", List.of(tender(t, t.usd(), 100000, 100)));
        body.put("change", List.of(leg(t, t.usd(), 76), leg(t, t.base(), 400)));
        Res shortDrawer = moneyAs(t.b(), "POST", "/pos/orders/" + orderId + "/settle", body);
        assertThat(shortDrawer.status()).as(shortDrawer.raw().body()).isEqualTo(400);
        assertThat(shortDrawer.body().get("message").asString()).contains("does not hold enough " + t.base());
        assertThat(shortDrawer.body().get("safeToRetry").asBoolean()).as("nothing of the attempt was kept").isTrue();
        // a rate that is no longer the one in force
        tillRate(t.b(), t.usd(), "4550", "4650");
        Res oldRate = moneyAs(t.b(), "POST", "/pos/orders/" + orderId + "/settle", body);
        assertThat(oldRate.status()).as(oldRate.raw().body()).isEqualTo(409);
        assertThat(oldRate.body().get("code").asString()).isEqualTo("TILL_RATE_CHANGED");
        assertThat(oldRate.body().get("safeToRetry").asBoolean()).isTrue();
        // the cashier looks again and pays with what the drawer can give: 100 USD at 4,550, all change in USD and
        // the rest (455,000 - 100,000 - 76 x 4,650 = 1,600) from the cash of the sale before it
        baseSale(t);
        body.put("tenders", List.of(tender(t, t.usd(), 100000, 100)));
        body.put("change", List.of(leg(t, t.usd(), 76), leg(t, t.base(), 1600)));
        Res paid = moneyAs(t.b(), "POST", "/pos/orders/" + orderId + "/settle", body);
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        // a counter sale (the retail till's way) answers a refusal the same way
        Res counter = moneyAs(t.b(), "POST", "/pos/checkout", sale(t, List.of(tender(t, t.usd(), 100000, 100)),
                List.of(leg(t, t.base(), 355000 + 999999))));
        assertThat(counter.status()).as(counter.raw().body()).isEqualTo(400);
        assertThat(counter.body().get("safeToRetry").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a bank or mobile-money tender in another currency goes to an account held in it, and back to it")
    void mobileMoneyInAnotherCurrency() {
        Till t = till();
        String wallet = cashAccount(t.b(), "mobile_money", t.usd());
        Map<String, Object> mm = tender(t, t.usd(), 90000, 20);
        mm.put("method", "mobile_money");
        mm.remove("tenderAmount");
        assertThat(refused(t, 400, List.of(mm, tender("cash", 10000)), null))
                .contains("tenderAmount is required for a " + t.usd() + " tender");
        mm.put("tenderAmount", 20);
        assertThat(refused(t, 400, List.of(mm, tender("cash", 10000)), null))
                .contains("Select the " + t.usd() + " mobile money account for this payment");
        mm.put("accountId", cashAccount(t.b(), "mobile_money", null));
        assertThat(refused(t, 400, List.of(mm, tender("cash", 10000)), null)).contains("is not held in " + t.usd());
        mm.put("accountId", wallet);
        JsonNode r = checkout(t, List.of(mm, tender("cash", 10000)), null);
        String pay = paymentIn(t, r, t.usd());
        List<Line> lines = journal(t, pay);
        balanced(lines);
        Line in = on(lines, wallet, true);
        assertThat(in.debit()).isEqualByComparingTo("20");
        assertThat(in.baseDebit()).isEqualByComparingTo("90000");
        assertThat(currencyMoves(t, pay)).as("not drawer money").isEmpty();
        reconciles(t);

        // the default policy pays cash back in the company's currency; the wallet share still goes back to the wallet
        JsonNode back = refund(t, r.get("invoiceId").asString(), null);
        assertThat(back.get("amount").asInt()).isEqualTo(100000);
        assertThat(back.get("payoutLines")).hasSize(2);
        assertThat(back.get("payoutLines").get(0).get("currency").asString()).isEqualTo(t.usd());
        assertThat(back.get("payoutLines").get(0).get("amount").asInt()).isEqualTo(20);
        assertThat(back.get("payoutLines").get(1).get("amount").asInt()).isEqualTo(10000);
        assertThat(held(t, wallet)[0]).isEqualByComparingTo("0");
        assertThat(held(t, wallet)[1]).isEqualByComparingTo("0");
        assertThat(dec(payment(t, pay).get("tenderRefundedAmount"))).isEqualByComparingTo("20");
        reconciles(t);
    }

    @Test
    @DisplayName("a small item of a bill paid by transfer in another currency goes back as its smallest unit, not refused")
    void aSmallItemPaidByTransfer() {
        Till t = till();
        String wallet = cashAccount(t.b(), "mobile_money", t.usd());
        Map<String, Object> mm = tender(t, t.usd(), 90000, 20);
        mm.put("method", "mobile_money");
        mm.put("accountId", wallet);
        String bag = okAs(t.b(), 201, "POST", "/products", Map.of("code", "MC-BAG-" + sfx(), "name", "Bag",
                "productType", "service", "salesPrice", 10, "costPrice", 0)).get("id").asString();
        Map<String, Object> body = sale(t, List.of(mm, tender("cash", 10010)), null);
        body.put("lines", List.of(Map.of("productId", t.productId(), "description", "Meal", "quantity", 1, "unitPrice",
                100000), Map.of("productId", bag, "description", "Bag", "quantity", 1, "unitPrice", 10)));
        Res sold = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        String invoiceId = sold.body().get("invoiceId").asString();
        String lineId = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE"
                + " \"invoiceId\" = ? AND \"productId\" = ?").params(invoiceId, bag).query(String.class).single());
        // 9 of the 10 came in on the wallet: 0.002 at the rate of the payment
        Res back = moneyAs(t.b(), "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Not needed",
                "overrideById", t.b().ownerId(), "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId",
                t.sessionId(), "lines", List.of(Map.of("lineId", lineId, "quantity", 1))));
        assertThat(back.status()).as(back.raw().body()).isEqualTo(200);
        assertThat(back.body().get("amount").asInt()).isEqualTo(10);
        assertThat(held(t, wallet)[0]).isEqualByComparingTo("19.99");
        assertThat(held(t, wallet)[1]).as("still at the rate it came in at").isEqualByComparingTo("89955");
        reconciles(t);
        // the rest of it goes back to the cent
        assertThat(refund(t, invoiceId, null).get("amount").asInt()).isEqualTo(100000);
        assertThat(held(t, wallet)[0]).isEqualByComparingTo("0");
        assertThat(held(t, wallet)[1]).isEqualByComparingTo("0");
        reconciles(t);
    }

    @Test
    @DisplayName("parts of a transfer in another currency that are rounded down leave no cents behind with the last one")
    void aTransferGivenBackInParts() {
        Till t = till();
        String wallet = cashAccount(t.b(), "mobile_money", t.usd());
        Map<String, Object> mm = tender(t, t.usd(), 90000, 20);
        mm.put("method", "mobile_money");
        mm.put("accountId", wallet);
        String cup = okAs(t.b(), 201, "POST", "/products", Map.of("code", "MC-CUP-" + sfx(), "name", "Cup",
                "productType", "service", "salesPrice", 10000, "costPrice", 0)).get("id").asString();
        Map<String, Object> body = sale(t, List.of(mm), null);
        body.put("lines", List.of(Map.of("productId", cup, "description", "Cup", "quantity", 9, "unitPrice", 10000)));
        Res sold = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        String invoiceId = sold.body().get("invoiceId").asString();
        String lineId = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE"
                + " \"invoiceId\" = ? AND \"productId\" = ?").params(invoiceId, cup).query(String.class).single());
        for (int i = 1; i <= 9; i++) { // 10,000 are 2.22 at 4,500; nine of them 19.98
            Res back = moneyAs(t.b(), "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Broken",
                    "overrideById", t.b().ownerId(), "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId",
                    t.sessionId(), "lines", List.of(Map.of("lineId", lineId, "quantity", 1))));
            assertThat(back.status()).as(back.raw().body()).isEqualTo(200);
        }
        assertThat(held(t, wallet)[0]).isEqualByComparingTo("0");
        assertThat(held(t, wallet)[1]).isEqualByComparingTo("0");
        reconciles(t);
    }

    // ------------------------------------------------------------------ example C

    @Test
    @DisplayName("example C: a 100,000 sale paid with 25 USD is refunded under each pay-out policy after the rate moved")
    void refundPolicies() {
        Till t = till();
        baseSale(t);
        baseSale(t);
        List<JsonNode> sales = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            JsonNode s = checkout(t, List.of(tender(t, t.usd(), 100000, 25)), null);
            assertThat(s.get("change").asInt()).isEqualTo(12500);
            sales.add(s);
        }
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("75");
        // the returns screen is told which other currency the sale was paid in: it asks how the money goes back only then
        assertThat(okAs(t.b(), 200, "GET", "/returns/invoices/" + sales.get(0).get("invoiceId").asString(), null)
                .get("tenderCurrencies").get(0).asString()).isEqualTo(t.usd());
        tillRate(t.b(), t.usd(), "4700", "4800");

        Map<String, Object> notAllowed = new LinkedHashMap<>();
        notAllowed.put("reason", "Guest left");
        notAllowed.put("overrideById", t.b().ownerId());
        notAllowed.put("overridePin", PIN);
        notAllowed.put("stockDisposition", "no_return");
        notAllowed.put("cashSessionId", t.sessionId());
        notAllowed.put("refundPolicy", "tender_current");
        Res no = moneyAs(t.b(), "POST", "/pos/invoices/" + sales.get(0).get("invoiceId").asString() + "/refund",
                notAllowed);
        assertThat(no.status()).as(no.raw().body()).isEqualTo(400);
        assertThat(no.raw().body()).contains("Refund policy tender_current is not allowed for this company");
        allowAllRefundPolicies(t);

        // base currency at the original valuation (the default): 100,000, no exchange effect
        JsonNode base = refund(t, sales.get(0).get("invoiceId").asString(), null);
        assertThat(base.get("amount").asInt()).isEqualTo(100000);
        assertThat(base.has("payoutLines")).isFalse();
        String basePay = base.get("payments").get(0).get("paymentId").asString();
        List<Line> baseLines = journal(t, basePay);
        balanced(baseLines);
        assertThat(on(baseLines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("100000");
        assertThat(payment(t, sales.get(0).get("paymentIds").get(0).asString()).get("tenderRefundedAmount")).isNull();
        assertThat(held(t, t.usdDrawer())[0]).as("the USD stay in the drawer").isEqualByComparingTo("75");

        // original currency at the original rate: 22 USD + 1,000
        JsonNode orig = refund(t, sales.get(1).get("invoiceId").asString(), "tender_original");
        assertThat(orig.get("refundPolicy").asString()).isEqualTo("tender_original");
        assertThat(orig.get("payoutLines")).hasSize(2);
        assertThat(orig.get("payoutLines").get(0).get("currency").asString()).isEqualTo(t.usd());
        assertThat(orig.get("payoutLines").get(0).get("amount").asInt()).isEqualTo(22);
        assertThat(orig.get("payoutLines").get(0).get("value").asInt()).isEqualTo(99000);
        assertThat(orig.get("payoutLines").get(1).get("currency").asString()).isEqualTo(t.base());
        assertThat(orig.get("payoutLines").get(1).get("amount").asInt()).isEqualTo(1000);
        String origPay = orig.get("payments").get(0).get("paymentId").asString();
        List<Line> origLines = journal(t, origPay);
        balanced(origLines);
        assertThat(origLines).as("no exchange difference at the original rate").hasSize(3);
        Line usdOut = on(origLines, t.usdDrawer(), false);
        assertThat(usdOut.credit()).isEqualByComparingTo("22");
        assertThat(usdOut.baseCredit()).isEqualByComparingTo("99000");
        assertThat(on(origLines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("1000");
        assertThat(dec(payment(t, sales.get(1).get("paymentIds").get(0).asString()).get("tenderRefundedAmount")))
                .isEqualByComparingTo("22");
        assertThat(currencyMoves(t, origPay)).containsExactly("refund " + t.usd() + " 22 99000");

        // original currency at today's sell rate (4,800): 20 USD + 4,000; 20 USD carried at 90,000 settle 96,000
        JsonNode today = refund(t, sales.get(2).get("invoiceId").asString(), "tender_current");
        assertThat(today.get("payoutLines").get(0).get("amount").asInt()).isEqualTo(20);
        assertThat(today.get("payoutLines").get(0).get("value").asInt()).isEqualTo(96000);
        assertThat(today.get("payoutLines").get(1).get("amount").asInt()).isEqualTo(4000);
        String todayPay = today.get("payments").get(0).get("paymentId").asString();
        List<Line> todayLines = journal(t, todayPay);
        balanced(todayLines);
        assertThat(on(todayLines, t.usdDrawer(), false).baseCredit()).isEqualByComparingTo("90000");
        assertThat(on(todayLines, mapped(t.b().org(), "fx_gain"), false).baseCredit()).isEqualByComparingTo("6000");
        assertThat(on(todayLines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("4000");
        assertThat(dec(payment(t, todayPay).get("amount"))).as("the refund is worth what the invoice received")
                .isEqualByComparingTo("100000");

        BigDecimal[] usd = held(t, t.usdDrawer());
        assertThat(usd[0]).isEqualByComparingTo("33");
        assertThat(usd[1]).isEqualByComparingTo("148500");
        assertThat(baseMoves(t)).endsWith("refund 100000", "refund 1000", "refund 4000");
        reconciles(t);
    }

    @Test
    @DisplayName("no more goes back in a currency than was received in it; the rest in the company's currency")
    void refundCappedAtWhatWasReceived() {
        Till t = till();
        allowAllRefundPolicies(t);
        baseSale(t);
        JsonNode s = checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender("cash", 55000)), null);
        tillRate(t.b(), t.usd(), "3000", "3100");
        // 45,000 at 3,100 would be 14 USD; only 10 were received
        JsonNode back = refund(t, s.get("invoiceId").asString(), "tender_current");
        assertThat(back.get("payoutLines").get(0).get("amount").asInt()).isEqualTo(10);
        assertThat(back.get("payoutLines").get(0).get("value").asInt()).isEqualTo(31000);
        assertThat(back.get("payoutLines").get(1).get("amount").asInt()).as("14,000 + the 55,000 paid in cash")
                .isEqualTo(69000);
        String usdRefund = null;
        for (JsonNode p : back.get("payments")) {
            if (t.usdDrawer().equals(p.get("accountId").asString())) {
                usdRefund = p.get("paymentId").asString();
            }
        }
        List<Line> lines = journal(t, usdRefund);
        balanced(lines);
        assertThat(on(lines, t.usdDrawer(), false).baseCredit()).as("10 USD leave at what they were carried at")
                .isEqualByComparingTo("45000");
        assertThat(on(lines, mapped(t.b().org(), "fx_loss"), true).baseDebit()).isEqualByComparingTo("14000");
        assertThat(on(lines, t.baseDrawer(), false).baseCredit()).isEqualByComparingTo("14000");
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("0");
        assertThat(held(t, t.usdDrawer())[1]).isEqualByComparingTo("0");
        reconciles(t);
    }

    // ------------------------------------------------------------------ unchanged path, offline, switch

    @Test
    @DisplayName("a sale in the company's currency only posts what it posted before, however the request is shaped")
    void baseOnlySaleUnchanged() {
        Till t = till();
        Map<String, Object> legacy = sale(t, List.of(tender("cash", 100000)), null);
        legacy.put("amountTendered", 120000);
        Res first = moneyAs(t.b(), "POST", "/pos/checkout", legacy);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(200);
        assertThat(first.body().get("change").asInt()).isEqualTo(20000);
        assertThat(first.body().has("changeLines")).isFalse();
        JsonNode shaped = checkout(t, List.of(tender(t, null, 100000, 120000)), null);
        assertThat(shaped.get("change").asInt()).isEqualTo(20000);
        assertThat(shaped.has("changeLines")).isFalse();
        assertThat(okAs(t.b(), 200, "GET", "/returns/invoices/" + shaped.get("invoiceId").asString(), null)
                .has("tenderCurrencies")).isFalse();
        for (JsonNode r : List.of(first.body(), shaped)) {
            String pay = r.get("paymentIds").get(0).asString();
            List<Line> lines = journal(t, pay);
            assertThat(lines).hasSize(2);
            assertThat(on(lines, t.baseDrawer(), true).baseDebit()).isEqualByComparingTo("100000");
            assertThat(lines.get(0).currency()).as("no currency on the lines").isNull();
            Map<String, Object> p = payment(t, pay);
            assertThat(p.get("tenderCurrencyId")).isNull();
            assertThat(p.get("tenderAmount")).isNull();
            assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"amountTendered\" FROM"
                    + " \"Invoice\" WHERE id = ?").param(r.get("invoiceId").asString()).query(BigDecimal.class)
                    .single())).isEqualByComparingTo("120000");
            assertThat(r.get("receiptText").asString()).contains("Cash tendered:").doesNotContain("@");
        }
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT (SELECT count(*) FROM"
                + " \"PosCashOutLine\") + (SELECT count(*) FROM \"CashCurrencyMovement\")").query(Long.class).single()))
                .as("nothing of the currency side is written").isZero();
        assertThat(baseMoves(t)).containsExactly("sale 100000", "sale 100000");
        reconciles(t);
    }

    @Test
    @DisplayName("while the installation's switch is off a tender in another currency is refused; other sales go on")
    void switchedOff() {
        Till t = till();
        Map<String, Object> usd = tender(t, t.usd(), 90000, 20);
        gate.set(false);
        try {
            assertThat(refused(t, 409, List.of(usd, tender("cash", 10000)), null)).isNotBlank();
            baseSale(t);
        } finally {
            gate.set(true);
        }
        checkout(t, List.of(usd, tender("cash", 10000)), null);
        reconciles(t);
    }

    @Test
    @DisplayName("a sale made offline keeps the rate its till showed and is listed for review when it was not in force")
    void offlineSaleKeepsItsRate() {
        Till t = till();
        Map<String, Object> usd = tender(t, t.usd(), 100000, 25);
        String oldRate = (String) usd.get("rateId");
        tillRate(t.b(), t.usd(), "4700", "4800");
        Map<String, Object> body = sale(t, List.of(usd), null);
        Map<String, Object> result = new LinkedHashMap<>();
        TenantContext.run(TenantStore.user(t.b().org(), t.b().ownerId()), () -> result.putAll(
                OfflineReplay.run(() -> pos.checkout(body))));
        @SuppressWarnings("unchecked")
        String pay = ((List<String>) result.get("paymentIds")).getFirst();
        Map<String, Object> p = payment(t, pay);
        assertThat(dec(p.get("tenderRate"))).as("the rate the till used").isEqualByComparingTo("4500");
        assertThat(p.get("tenderRateId")).isEqualTo(oldRate);
        assertThat(p.get("tenderRateReview")).isEqualTo(Boolean.TRUE);
        List<Line> lines = journal(t, pay);
        balanced(lines);
        assertThat(on(lines, t.usdDrawer(), true).baseDebit()).isEqualByComparingTo("112500");
        assertThat(on(lines, t.baseDrawer(), false).baseCredit()).as("the change the cashier gave")
                .isEqualByComparingTo("12500");
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE"
                + " \"entityId\" = ? AND \"newValues\"::text LIKE '%offline_till_rate_variance%'")
                .param(result.get("invoiceId")).query(Long.class).single())).isEqualTo(1);

        // a sale replayed with the rate in force is not listed
        Map<String, Object> current = tender(t, t.usd(), 94000, 20);
        Map<String, Object> second = new LinkedHashMap<>();
        TenantContext.run(TenantStore.user(t.b().org(), t.b().ownerId()), () -> second.putAll(
                OfflineReplay.run(() -> pos.checkout(sale(t, List.of(current, tender("cash", 6000)), null)))));
        @SuppressWarnings("unchecked")
        List<String> ids = (List<String>) second.get("paymentIds");
        assertThat(ids.stream().map(id -> payment(t, id).get("tenderRateReview")).toList()).containsOnlyNulls();
    }
}
