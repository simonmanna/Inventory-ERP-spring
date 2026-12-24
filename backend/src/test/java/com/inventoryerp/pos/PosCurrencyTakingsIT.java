package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 section 17: the report of the money the tills take in other currencies. Every row follows from the one
 * before it and ends with what the ledger holds on the drawer's account that day; money that one of the two records
 * knows and the other does not is flagged.
 */
class PosCurrencyTakingsIT extends PosTillCurrencyFixtures {

    static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    /** It is noon at these companies, whatever the clock says while the test runs: the day of a till starts at 06:00. */
    @Override
    protected Books freshBooks() {
        Books b = super.freshBooks();
        int ahead = 12 - LocalTime.now(ZoneOffset.UTC).getHour();
        jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(ahead == 0 ? "UTC"
                : "Etc/GMT" + (ahead > 0 ? "-" : "+") + Math.abs(ahead), b.org()).update();
        return b;
    }

    JsonNode takings(Till t, LocalDate from, LocalDate to, String registerId) {
        return okAs(t.b(), 200, "GET", "/pos/reports/currency-takings?fromDate=" + from + "&toDate=" + to
                + (registerId == null ? "" : "&registerId=" + registerId), null);
    }

    /** All of the last two days. */
    JsonNode takings(Till t) {
        return takings(t, TODAY.minusDays(1), TODAY.plusDays(1), null);
    }

