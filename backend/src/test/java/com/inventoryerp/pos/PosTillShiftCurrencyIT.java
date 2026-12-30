package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 (MC-3): a shift counts a drawer per currency. Each test runs in its own company (see
 * {@link PosTillCurrencyFixtures}); the sale used throughout is example A of the ADR: 10 USD + 20,000 UGX + 40,000 in
 * the company's currency for a 100,000 bill, which leaves 10 USD (45,000), 20,000 UGX (24,000) and 31,000 in the
 * drawers.
 */
class PosTillShiftCurrencyIT extends PosTillCurrencyFixtures {

    @Autowired
    CashSessionService sessions;

    void exampleA(Till t) {
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender(t, t.ugx(), 24000, 20000),
                tender(t, null, 31000, 40000)), null);
    }

    static Map<String, Object> count(String ccy, Object counted) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currency", ccy);
        m.put("counted", counted);
        return m;
    }

    Res close(Till t, String sessionId, Object baseCounted, List<Map<String, Object>> counts, String reason,
            Manager approver) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("closingCounted", baseCounted);
        if (counts != null) {
            body.put("closingCurrencies", counts);
        }
        if (reason != null) {
            body.put("varianceReason", reason);
        }
        if (approver != null) {
            body.put("approvedById", approver.id());
            body.put("managerPin", approver.pin());
        }
        return moneyAs(t.b(), "POST", "/cash-sessions/close", body);
    }

    void closed(Till t, String sessionId, Object baseCounted, List<Map<String, Object>> counts) {
        Res r = close(t, sessionId, baseCounted, counts, null, null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().get("status").asString()).isEqualTo("closed");
    }

    Res open(Till t, String registerId, Object baseFloat, Map<String, Object> more) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashRegisterId", registerId);
        body.put("openingFloat", baseFloat);
        if (more != null) {
            body.putAll(more);
        }
        return moneyAs(t.b(), "POST", "/cash-sessions/open", body);
    }

    String opened(Till t, String registerId, Object baseFloat, Map<String, Object> more) {
        Res r = open(t, registerId, baseFloat, more);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body().get("id").asString();
    }

    static Map<String, Object> declared(String ccy, Object amount, String sourceAccountId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currency", ccy);
        m.put("amount", amount);
        if (sourceAccountId != null) {
            m.put("sourceAccountId", sourceAccountId);
        }
        return m;
    }

    /** The drawer of {@code ccy} in the shift's reconciliation. */
    JsonNode drawer(Till t, String sessionId, String ccy) {
        JsonNode rec = okAs(t.b(), 200, "GET", "/cash-sessions/" + sessionId + "/reconciliation", null);
        assertThat(rec.get("currencies")).as("the shift lists its drawers of other currencies: " + rec).isNotNull();
        for (JsonNode d : rec.get("currencies")) {
            if (ccy.equals(d.get("currency").asString())) {
                return d;
            }
        }
        throw new AssertionError("no " + ccy + " drawer in " + rec.get("currencies"));
    }

    void reconciles(Till t, String sessionId) {
        JsonNode rec = okAs(t.b(), 200, "GET", "/cash-sessions/" + sessionId + "/reconciliation", null);
        assertThat(rec.get("issues")).as("the shift reconciles: " + rec.get("issues")).isEmpty();
    }

    Map<String, Object> row(Till t, String sessionId, String ccy) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"openingFloat\", \"closingExpected\","
                + " \"closingCounted\", \"closingDifference\", \"closingDifferenceBase\", \"varianceJournalEntryId\""
                + " FROM \"CashSessionCurrency\" WHERE \"cashSessionId\" = ? AND \"currencyCode\" = ?")
                .params(sessionId, ccy).query().singleRow());
    }

    /** The lines of the entries a source posted, as {@code account debit|credit amountInCurrency baseValue}. */
    List<Line> entries(Till t, String sourceType, String sourceId) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT l.\"accountId\", l.debit, l.credit,"
                        + " l.\"baseDebit\", l.\"baseCredit\", l.\"currencyId\" FROM \"JournalLine\" l JOIN"
                        + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"sourceType\" = ? AND"
                        + " e.\"sourceId\" = ? ORDER BY e.\"createdAt\", l.\"lineNumber\"")
                .params(sourceType, sourceId).query((rs, n) -> new Line(rs.getString(1), rs.getBigDecimal(2),
                        rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getString(6))).list());
    }

    /** Debits less credits of an account, in the company's currency. */
    BigDecimal net(Till t, String account) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT coalesce(sum(l.\"baseDebit\" -"
                        + " l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id ="
                        + " l.\"journalEntryId\" WHERE l.\"accountId\" = ? AND e.status = 'posted'").param(account)
                .query(BigDecimal.class).single());
    }

    Res move(Till t, String sessionId, String type, String ccy, Object amount, String counterpart, Manager approver) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("movementType", type);
        body.put("currency", ccy);
        body.put("amount", amount);
        body.put("reason", "Shift cash " + type);
        body.put("counterpartAccountId", counterpart);
        if (approver != null) {
            body.put("approvedById", approver.id());
            body.put("managerPin", approver.pin());
        }
        return moneyAs(t.b(), "POST", "/cash-sessions/movement", body);
    }

    void moved(Till t, String type, String ccy, Object amount, String counterpart, Manager approver) {
        Res r = move(t, t.sessionId(), type, ccy, amount, counterpart, approver);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }

    Res bank(Till t, String sessionId, String ccy, Object amount, String destination, Object received) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("destinationAccountId", destination);
        body.put("amount", amount);
        body.put("bankName", "City Bank");
        body.put("currency", ccy);
        if (received != null) {
            body.put("receivedAmount", received);
        }
        return moneyAs(t.b(), "POST", "/cash-sessions/" + sessionId + "/banking", body);
    }

    void holds(Till t, String account, String amount, String value) {
        BigDecimal[] h = held(t, account);
        assertThat(h[0]).as("amount held").isEqualByComparingTo(amount);
        assertThat(h[1]).as("carrying value").isEqualByComparingTo(value);
    }

    // ------------------------------------------------------------------ close

    @Test
    @DisplayName("a shift is closed with a count per currency; each over or short is posted at the carrying value")
    void countsEachDrawerAtClose() {
        Till t = till();
        exampleA(t);
        JsonNode usd = drawer(t, t.sessionId(), t.usd());
        assertThat(usd.get("openingFloat").asString()).isEqualTo("0");
        assertThat(usd.get("cashCollected").asString()).isEqualTo("10");
        assertThat(usd.get("expectedCash").asString()).isEqualTo("10");
        assertThat(usd.get("ledgerBalance").asString()).isEqualTo("10");
        assertThat(usd.get("carryingValue").asString()).isEqualTo("45000");
        assertThat(drawer(t, t.sessionId(), t.ugx()).get("expectedCash").asString()).isEqualTo("20000");
        JsonNode expected = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/expected", null);
        assertThat(expected.get("expectedCash").asString()).isEqualTo("31000");
        assertThat(expected.get("currencies").get(t.usd()).asString()).isEqualTo("10");

        Res uncounted = close(t, t.sessionId(), 31000, null, null, null);
        assertThat(uncounted.status()).as(uncounted.raw().body()).isEqualTo(400);
        assertThat(uncounted.body().get("code").asString()).isEqualTo("CURRENCY_NOT_COUNTED");
        List<String> missing = new ArrayList<>();
        uncounted.body().get("currencies").forEach(c -> missing.add(c.asString()));
        assertThat(missing).containsExactlyInAnyOrder(t.usd(), t.ugx());

        List<Map<String, Object>> counts = List.of(count(t.usd(), 9), count(t.ugx(), 20100));
        Res noReason = close(t, t.sessionId(), 31000, counts, null, null);
        assertThat(noReason.status()).as(noReason.raw().body()).isEqualTo(400);
        assertThat(noReason.body().get("code").asString()).isEqualTo("CASH_VARIANCE_REASON_REQUIRED");

        Res done = close(t, t.sessionId(), 31000, counts, "One note short, coins over", null);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);
        assertThat(done.body().get("status").asString()).isEqualTo("closed");
        assertThat(done.body().get("varianceStatus").asString()).as("4,620 in all: below the approval threshold")
                .isEqualTo("pending_review");
        // the answer states each drawer of another currency, so the till shows the result of the whole count
        Map<String, JsonNode> answered = new LinkedHashMap<>();
        done.body().get("currencies").forEach(c -> answered.put(c.get("currency").asString(), c));
        assertThat(answered.keySet()).containsExactlyInAnyOrder(t.usd(), t.ugx());
        assertThat(new BigDecimal(answered.get(t.usd()).get("expected").asString())).isEqualByComparingTo("10");
        assertThat(new BigDecimal(answered.get(t.usd()).get("counted").asString())).isEqualByComparingTo("9");
        assertThat(new BigDecimal(answered.get(t.usd()).get("difference").asString())).isEqualByComparingTo("-1");
        assertThat(new BigDecimal(answered.get(t.ugx()).get("difference").asString())).isEqualByComparingTo("100");

        Map<String, Object> usdRow = row(t, t.sessionId(), t.usd());
        assertThat(dec(usdRow.get("closingExpected"))).isEqualByComparingTo("10");
        assertThat(dec(usdRow.get("closingCounted"))).isEqualByComparingTo("9");
        assertThat(dec(usdRow.get("closingDifference"))).isEqualByComparingTo("-1");
        assertThat(dec(usdRow.get("closingDifferenceBase"))).as("1 USD short at its carrying rate 4,500")
                .isEqualByComparingTo("-4500");
        assertThat(usdRow.get("varianceJournalEntryId")).isNotNull();
        Map<String, Object> ugxRow = row(t, t.sessionId(), t.ugx());
        assertThat(dec(ugxRow.get("closingDifference"))).isEqualByComparingTo("100");
        assertThat(dec(ugxRow.get("closingDifferenceBase"))).as("100 UGX over at its carrying rate 1.2")
                .isEqualByComparingTo("120");

        String shortOver = mapped(t.b().org(), "cash_short_over");
        List<Line> posted = entries(t, "cash_session_variance", t.sessionId());
        balanced(posted);
        Line usdOut = on(posted, t.usdDrawer(), false);
        assertThat(usdOut.credit()).isEqualByComparingTo("1");
        assertThat(usdOut.baseCredit()).isEqualByComparingTo("4500");
        assertThat(usdOut.currency()).isEqualTo(t.usd());
        Line ugxIn = on(posted, t.ugxDrawer(), true);
        assertThat(ugxIn.debit()).isEqualByComparingTo("100");
        assertThat(ugxIn.baseDebit()).isEqualByComparingTo("120");
        assertThat(net(t, shortOver)).as("short 4,500 less over 120").isEqualByComparingTo("4380");
        holds(t, t.usdDrawer(), "9", "40500");
        holds(t, t.ugxDrawer(), "20100", "24120");

        JsonNode z = okAs(t.b(), 200, "GET", "/pos/reports/z-report/" + t.sessionId(), null).get("reportData");
        assertThat(z.get("currencies")).as("the Z report keeps each drawer").hasSize(2);
        for (JsonNode d : z.get("currencies")) {
            if (t.usd().equals(d.get("currency").asString())) {
                assertThat(d.get("closingCounted").asString()).isEqualTo("9");
                assertThat(d.get("closingDifference").asString()).isEqualTo("-1");
                assertThat(d.get("ledgerBalance").asString()).isEqualTo("9");
            }
        }
        // a count is evidence: it cannot be changed afterwards
        String changed = inTenant(t.b().org(), t.b().ownerId(), () -> {
            try {
                jdbc.sql("UPDATE \"CashSessionCurrency\" SET \"closingCounted\" = 10, \"closingDifference\" = 0 WHERE"
                        + " \"cashSessionId\" = ? AND \"currencyCode\" = ?").params(t.sessionId(), t.usd()).update();
                return "changed";
            } catch (RuntimeException e) {
                return String.valueOf(e.getMessage());
            }
        });
        assertThat(changed).contains("cannot be changed");
    }

    @Test
    @DisplayName("the approval threshold looks at the differences of all currencies together")
    void manySmallDifferencesNeedApproval() {
        Till t = till();
        exampleA(t);
        // 3 USD short = 13,500 and 6,000 UGX over = 7,200: each below 20,000, the net (6,300) too; together 20,700
        List<Map<String, Object>> counts = List.of(count(t.usd(), 7), count(t.ugx(), 26000));
        Res alone = close(t, t.sessionId(), 31000, counts, "Mixed-up notes", null);
        assertThat(alone.status()).as(alone.raw().body()).isEqualTo(400);
        assertThat(alone.body().get("code").asString()).isEqualTo("MANAGER_APPROVAL_REQUIRED");
        Res approved = close(t, t.sessionId(), 31000, counts, "Mixed-up notes", manager(t.b(), "5678"));
        assertThat(approved.status()).as(approved.raw().body()).isEqualTo(200);
        assertThat(approved.body().get("varianceStatus").asString()).isEqualTo("approved");
        holds(t, t.usdDrawer(), "7", "31500");
        holds(t, t.ugxDrawer(), "26000", "31200");
    }

    @Test
    @DisplayName("the company sets from which cash difference a manager must approve; an amount of 0 is refused")
    void theCompanySetsTheCashDifferenceLimit() {
        Till t = till();
        exampleA(t);
        String key = "cash.varianceApprovalThreshold";
        assertThat(okAs(t.b(), 200, "GET", "/settings/effective?group=accounting", null).toString()).contains(key);
        for (Object wrong : List.of(0, -5, "")) {
            assertThat(okAs(t.b(), 400, "PUT", "/settings/" + key, Map.of("value", wrong)).get("message").asString())
                    .isEqualTo("The cash difference that needs a manager must be an amount above 0");
        }
        okAs(t.b(), 200, "PUT", "/settings/" + key, Map.of("value", 4000));
        // 1 USD short = 4,500: below the default of 20,000, above the company's own 4,000
        List<Map<String, Object>> counts = List.of(count(t.usd(), 9), count(t.ugx(), 20000));
        Res alone = close(t, t.sessionId(), 31000, counts, "One note short", null);
        assertThat(alone.status()).as(alone.raw().body()).isEqualTo(400);
        assertThat(alone.body().get("code").asString()).isEqualTo("MANAGER_APPROVAL_REQUIRED");
        okAs(t.b(), 200, "PUT", "/settings/" + key, Map.of("value", 5000));
        Res below = close(t, t.sessionId(), 31000, counts, "One note short", null);
        assertThat(below.status()).as(below.raw().body()).isEqualTo(200);
        assertThat(below.body().get("varianceStatus").asString()).isEqualTo("pending_review");
    }

    @Test
    @DisplayName("a difference in another currency alone is listed, reviewed and only then final, like one in shillings")
    void aDifferenceInDollarsIsReviewed() {
        Till t = till();
        exampleA(t);
        Res done = close(t, t.sessionId(), 31000, List.of(count(t.usd(), 9), count(t.ugx(), 20000)), "One note short", null);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);
        assertThat(new BigDecimal(done.body().get("closingDifference").asString())).isEqualByComparingTo("0");
        assertThat(done.body().get("varianceStatus").asString()).isEqualTo("pending_review");

        String email = jdbc.sql("SELECT email FROM \"User\" WHERE id = ?").param(manager(t.b(), "5678").id())
                .query(String.class).single();
        String token = login(t.b().code(), email, "Mgr@12345");
        String path = "/cash-sessions/" + t.sessionId();
        Res early = call("PATCH", path + "/reconcile", Map.of(), token);
        assertThat(early.status()).as(early.raw().body()).isEqualTo(400);
        assertThat(early.body().get("message").asString()).contains("unresolved variance");
        Res review = call("PATCH", path + "/variance", Map.of("reason", "Found in the safe", "status", "approved"), token);
        assertThat(review.status()).as(review.raw().body()).isEqualTo(200);
        assertThat(review.body().get("varianceStatus").asString()).isEqualTo("approved");
        goodsAreBooked(t);
        Res last = call("PATCH", path + "/reconcile", Map.of(), token);
        assertThat(last.status()).as(last.raw().body()).isEqualTo(200);
        assertThat(last.body().get("status").asString()).isEqualTo("reconciled");
    }

    // ------------------------------------------------------------------ open

    @Test
    @DisplayName("the next shift opens with what the drawers hold; a count that differs is posted with a reason")
    void nextShiftOpensWithWhatTheDrawersHold() {
        Till t = till();
        exampleA(t);
        closed(t, t.sessionId(), 31000, List.of(count(t.usd(), 10), count(t.ugx(), 20000)));
        assertThat(entries(t, "cash_session_variance", t.sessionId())).as("counts equal: nothing posted").isEmpty();

        // a till that knows nothing of other currencies opens as before: each drawer starts with its ledger balance
        String second = opened(t, t.registerId(), 31000, null);
        assertThat(dec(row(t, second, t.usd()).get("openingFloat"))).isEqualByComparingTo("10");
        assertThat(dec(row(t, second, t.ugx()).get("openingFloat"))).isEqualByComparingTo("20000");
        JsonNode view = okAs(t.b(), 200, "GET", "/pos/till-currencies?cashRegisterId=" + t.registerId()
                + "&cashSessionId=" + second, null);
        assertThat(view.get("blind").asBoolean()).isFalse();
        assertThat(view.get("baseCurrency").get("drawerHolds").asString()).isEqualTo("31000");
        for (JsonNode c : view.get("currencies")) {
            assertThat(c.get("drawerHolds").asString()).isEqualTo(t.usd().equals(c.get("currencyCode").asString())
                    ? "10" : "20000");
        }
        reconciles(t, second);
        closed(t, second, 31000, List.of(count(t.usd(), 10), count(t.ugx(), 20000)));

        Res above = open(t, t.registerId(), 31000, Map.of("openingCurrencies", List.of(declared(t.usd(), 12, null))));
        assertThat(above.status()).as(above.raw().body()).isEqualTo(400);
        assertThat(above.body().get("message").asString()).contains("Choose the account the added " + t.usd());
        Res below = open(t, t.registerId(), 31000, Map.of("openingCurrencies", List.of(declared(t.usd(), 8, null))));
        assertThat(below.status()).as(below.raw().body()).isEqualTo(400);
        assertThat(below.body().get("message").asString()).contains("count is below the drawer ledger");
        Res unexplained = open(t, t.registerId(), 31000, Map.of("autoAdjust", true, "openingCurrencies",
                List.of(declared(t.usd(), 8, null))));
        assertThat(unexplained.status()).as(unexplained.raw().body()).isEqualTo(400);
        assertThat(unexplained.body().get("code").asString()).isEqualTo("OPENING_SHORTAGE_REASON_REQUIRED");
        assertThat(unexplained.body().get("currencies").get(0).get("currency").asString()).isEqualTo(t.usd());
        assertThat(unexplained.body().get("currencies").get(0).get("shortage").asString()).isEqualTo("2");
        Res unknown = open(t, t.registerId(), 31000, Map.of("openingCurrencies", List.of(declared("ZZZ", 1, null))));
        assertThat(unknown.status()).as(unknown.raw().body()).isEqualTo(400);
        assertThat(unknown.body().get("message").asString()).contains("has no ZZZ drawer");

        // 2 USD missing (out at the carrying rate 4,500) and 500 UGX more than the ledger (in at the buy rate 1.2)
        String clearing = mapped(t.b().org(), "cash_clearing");
        BigDecimal before = net(t, clearing);
        String third = opened(t, t.registerId(), 31000, Map.of("autoAdjust", true, "adjustmentReason",
                "Two notes kept in the safe overnight", "openingCurrencies", List.of(declared(t.usd(), 8, null),
                        declared(t.ugx(), 20500, null))));
        holds(t, t.usdDrawer(), "8", "36000");
        holds(t, t.ugxDrawer(), "20500", "24600");
        assertThat(net(t, clearing).subtract(before)).as("9,000 out of the drawer, 600 into it")
                .isEqualByComparingTo("8400");
        assertThat(dec(row(t, third, t.usd()).get("openingFloat"))).isEqualByComparingTo("8");
        assertThat(drawer(t, third, t.ugx()).get("expectedCash").asString()).isEqualTo("20500");
        reconciles(t, third);
    }

    // ------------------------------------------------------------------ movements and banking

    @Test
    @DisplayName("pay-in, pay-out, adjustment and banking of a drawer of another currency")
    void movementsAndBanking() {
        Till t = till();
        Manager m = manager(t.b(), "5678");
        String org = t.b().org();
        String usdSafe = cashAccount(t.b(), "cash", t.usd());
        String usdBank = cashAccount(t.b(), "bank", t.usd());
        String ugxBank = cashAccount(t.b(), "bank", t.ugx());
        String baseBank = cashAccount(t.b(), "bank", null);

        moved(t, "pay_in", t.usd(), 100, account(org, "3100"), null);
        holds(t, t.usdDrawer(), "100", "450000");
        Res unapproved = move(t, t.sessionId(), "pay_out", t.usd(), 30, usdSafe, null);
        assertThat(unapproved.status()).as(unapproved.raw().body()).isEqualTo(400);
        assertThat(unapproved.body().get("code").asString()).isEqualTo("MANAGER_APPROVAL_REQUIRED");
        moved(t, "pay_out", t.usd(), 30, usdSafe, m);
        holds(t, t.usdDrawer(), "70", "315000");
        holds(t, usdSafe, "30", "135000");
        Res tooMuch = move(t, t.sessionId(), "pay_out", t.usd(), 500, usdSafe, m);
        assertThat(tooMuch.status()).as(tooMuch.raw().body()).isEqualTo(400);
        assertThat(tooMuch.body().get("message").asString()).contains("does not contain enough cash");
        Res exchange = move(t, t.sessionId(), "pay_out", t.usd(), 5, baseBank, m);
        assertThat(exchange.status()).as(exchange.raw().body()).isEqualTo(400);
        assertThat(exchange.body().get("message").asString()).contains("is not held in " + t.usd());
        Res cents = move(t, t.sessionId(), "pay_in", t.usd(), new BigDecimal("1.005"), account(org, "3100"), null);
        assertThat(cents.status()).as(cents.raw().body()).isEqualTo(400);
        moved(t, "pay_out", t.usd(), 10, account(org, "5200"), m);
        moved(t, "adjustment", t.usd(), -2, mapped(org, "cash_short_over"), m);
        holds(t, t.usdDrawer(), "58", "261000");

        JsonNode usd = drawer(t, t.sessionId(), t.usd());
        assertThat(usd.get("payInsTotal").asString()).isEqualTo("100");
        assertThat(usd.get("payOutsTotal").asString()).isEqualTo("40");
        assertThat(usd.get("adjustments").asString()).isEqualTo("-2");
        assertThat(usd.get("expectedCash").asString()).isEqualTo("58");
        JsonNode moves = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/movements", null);
        assertThat(moves.get("movements")).as("the drawer of the company's currency did not move").isEmpty();
        assertThat(moves.get("currencyMovements")).hasSize(4);
        assertThat(moves.get("currencyMovements").get(3).get("runningTotal").asString()).isEqualTo("58");

        // banking: into a bank held in the same currency the money just moves
        Res same = bank(t, t.sessionId(), t.usd(), 20, usdBank, null);
        assertThat(same.status()).as(same.raw().body()).isEqualTo(200);
        assertThat(same.body().get("carryingValue").asString()).isEqualTo("90000");
        holds(t, t.usdDrawer(), "38", "171000");
        holds(t, usdBank, "20", "90000");
        // into a bank in the company's currency it is an exchange: the bank says what it credited
        Res unstated = bank(t, t.sessionId(), t.usd(), 10, baseBank, null);
        assertThat(unstated.status()).as(unstated.raw().body()).isEqualTo(400);
        assertThat(unstated.body().get("message").asString()).contains("State what the bank credited");
        BigDecimal gainBefore = net(t, mapped(org, "fx_gain"));
        Res exchanged = bank(t, t.sessionId(), t.usd(), 10, baseBank, 46000);
        assertThat(exchanged.status()).as(exchanged.raw().body()).isEqualTo(200);
        assertThat(exchanged.body().get("fxAmount").asString()).isEqualTo("1000");
        assertThat(net(t, baseBank)).isEqualByComparingTo("46000");
        assertThat(gainBefore.subtract(net(t, mapped(org, "fx_gain")))).as("46,000 received for 45,000 carried")
                .isEqualByComparingTo("1000");
        holds(t, t.usdDrawer(), "28", "126000");
        Res third = bank(t, t.sessionId(), t.usd(), 5, ugxBank, null);
        assertThat(third.status()).as(third.raw().body()).isEqualTo(400);
        assertThat(third.body().get("message").asString()).contains("is held in " + t.ugx());
        Res over = bank(t, t.sessionId(), t.usd(), 29, usdBank, null);
        assertThat(over.status()).as(over.raw().body()).isEqualTo(400);
        assertThat(over.body().get("message").asString()).contains("exceeds the " + t.usd() + " on hand 28");
        assertThat(drawer(t, t.sessionId(), t.usd()).get("expectedCash").asString()).isEqualTo("28");
        reconciles(t, t.sessionId());

        // treasury cannot move a drawer's money behind the shift's back
        Res behind = moneyAs(t.b(), "POST", "/treasury/transfer", Map.of("fromAccountId", t.usdDrawer(),
                "toAccountId", usdSafe, "amount", 5, "date", LocalDate.now(ZoneOffset.UTC).toString()));
        assertThat(behind.status()).as(behind.raw().body()).isEqualTo(400);
        assertThat(behind.body().get("message").asString()).contains("cannot use the drawer account of register");

        closed(t, t.sessionId(), 0, List.of(count(t.usd(), 28)));
        // the float of the next shift is topped up from the safe: a move within the currency, at the safe's value
        Res wrongSource = open(t, t.registerId(), 0, Map.of("openingCurrencies", List.of(declared(t.usd(), 48,
                baseBank))));
        assertThat(wrongSource.status()).as(wrongSource.raw().body()).isEqualTo(400);
        assertThat(wrongSource.body().get("message").asString()).contains("held in " + t.usd());
        String second = opened(t, t.registerId(), 0, Map.of("openingCurrencies", List.of(declared(t.usd(), 48,
                usdSafe))));
        holds(t, t.usdDrawer(), "48", "216000");
        holds(t, usdSafe, "10", "45000");
        reconciles(t, second);
        closed(t, second, 0, List.of(count(t.usd(), 48)));
        // banked after the close, from the closed shift
        Res late = bank(t, second, t.usd(), 8, usdBank, null);
        assertThat(late.status()).as(late.raw().body()).isEqualTo(200);
        holds(t, t.usdDrawer(), "40", "180000");
        assertThat(entries(t, "cash_session_banking", second)).hasSize(2);
    }

    // ------------------------------------------------------------------ what the till's dialogs read

    @Test
    @DisplayName("the till's dialogs are told of each drawer, safe and payment mode held in another currency")
    void dialogsAreToldOfEachCurrency() {
        Till t = till();
        String usdSafe = cashAccount(t.b(), "cash", t.usd());
        String baseSafe = cashAccount(t.b(), "cash", null);
        String wallet = cashAccount(t.b(), "mobile_money", t.usd());
        String baseWallet = cashAccount(t.b(), "mobile_money", null);
        okAs(t.b(), 201, "POST", "/accounts/pos-payment-methods", Map.of("code", "USDMM" + sfx(), "label", "Dollar wallet",
                "kind", "mobile_money", "accountId", wallet));
        okAs(t.b(), 201, "POST", "/accounts/pos-payment-methods", Map.of("code", "MM" + sfx(), "label", "Wallet", "kind",
                "mobile_money", "accountId", baseWallet));
        exampleA(t);

        // before a shift: what each drawer of the register holds, in its own currency
        JsonNode balance = okAs(t.b(), 200, "GET", "/cash-registers/" + t.registerId() + "/drawer-balance", null);
        Map<String, JsonNode> drawers = new LinkedHashMap<>();
        balance.get("currencies").forEach(c -> drawers.put(c.get("currencyCode").asString(), c));
        assertThat(drawers.keySet()).containsExactlyInAnyOrder(t.usd(), t.ugx());
        assertThat(drawers.get(t.usd()).get("ledger").asString()).isEqualTo("10");
        assertThat(drawers.get(t.usd()).get("accountId").asString()).isEqualTo(t.usdDrawer());
        assertThat(drawers.get(t.usd()).get("decimals").asInt()).isEqualTo(2);
        assertThat(drawers.get(t.ugx()).get("ledger").asString()).isEqualTo("20000");

        // in a shift: the currencies it keeps a drawer in, and which safe is held in which
        JsonNode targets = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/drop-targets", null);
        List<String> shiftCurrencies = new ArrayList<>();
        targets.get("currencies").forEach(c -> shiftCurrencies.add(c.get("currency").asString()));
        assertThat(shiftCurrencies).containsExactlyInAnyOrder(t.usd(), t.ugx());
        Map<String, JsonNode> safes = new LinkedHashMap<>();
        targets.get("safes").forEach(a -> safes.put(a.get("id").asString(), a));
        assertThat(safes.get(usdSafe).get("currencyId").asString()).isEqualTo(t.usd());
        assertThat(safes.get(baseSafe).has("currencyId")).as("a safe in the company's currency answers as before").isFalse();

        // the open-shift screen: an account held in another currency says so, so that it is not offered as the
        // source of a float in the company's currency
        Map<String, JsonNode> sources = new LinkedHashMap<>();
        okAs(t.b(), 200, "GET", "/pos/payment-accounts", null).forEach(a -> sources.put(a.get("id").asString(), a));
        assertThat(sources.get(usdSafe).get("currencyId").asString()).isEqualTo(t.usd());
        assertThat(sources.get(t.usdDrawer()).get("currencyId").asString()).isEqualTo(t.usd());
        assertThat(sources.get(baseSafe).has("currencyId")).isFalse();
        assertThat(safes).as("a drawer of another currency is not a safe").doesNotContainKeys(t.usdDrawer(), t.ugxDrawer());

        // the payment modes: only the one whose account is held in another currency names it
        Map<String, JsonNode> modes = new LinkedHashMap<>();
        okAs(t.b(), 200, "GET", "/pos/payment-methods", null).forEach(m -> modes.put(m.get("label").asString(), m));
        assertThat(modes.get("Dollar wallet").get("accountCurrency").asString()).isEqualTo(t.usd());
        assertThat(modes.get("Wallet").has("accountCurrency")).isFalse();
        JsonNode configured = okAs(t.b(), 200, "GET", "/accounts/pos-payment-methods", null);
        configured.forEach(m -> assertThat(m.has("accountCurrency")).as(m.get("label").asString())
                .isEqualTo("Dollar wallet".equals(m.get("label").asString())));

        // the close of the shift asks what the wallet in the company's currency shows, not the one held in another
        // currency: what its provider shows is in that currency (it is reconciled in Cash and Banks)
        Res unchecked = close(t, t.sessionId(), 0, null, null, null);
        assertThat(unchecked.status()).as(unchecked.raw().body()).isEqualTo(400);
        assertThat(unchecked.body().get("message").asString()).contains("Enter closing balances for: Wallet (or");

        // a register without a drawer of another currency answers as it always did
        String plain = okAs(t.b(), 201, "POST", "/cash-registers", Map.of("code", "PL-" + sfx(), "name", "Plain till"))
                .get("id").asString();
        assertThat(okAs(t.b(), 200, "GET", "/cash-registers/" + plain + "/drawer-balance", null).has("currencies"))
                .isFalse();
    }

    // ------------------------------------------------------------------ handover

    @Test
    @DisplayName("a handover counts every drawer and gives each to the incoming cashier")
    void handoverCarriesEveryDrawer() {
        Till t = till();
        exampleA(t);
        Manager approver = manager(t.b(), "5678");
        Manager incoming = manager(t.b(), "8765");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashRegisterId", t.registerId());
        body.put("closingCounted", 31000);
        body.put("incomingUserId", incoming.id());
        body.put("incomingPin", incoming.pin());
        body.put("approvedById", approver.id());
        body.put("managerPin", approver.pin());
        Res uncounted = moneyAs(t.b(), "POST", "/pos/shift/handover", body);
        assertThat(uncounted.status()).as(uncounted.raw().body()).isEqualTo(400);
        assertThat(uncounted.body().get("code").asString()).isEqualTo("CURRENCY_NOT_COUNTED");
        body.put("closingCurrencies", List.of(count(t.usd(), 10), count(t.ugx(), 19900)));
        body.put("varianceReason", "One coin roll short");
        Res done = moneyAs(t.b(), "POST", "/pos/shift/handover", body);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);
        assertThat(done.body().get("currencies")).hasSize(2);
        String incomingSession = done.body().get("incomingSessionId").asString();
        assertThat(dec(row(t, incomingSession, t.usd()).get("openingFloat"))).isEqualByComparingTo("10");
        assertThat(dec(row(t, incomingSession, t.ugx()).get("openingFloat"))).as("what the outgoing cashier counted")
                .isEqualByComparingTo("19900");
        holds(t, t.ugxDrawer(), "19900", "23880");
        assertThat(dec(row(t, t.sessionId(), t.ugx()).get("closingDifferenceBase"))).isEqualByComparingTo("-120");
        reconciles(t, incomingSession);
    }

    // ------------------------------------------------------------------ drawers named late, offline close

    @Test
    @DisplayName("a drawer named after the shift opened is counted from its first movement; a drawer has one register")
    void drawerNamedAfterTheShiftOpened() {
        Till t = till();
        closed(t, t.sessionId(), 0, null);
        String s = sfx();
        String registerId = okAs(t.b(), 201, "POST", "/cash-registers", Map.of("code", "MC2-" + s, "name",
                "Second till " + s)).get("id").asString();
        String sessionId = opened(t, registerId, 0, null);
        Res shared = as(t.b(), "PUT", "/pos/till-currencies/" + t.usd() + "/drawers/" + registerId,
                Map.of("accountId", t.usdDrawer()));
        assertThat(shared.status()).as(shared.raw().body()).isEqualTo(400);
        assertThat(shared.body().get("message").asString()).contains("is already the drawer of register");
        String usdDrawer = cashAccount(t.b(), "cash", t.usd());
        okAs(t.b(), 200, "PUT", "/pos/till-currencies/" + t.usd() + "/drawers/" + registerId,
                Map.of("accountId", usdDrawer));
        String baseDrawer = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT coalesce(s.\"drawerAccountId\","
                + " r.\"defaultAccountId\") FROM \"CashSession\" s JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\""
                + " WHERE s.id = ?").param(sessionId).query(String.class).single());
        Till second = new Till(t.b(), t.base(), t.usd(), t.ugx(), usdDrawer, null, baseDrawer, registerId, sessionId,
                t.productId(), t.customerId());
        baseSale(second);
        // example B: 100 USD in and 76 USD out in one entry
        checkout(second, List.of(tender(second, t.usd(), 100000, 100)), List.of(leg(second, t.usd(), 76),
                leg(second, t.base(), 400)));
        assertThat(dec(row(second, sessionId, t.usd()).get("openingFloat"))).as("the drawer was empty before the shift")
                .isEqualByComparingTo("0");
        JsonNode usd = drawer(second, sessionId, t.usd());
        assertThat(usd.get("cashCollected").asString()).isEqualTo("100");
        assertThat(usd.get("changeGiven").asString()).isEqualTo("76");
        assertThat(usd.get("expectedCash").asString()).isEqualTo("24");
        assertThat(usd.get("ledgerBalance").asString()).isEqualTo("24");
        reconciles(second, sessionId);
        closed(second, sessionId, 99600, List.of(count(t.usd(), 24)));
    }

    @Test
    @DisplayName("a close made offline without counts is not refused: the drawers stay for the next shift")
    void offlineCloseWithoutCounts() {
        Till t = till();
        exampleA(t);
        Map<String, Object> closedOffline = TenantContext.run(TenantStore.user(t.b().org(), t.b().ownerId()),
                () -> OfflineReplay.run(() -> sessions.close(new CashSessionService.CloseInput(null, null, null,
                        new BigDecimal("31000"), null, null, null, null, null, null, null, null, null, t.sessionId(),
                        null), false)));
        assertThat(String.valueOf(closedOffline.get("status"))).isEqualTo("closed");
        assertThat(row(t, t.sessionId(), t.usd()).get("closingCounted")).as("not counted").isNull();
        holds(t, t.usdDrawer(), "10", "45000");
        String next = opened(t, t.registerId(), 31000, null);
        assertThat(dec(row(t, next, t.usd()).get("openingFloat"))).isEqualByComparingTo("10");
        reconciles(t, next);
    }
}