    static List<JsonNode> rows(JsonNode report, String ccy) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode r : report.get("rows")) {
            if (ccy.equals(r.get("currency").asString())) {
                out.add(r);
            }
        }
        return out;
    }

    static JsonNode only(JsonNode report, String ccy) {
        List<JsonNode> rows = rows(report, ccy);
        assertThat(rows).as(ccy + " in " + report).hasSize(1);
        return rows.getFirst();
    }

    static BigDecimal n(JsonNode row, String field) {
        return new BigDecimal(row.get(field).asString());
    }

    /** What was there, plus and minus the row, is what is there. */
    static void addsUp(JsonNode r) {
        assertThat(n(r, "opening").add(n(r, "taken")).subtract(n(r, "changeGiven")).subtract(n(r, "refunded"))
                .add(n(r, "cashIn")).subtract(n(r, "cashOut")).subtract(n(r, "banked")).add(n(r, "countDifference"))
                .add(n(r, "other"))).as("the row adds up: " + r).isEqualByComparingTo(n(r, "closing"));
    }

    static void figures(JsonNode row, String... fieldsAndValues) {
        Map<String, String> want = new LinkedHashMap<>();
        Map<String, String> got = new LinkedHashMap<>();
        for (int i = 0; i < fieldsAndValues.length; i += 2) {
            want.put(fieldsAndValues[i], fieldsAndValues[i + 1]);
            got.put(fieldsAndValues[i], row.get(fieldsAndValues[i]).asString());
        }
        assertThat(got).as(row.toString()).isEqualTo(want);
    }

    String manager(Books b, String pin) {
        String role = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur"
                + " ON ur.\"A\" = r.id WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId()).query(String.class).single());
        String email = "mgr-" + sfx() + "@" + b.code() + ".test";
        String id = createUser(b.org(), email, "Mgr@12345", role);
        assertThat(call("POST", "/pos/override/pin", Map.of("pin", pin), login(b.code(), email, "Mgr@12345")).status())
                .isEqualTo(201);
        return id;
    }

    void move(Till t, String type, int amount, String counterpart, String managerId) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("sessionId", t.sessionId(), "movementType", type,
                "currency", t.usd(), "amount", amount, "reason", "Shift cash " + type, "counterpartAccountId",
                counterpart));
        if (managerId != null) {
            body.put("approvedById", managerId);
            body.put("managerPin", "5678");
        }
        ok(moneyAs(t.b(), "POST", "/cash-sessions/movement", body));
    }

    void bank(Till t, String sessionId, int amount, String destination, Integer received) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("destinationAccountId", destination, "amount", amount,
                "bankName", "City Bank", "currency", t.usd()));
        if (received != null) {
            body.put("receivedAmount", received);
        }
        ok(moneyAs(t.b(), "POST", "/cash-sessions/" + sessionId + "/banking", body));
    }

    JsonNode ok(Res r) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    /** A till whose shift was opened yesterday at 20:00 and is open still. */
    Till sinceYesterday() {
        return till(Instant.now().minus(16, ChronoUnit.HOURS));
    }

    Map<String, Object> offline(Till t, Map<String, Object> body) {
        Map<String, Object> result = new LinkedHashMap<>();
        TenantContext.run(TenantStore.user(t.b().org(), t.b().ownerId()),
                () -> result.putAll(OfflineReplay.run(() -> pos.checkout(body))));
        return result;
    }

    // ------------------------------------------------------------------ what the rows say

    @Test
    @DisplayName("a day with every kind of movement: one row per currency that adds up to what the ledger holds")
    void everyKindOfMovement() {
        Till t = till();
        allowAllRefundPolicies(t);
        String org = t.b().org();
        String manager = manager(t.b(), "5678");
        assertThat(takings(t).get("rows")).as("nothing moved yet").isEmpty();
        // 10 USD + 20,000 UGX + 40,000 for 100,000; then 100 USD for 100,000 with 76 USD + 400 back, returned in USD
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender(t, t.ugx(), 24000, 20000),
                tender(t, null, 31000, 40000)), null);
        baseSale(t);
        JsonNode sale = checkout(t, List.of(tender(t, t.usd(), 100000, 100)), List.of(leg(t, t.usd(), 76),
                leg(t, t.base(), 400)));
        refund(t, sale.get("invoiceId").asString(), "tender_original");
        move(t, "pay_in", 50, account(org, "3100"), null);
        move(t, "pay_out", 5, account(org, "5200"), manager);
        bank(t, t.sessionId(), 10, cashAccount(t.b(), "bank", null), 46000);

        JsonNode open = takings(t);
        assertThat(open.get("baseCurrency").asString()).isEqualTo(t.base());
        JsonNode usd = only(open, t.usd());
        figures(usd, "date", TODAY.toString(), "registerId", t.registerId(), "opening", "0", "taken", "110",
                "takenValue", "495000", "changeGiven", "76", "refunded", "22", "cashIn", "50", "cashOut", "5",
                "banked", "10", "countDifference", "0", "other", "0", "closing", "47", "closingValue", "211500",
                "otherwise", "0");
        addsUp(usd);
        assertThat(usd.get("matches").asBoolean()).isTrue();
        assertThat(usd.get("problems")).isEmpty();
        assertThat(usd.get("registerName").asString()).contains("MC till");
        figures(only(open, t.ugx()), "taken", "20000", "takenValue", "24000", "closing", "20000", "closingValue",
                "24000");

        // counted 1 short, 6 more to the bank after the close, and the next shift finds 3 less than the drawer had
        ok(moneyAs(t.b(), "POST", "/cash-sessions/close", Map.of("sessionId", t.sessionId(), "closingCounted", 129600,
                "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 46), Map.of("currency", t.ugx(),
                        "counted", 20000)), "varianceReason", "One note short")));
        String usdBank = cashAccount(t.b(), "bank", t.usd());
        bank(t, t.sessionId(), 6, usdBank, null);
        String second = ok(moneyAs(t.b(), "POST", "/cash-sessions/open", Map.of("cashRegisterId", t.registerId(),
                "openingFloat", 129600, "autoAdjust", true, "adjustmentReason", "Three notes missing",
                "openingCurrencies", List.of(Map.of("currency", t.usd(), "amount", 37))))).get("id").asString();
        JsonNode closed = only(takings(t), t.usd());
        figures(closed, "banked", "16", "countDifference", "-4", "cashIn", "50", "closing", "37", "closingValue",
                "166500");
        addsUp(closed);
        assertThat(closed.get("matches").asBoolean()).as(closed.toString()).isTrue();

        // the float of the shift after that is topped up from a safe: money put in, no difference
        ok(moneyAs(t.b(), "POST", "/cash-sessions/close", Map.of("sessionId", second, "closingCounted", 129600,
                "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 37), Map.of("currency", t.ugx(),
                        "counted", 20000)))));
        ok(moneyAs(t.b(), "POST", "/cash-sessions/open", Map.of("cashRegisterId", t.registerId(), "openingFloat",
                129600, "openingCurrencies", List.of(Map.of("currency", t.usd(), "amount", 40, "sourceAccountId",
                usdBank)))));
        JsonNode third = takings(t);
        figures(only(third, t.usd()), "countDifference", "-4", "cashIn", "53", "closing", "40", "closingValue",
                "180000");
        addsUp(only(third, t.usd()));
        BigDecimal[] ledger = held(t, t.usdDrawer());
        for (JsonNode d : third.get("drawers")) {
            if (t.usd().equals(d.get("currency").asString())) {
                assertThat(n(d, "holds")).as("what is in the drawer now").isEqualByComparingTo(ledger[0]);
                assertThat(n(d, "value")).isEqualByComparingTo(ledger[1]);
            }
        }
        assertThat(third.get("drawers")).hasSize(2);
        assertThat(third.get("oldRates")).isEmpty();

        // one till only, another day, another company
        assertThat(takings(t, TODAY.minusDays(1), TODAY.plusDays(1), t.registerId()).get("rows")).hasSize(2);
        JsonNode other = takings(t, TODAY.minusDays(1), TODAY.plusDays(1), UUID.randomUUID().toString());
        assertThat(other.get("rows")).isEmpty();
        assertThat(other.get("drawers")).isEmpty();
        JsonNode before = takings(t, TODAY.minusDays(9), TODAY.minusDays(3), null);
        assertThat(before.get("rows")).isEmpty();
        assertThat(before.get("drawers")).as("what the drawers hold now is said for any days").hasSize(2);
        Till stranger = till();
        assertThat(takings(stranger).get("rows")).isEmpty();
    }

    @Test
    @DisplayName("each day starts with what the day before left; a sale made offline at an old rate is listed")
    void dayAfterDay() {
        Till t = sinceYesterday();
        Map<String, Object> usd = tender(t, t.usd(), 45000, 10);
        Map<String, Object> yesterday = sale(t, List.of(usd, tender("cash", 55000)), null);
        yesterday.put("occurredAt", TODAY.minusDays(1).atTime(LocalTime.NOON).toInstant(ZoneOffset.UTC).toString());
        offline(t, yesterday);
        String second = nextShift(t, 55000, 10);
        Map<String, Object> today = sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        today.put("cashSessionId", second);
        ok(moneyAs(t.b(), "POST", "/pos/checkout", today));

        List<JsonNode> both = rows(takings(t), t.usd());
        assertThat(both).hasSize(2);
        figures(both.get(0), "date", TODAY.toString(), "opening", "10", "taken", "20", "closing", "30");
        figures(both.get(1), "date", TODAY.minusDays(1).toString(), "opening", "0", "taken", "10", "closing", "10",
                "closingValue", "45000");
        both.forEach(PosCurrencyTakingsIT::addsUp);
        assertThat(both).allMatch(r -> r.get("matches").asBoolean());
        figures(only(takings(t, TODAY, TODAY.plusDays(1), null), t.usd()), "opening", "10", "closing", "30");
        JsonNode first = takings(t, TODAY.minusDays(1), TODAY.minusDays(1), null);
        figures(only(first, t.usd()), "opening", "0", "closing", "10");
        JsonNode drawers = first.get("drawers");
        assertThat(n(drawers.get(drawers.get(0).get("currency").asString().equals(t.usd()) ? 0 : 1), "holds"))
                .as("the drawers are shown as they are now").isEqualTo("30");

        // the rate moves to 4,700; a till that did not know it yet sold 10 USD at 4,500
        tillRate(t.b(), t.usd(), "4700", "4800");
        Map<String, Object> late = sale(t, List.of(usd, tender("cash", 55000)), null);
        late.put("cashSessionId", second);
        Map<String, Object> old = offline(t, late);
        JsonNode listed = null;
        for (JsonNode o : takings(t, TODAY, TODAY.plusDays(1), null).get("oldRates")) {
            if (old.get("invoiceId").equals(o.get("invoiceId").asString())) {
                listed = o;
            }
        }
        assertThat(listed).as("the sale is listed").isNotNull();
        figures(listed, "currency", t.usd(), "amount", "10", "rate", "4500", "rateInForce", "4700", "difference",
                "2000", "invoiceNumber", old.get("invoiceNumber").toString());
        assertThat(listed.get("registerName").asString()).contains("MC till");
    }

    @Test
    @DisplayName("dollars into a bank account are not in the drawer, and a refund takes them off again")
    void moneyThatIsNotInTheDrawer() {
        Till t = till();
        String account = cashAccount(t.b(), "bank", t.usd());
        Map<String, Object> card = tender(t, t.usd(), 22500, 5);
        card.put("method", "bank");
        card.put("accountId", account);
        JsonNode sale = checkout(t, List.of(card, tender("cash", 77500)), null);
        JsonNode row = only(takings(t), t.usd());
        figures(row, "taken", "0", "closing", "0", "otherwise", "5", "otherwiseValue", "22500");
        assertThat(row.get("matches").asBoolean()).isTrue();
        allowAllRefundPolicies(t);
        refund(t, sale.get("invoiceId").asString(), "tender_original");
        figures(only(takings(t), t.usd()), "otherwise", "0", "otherwiseValue", "0", "taken", "0", "refunded", "0");
    }

    @Test
    @DisplayName("a shift that runs past midnight is one day, whatever day its entries are dated")
    void aShiftPastMidnightIsOneDay() {
        Till t = sinceYesterday();
        LocalDate evening = TODAY.minusDays(1);
        // the journal dates these sales today, and the deposit and the count of the same shift yesterday
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender("cash", 55000)), null);
        checkout(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        String safe = cashAccount(t.b(), "bank", t.usd());
        bank(t, t.sessionId(), 25, safe, null);
        ok(moneyAs(t.b(), "POST", "/cash-sessions/close", Map.of("sessionId", t.sessionId(), "closingCounted", 65000,
                "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 4)), "varianceReason",
                "One note short")));
        assertThat(jdbc.sql("SELECT count(DISTINCT company_day(e.\"postingDate\", o.timezone)) FROM \"JournalLine\" l"
                        + " JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" JOIN \"Organization\" o ON o.id ="
                        + " e.\"organizationId\" WHERE l.\"accountId\" = ?").param(t.usdDrawer()).query(Integer.class)
                .single()).as("days in the ledger").isEqualTo(2);
        JsonNode row = only(takings(t), t.usd());
        figures(row, "date", evening.toString(), "opening", "0", "taken", "30", "banked", "25", "countDifference",
                "-1", "closing", "4", "matches", "true");
        assertThat(row.get("problems")).as(row.toString()).isEmpty();
        addsUp(row);
        assertThat(takings(t, TODAY, TODAY, null).get("rows")).as("nothing of it is of today").isEmpty();

        // what is brought to the bank after the close is a matter of the day it is brought
        bank(t, t.sessionId(), 4, safe, null);
        List<JsonNode> rows = rows(takings(t), t.usd());
        assertThat(rows).hasSize(2);
        figures(rows.get(0), "date", TODAY.toString(), "opening", "4", "banked", "4", "closing", "0");
        figures(rows.get(1), "date", evening.toString(), "closing", "4");
    }

    @Test
    @DisplayName("what has no shift counts on the day that starts at 06:00 on the company's clock")
    void withoutAShiftTheDayStartsAtSix() {
        Till t = till();
        ZoneId zone = ZoneId.of("Africa/Kampala");
        jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(zone.getId(), t.b().org()).update();
        LocalDate day = LocalDate.now(zone).minusDays(1);
        for (int[] at : new int[][] {{5, 59, 1}, {6, 1, 2}}) {
            byHand(t, day.atTime(at[0], at[1]).atZone(zone).toInstant(), at[2]);
        }
        List<JsonNode> rows = rows(takings(t, day.minusDays(1), day, null), t.usd());
        assertThat(rows).hasSize(2);
        figures(rows.get(0), "date", day.toString(), "opening", "1", "other", "2", "closing", "3");
        figures(rows.get(1), "date", day.minusDays(1).toString(), "opening", "0", "other", "1", "closing", "1");
    }

    /** Somebody books {@code amount} of the currency into the drawer's account by hand. */
    void byHand(Till t, Instant at, int amount) {
        inTenant(t.b().org(), t.b().ownerId(), () -> posting.post(PostingRequest.of("GEN", at, "By hand", "test",
                UUID.randomUUID().toString(), "test:" + UUID.randomUUID(), List.of(
                        PostingRequest.Line.debit(t.usdDrawer(), String.valueOf(amount * 4500), null)
                                .inCurrency(t.usd(), String.valueOf(amount)),
                        PostingRequest.Line.credit(account(t.b().org(), "3100"), String.valueOf(amount * 4500),
                                null)))));
    }

    /** The till's shift is counted without a difference and the next one opens today; its id. */
    String nextShift(Till t, int base, int usd) {
        ok(moneyAs(t.b(), "POST", "/cash-sessions/close", Map.of("sessionId", t.sessionId(), "closingCounted", base,
                "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", usd)))));
        return ok(moneyAs(t.b(), "POST", "/cash-sessions/open", Map.of("cashRegisterId", t.registerId(),
                "openingFloat", base))).get("id").asString();
    }

    // ------------------------------------------------------------------ who may see it

    /** Somebody of the till's company with these permissions only. */
    Books colleague(Till t, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, ?, false, ?, now())")
                .params(role, t.b().org(), "Colleague-" + role, permissions).update();
        String email = "colleague-" + UUID.randomUUID() + "@takings.test";
        String id = createUser(t.b().org(), email, "Some@12345", role);
        return new Books(t.b().org(), t.b().code(), login(t.b().code(), email, "Some@12345"), id);
    }

    static void nothingIn(JsonNode row, String... fields) {
        for (String f : fields) {
            assertThat(row.has(f)).as(f + " in " + row).isTrue();
            assertThat(row.get(f).isNull()).as(f + " in " + row).isTrue();
        }
    }

    @Test
    @DisplayName("a blind count stays blind: neither the takings of the open shift nor what its drawer holds")
    void aBlindCountStaysBlind() {
        Till t = sinceYesterday();
        // yesterday's shift took 10 USD and was counted; today's opened with them and took 20 more
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender("cash", 55000)), null);
        String second = nextShift(t, 55000, 10);
        Map<String, Object> later = sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        later.put("cashSessionId", second);
        ok(moneyAs(t.b(), "POST", "/pos/checkout", later));
        String days = "?fromDate=" + TODAY.minusDays(1) + "&toDate=" + TODAY.plusDays(1);
        Books cashier = colleague(t, "pos:reports", "pos:read");

        JsonNode told = okAs(cashier, 200, "GET", "/pos/reports/currency-takings" + days, null);
        figures(only(takings(t, TODAY, TODAY.plusDays(1), null), t.usd()), "taken", "20", "closing", "30");
        assertThat(told).as("without a blind count everybody with the report sees the same").isEqualTo(takings(t));

        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        JsonNode blind = okAs(cashier, 200, "GET", "/pos/reports/currency-takings" + days, null);
        List<JsonNode> rows = rows(blind, t.usd());
        assertThat(rows).hasSize(2);
        nothingIn(rows.get(0), "taken", "takenValue", "changeGiven", "refunded", "closing", "closingValue");
        figures(rows.get(0), "date", TODAY.toString(), "opening", "10", "cashIn", "0", "banked", "0", "blind", "true",
                "matches", "true");
        figures(rows.get(1), "date", TODAY.minusDays(1).toString(), "taken", "10", "closing", "10");
        assertThat(rows.get(1).has("blind")).as("a counted shift is no secret").isFalse();
        assertThat(blind.get("drawers")).hasSize(2);
        for (JsonNode d : blind.get("drawers")) {
            nothingIn(d, "holds", "value");
        }

        String check = "/pos/reports/currency-reconciliation";
        JsonNode checked = okAs(cashier, 200, "GET", check, null);
        assertThat(checked.get("ok").asBoolean()).as(checked.get("issues").toString()).isTrue();
        for (JsonNode d : checked.get("drawers")) {
            nothingIn(d, "ledger", "ledgerBySource", "movementsRecorded");
            assertThat(d.get("movementsTie").asBoolean()).isTrue();
        }
        for (JsonNode s : checked.get("shifts").get("rows")) {
            if (second.equals(s.get("cashSessionId").asString())) {
                nothingIn(s, "movements", "expected", "ledger");
            } else {
                assertThat(s.get("expected").isNull()).as(s.toString()).isFalse();
            }
        }

        // whoever may approve a difference counts with open eyes
        figures(only(takings(t, TODAY, TODAY.plusDays(1), null), t.usd()), "taken", "20", "closing", "30");
        assertThat(okAs(t.b(), 200, "GET", check, null).toString()).doesNotContain("\"blind\"");

        // something that does not agree is said, without the amounts
        inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("INSERT INTO \"CashCurrencyMovement\" (id,"
                        + " \"organizationId\", \"cashSessionId\", \"currencyCode\", \"accountId\", \"movementType\","
                        + " amount, \"baseAmount\", reason) VALUES (?, ?, ?, ?, ?, 'pay_in', 5, 22500, 'never posted')")
                .params(UUID.randomUUID().toString(), t.b().org(), second, t.usd(), t.usdDrawer()).update());
        JsonNode wrong = okAs(cashier, 200, "GET", check, null);
        assertThat(wrong.get("ok").asBoolean()).isFalse();
        assertThat(wrong.get("issues")).hasSize(2);
        assertThat(wrong.get("issues").get(0).asString()).endsWith(
                "its shift movements are not what their journal entries say");
        assertThat(wrong.get("issues").get(1).asString()).endsWith(
                "should hold another amount than the ledger holds");
        assertThat(okAs(t.b(), 200, "GET", check, null).get("issues").toString()).contains("add up to 35",
                "should hold 35, the ledger holds 30");
    }

    @Test
    @DisplayName("401 without a token, 403 without the right to read the reports")
    void theReportNeedsItsRight() {
        Till t = till();
        String route = "/pos/reports/currency-takings?fromDate=" + TODAY + "&toDate=" + TODAY;
        assertThat(call("GET", route, null, (String) null).status()).isEqualTo(401);
        assertThat(call("GET", route, null, colleague(t, "pos:checkout", "pos:read").token()).status()).isEqualTo(403);
    }

    // ------------------------------------------------------------------ what does not match

    @Test
    @DisplayName("a movement without its entry and an entry without a till are both flagged")
    void whatDoesNotMatch() {
        Till t = till();
        checkout(t, List.of(tender(t, t.usd(), 45000, 10), tender("cash", 55000)), null);
        assertThat(only(takings(t), t.usd()).get("matches").asBoolean()).isTrue();
        // somebody books 3 USD out of the drawer's account by hand
        inTenant(t.b().org(), t.b().ownerId(), () -> posting.post(PostingRequest.of("GEN", Instant.now(), "By hand",
                "test", UUID.randomUUID().toString(), "test:" + UUID.randomUUID(), List.of(
                        PostingRequest.Line.debit(account(t.b().org(), "5200"), "13500", null),
                        PostingRequest.Line.credit(t.usdDrawer(), "13500", null).inCurrency(t.usd(), "3")))));
        JsonNode byHand = only(takings(t), t.usd());
        figures(byHand, "taken", "10", "other", "-3", "closing", "7");
        addsUp(byHand);
        assertThat(byHand.get("matches").asBoolean()).isFalse();
        assertThat(byHand.get("problems").toString()).isEqualTo("[\"entry_without_till\"]");
        // and the till writes down 5 USD the ledger never heard of
        inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("INSERT INTO \"CashCurrencyMovement\" (id,"
                        + " \"organizationId\", \"cashSessionId\", \"currencyCode\", \"accountId\", \"movementType\","
                        + " amount, \"baseAmount\", reason) VALUES (?, ?, ?, ?, ?, 'pay_in', 5, 22500, 'never posted')")
                .params(UUID.randomUUID().toString(), t.b().org(), t.sessionId(), t.usd(), t.usdDrawer()).update());
        JsonNode broken = only(takings(t), t.usd());
        assertThat(broken.get("problems").toString()).contains("movements_differ").contains("entry_without_till");
        assertThat(broken.get("closing").asString()).as("the ledger is what counts").isEqualTo("7");
    }
}
