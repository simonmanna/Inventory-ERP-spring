package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Bank and cash readiness (2026-12-22): a reconciliation is proved as of its statement day, statement lines are never
 * dropped or doubled, money movements carry their kind, and changes to bank details leave a trail.
 */
class BankCashReadinessIT extends AccountingFixtures {

    static String daysAgo(int n) {
        return LocalDate.now().minusDays(n).toString();
    }

    String bankCode(Books b) {
        return mappedCode(b.org(), "default_bank");
    }

    String bank(Books b) {
        return account(b.org(), bankCode(b));
    }

    static Map<String, Object> st(String day, String ref, String text, Object amount) {
        Map<String, Object> m = new HashMap<>(Map.of("postedAt", day, "description", text, "amount", amount));
        if (ref != null) {
            m.put("externalRef", ref);
        }
        return m;
    }

    JsonNode importLines(Books b, List<Map<String, Object>> lines) {
        return okAs(b, 200, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank(b), "currencyCode",
                baseCurrency(b.org()), "lines", lines));
    }

    int autoMatch(Books b) {
        return okAs(b, 200, "POST", "/bank-reconciliation/match?bankAccountId=" + bank(b), Map.of("dateToleranceDays",
                5)).get("matched").asInt();
    }

    JsonNode statement(Books b, String asOf, int closing, String extra) {
        return okAs(b, 200, "GET", "/bank-reconciliation/statement?bankAccountId=" + bank(b) + "&asOf=" + asOf
                + "&closingBalance=" + closing + extra, null);
    }

    static BigDecimal dec(JsonNode n, String field) {
        return new BigDecimal(n.get(field).asString());
    }

    // ------------------------------------------------------------------ the proof is as of the statement day

    @Test
    @DisplayName("a book item the bank shows after the statement day is outstanding on that day, though it is matched")
    void clearedLaterIsOutstanding() {
        Books b = freshBooks();
        postJe(b, daysAgo(6), List.of(JeLine.dr(bankCode(b), 1000), JeLine.cr("3100", 1000)));
        postJe(b, daysAgo(5), List.of(JeLine.dr(accountCodeOfCategory(b.org(), "operating_expense"), 80),
                JeLine.cr(bankCode(b), 80)));
        importLines(b, List.of(st(daysAgo(6), "IN", "Capital", 1000), st(daysAgo(3), "CHQ", "Cheque 7", -80)));
        assertThat(autoMatch(b)).isEqualTo(2);
        // on day −4 the bank still held 1000: the cheque was written on day −5 and cleared on day −3
        JsonNode s = statement(b, daysAgo(4), 1000, "");
        assertThat(dec(s, "ledgerBalance")).isEqualByComparingTo("920");
        assertThat(dec(s, "outstandingBook")).isEqualByComparingTo("-80");
        assertThat(s.get("reconciled").asBoolean()).isTrue();
        assertThat(statement(b, daysAgo(3), 920, "").get("reconciled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a statement line whose book entry is dated after the statement day is unrecorded on that day")
    void bookedLaterIsUnrecorded() {
        Books b = freshBooks();
        postJe(b, daysAgo(3), List.of(JeLine.dr(bankCode(b), 250), JeLine.cr("3100", 250)));
        importLines(b, List.of(st(daysAgo(5), "EARLY", "Transfer in", 250)));
        assertThat(autoMatch(b)).isEqualTo(1);
        JsonNode s = statement(b, daysAgo(4), 250, "");
        assertThat(dec(s, "ledgerBalance")).isEqualByComparingTo("0");
        assertThat(dec(s, "unrecordedStatement")).isEqualByComparingTo("250");
        assertThat(s.get("reconciled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a reconciliation cannot be locked for a day that has not come: it would freeze the bank until then")
    void futureLockRefused() {
        Books b = freshBooks();
        Res r = as(b, "POST", "/bank-reconciliation/statement", Map.of("bankAccountId", bank(b), "asOf",
                LocalDate.now().plusDays(3).toString(), "closingBalance", 0));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).contains("future");
    }

    @Test
    @DisplayName("a transfer on its way is stated in transit; the sign-off proves with it and keeps it in the audit trail")
    void inTransitLedgerLine() {
        Books b = freshBooks();
        postJe(b, daysAgo(6), List.of(JeLine.dr(bankCode(b), 1000), JeLine.cr("3100", 1000)));
        String entry = postJe(b, daysAgo(4), List.of(JeLine.dr(bankCode(b), 200), JeLine.cr("3100", 200)));
        importLines(b, List.of(st(daysAgo(6), "IN", "Capital", 1000)));
        autoMatch(b);
        assertThat(statement(b, daysAgo(4), 1000, "").get("reconciled").asBoolean()).isFalse();
        JsonNode items = okAs(b, 200, "GET", "/bank-reconciliation/ledger-items?bankAccountId=" + bank(b) + "&asOf="
                + daysAgo(4), null).get("data");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("journalEntryId").asString()).isEqualTo(entry);
        String id = items.get(0).get("id").asString();
        JsonNode s = statement(b, daysAgo(4), 1000, "&inTransitLineIds=" + id);
        assertThat(dec(s, "inTransit")).isEqualByComparingTo("200");
        assertThat(s.get("reconciled").asBoolean()).isTrue();
        // an entry after the statement day is not in the ledger balance, so it cannot be in transit on it
        assertThat(as(b, "GET", "/bank-reconciliation/statement?bankAccountId=" + bank(b) + "&asOf=" + daysAgo(5)
                + "&closingBalance=1000&inTransitLineIds=" + id, null).status()).isEqualTo(400);
        Res lock = as(b, "POST", "/bank-reconciliation/statement", Map.of("bankAccountId", bank(b), "asOf", daysAgo(4),
                "closingBalance", 1000, "inTransitLineIds", List.of(id)));
        assertThat(lock.status()).as(lock.raw().body()).isLessThan(300);
        String kept = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT \"newValues\"::text FROM \"AuditLog\" WHERE"
                + " \"organizationId\" = ? AND \"newValues\"::text LIKE ? LIMIT 1").params(b.org(), "%inTransit%")
                .query(String.class).single());
        assertThat(kept).contains(id);
    }

    @Test
    @DisplayName("a line is matched by hand to a ledger entry that has no payment; wrong size and reuse are refused")
    void manualLedgerMatch() {
        Books b = freshBooks();
        postJe(b, daysAgo(40), List.of(JeLine.dr(accountCodeOfCategory(b.org(), "operating_expense"), 75),
                JeLine.cr(bankCode(b), 75)));
        importLines(b, List.of(st(daysAgo(2), "T1", "Old transfer", -75), st(daysAgo(2), "T2", "Other", -75),
                st(daysAgo(2), "T3", "Other size", -80)));
        assertThat(autoMatch(b)).as("40 days apart is beyond the tolerance").isZero();
        JsonNode lines = okAs(b, 200, "GET", "/bank-reconciliation/lines?bankAccountId=" + bank(b), null).get("data");
        Map<String, String> ids = new HashMap<>();
        lines.forEach(l -> ids.put(l.get("externalRef").asString(), l.get("id").asString()));
        JsonNode found = okAs(b, 200, "GET", "/bank-reconciliation/lines/" + ids.get("T1") + "/ledger-candidates", null);
        assertThat(found).hasSize(1);
        Map<String, Object> pick = Map.of("journalLineId", found.get(0).get("id").asString());
        assertThat(as(b, "POST", "/bank-reconciliation/lines/" + ids.get("T3") + "/match", pick).status()).isEqualTo(400);
        assertThat(as(b, "POST", "/bank-reconciliation/lines/" + ids.get("T1") + "/match", Map.of()).status())
                .isEqualTo(400);
        assertThat(okAs(b, 200, "POST", "/bank-reconciliation/lines/" + ids.get("T1") + "/match", pick).get("status")
                .asString()).isEqualTo("matched");
        assertThat(as(b, "POST", "/bank-reconciliation/lines/" + ids.get("T2") + "/match", pick).status()).isEqualTo(400);
        okAs(b, 200, "POST", "/bank-reconciliation/unmatch/" + ids.get("T1"), null);
        assertThat(okAs(b, 200, "GET", "/bank-reconciliation/lines/" + ids.get("T1") + "/ledger-candidates", null))
                .hasSize(1);
    }

    // ------------------------------------------------------------------ statement lines

    @Test
    @DisplayName("a payment and its fee under one bank reference are two lines; importing again adds none")
    void sameReferenceDifferentAmount() {
        Books b = freshBooks();
        List<Map<String, Object>> lines = List.of(st(daysAgo(2), "TX9", "Payment out", -5000),
                st(daysAgo(2), "TX9", "Payment out charge", -50));
        assertThat(importLines(b, lines).get("imported").asInt()).isEqualTo(2);
        assertThat(importLines(b, lines).get("imported").asInt()).isZero();
        assertThat(importLines(b, List.of(lines.get(1), lines.get(0))).get("imported").asInt()).isZero();
    }

    @Test
    @DisplayName("an import names a money account of the company and a currency the account is held in")
    void importTargetChecked() {
        Books b = freshBooks();
        List<Map<String, Object>> one = List.of(st(daysAgo(1), "X", "x", 1));
        assertThat(as(b, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", UUID.randomUUID().toString(),
                "currencyCode", baseCurrency(b.org()), "lines", one)).status()).isEqualTo(404);
        assertThat(as(b, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", account(b.org(), "3100"),
                "currencyCode", baseCurrency(b.org()), "lines", one)).status()).isEqualTo(404);
        Res wrong = as(b, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank(b), "currencyCode", "QQQ",
                "lines", one));
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.body().get("message").asString()).contains("QQQ");
        assertThat(as(b, "POST", "/bank-reconciliation/match", Map.of()).status()).isEqualTo(400);
    }

    // ------------------------------------------------------------------ money screens

    @Test
    @DisplayName("overview: an entry reversed the same day is neither money in nor money out, as on the activity page")
    void reversedTodayLeavesNoFlow() {
        Books b = freshBooks();
        String entry = postManualJe(b, today(), List.of(JeLine.dr(bankCode(b), 700), JeLine.cr("3100", 700)));
        postManualJe(b, today(), List.of(JeLine.dr(bankCode(b), 40), JeLine.cr("3100", 40)));
        okAs(b, 200, "POST", "/journal-entries/" + entry + "/reverse", null);
        JsonNode t = okAs(b, 200, "GET", "/accounts/cash-flow/overview", null).get("today");
        assertThat(dec(t, "externalIn")).isEqualByComparingTo("40");
        assertThat(dec(t, "externalOut")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("overview: a method that pays straight into the bank never asks for a settlement")
    void directToBankNeedsNoSettlement() {
        Books b = freshBooks();
        postJe(b, daysAgo(9), List.of(JeLine.dr(bankCode(b), 700), JeLine.cr("3100", 700)));
        jdbc.sql("INSERT INTO \"PosPaymentMethod\" (id, \"organizationId\", code, label, kind, \"accountId\","
                        + " \"updatedAt\") VALUES (?, ?, 'rdy-bank', 'Bank transfer', 'bank', ?, now())")
                .params(UUID.randomUUID().toString(), b.org(), bank(b)).update();
        JsonNode attention = okAs(b, 200, "GET", "/accounts/cash-flow/overview", null).get("attention");
        assertThat(attention).noneMatch(a -> "provider_no_recent_settlement".equals(a.get("kind").asString()));
    }

    @Test
    @DisplayName("account ledger: rows follow the posting date and the running balance follows the rows")
    void ledgerFollowsPostingDate() {
        Books b = freshBooks();
        postJe(b, daysAgo(2), List.of(JeLine.dr(bankCode(b), 100), JeLine.cr("3100", 100)));
        postJe(b, daysAgo(8), List.of(JeLine.dr(bankCode(b), 30), JeLine.cr("3100", 30)));
        JsonNode rows = okAs(b, 200, "GET", "/accounts/cash-flow/" + bank(b) + "/transactions", null).get("data");
        assertThat(dec(rows.get(0), "baseDebit")).isEqualByComparingTo("100");
        assertThat(dec(rows.get(0), "runningBalance")).isEqualByComparingTo("130");
        assertThat(dec(rows.get(1), "runningBalance")).isEqualByComparingTo("30");
        JsonNode second = okAs(b, 200, "GET", "/accounts/cash-flow/" + bank(b) + "/transactions?page=2&pageSize=1",
                null).get("data");
        assertThat(dec(second.get(0), "runningBalance")).isEqualByComparingTo("30");
        JsonNode early = okAs(b, 200, "GET", "/accounts/cash-flow/" + bank(b) + "/transactions?from=" + daysAgo(9) + "&to="
                + daysAgo(5), null).get("data");
        assertThat(early).hasSize(1);
        assertThat(dec(early.get(0), "runningBalance")).isEqualByComparingTo("30");
        for (String bad : List.of("page=0", "page=-3", "pageSize=0", "pageSize=-1", "pageSize=x")) {
            assertThat(as(b, "GET", "/accounts/cash-flow/" + bank(b) + "/transactions?" + bad, null).status()).as(bad)
                    .isEqualTo(200);
            assertThat(as(b, "GET", "/accounts/cash-flow/transactions?" + bad, null).status()).as(bad).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("money accounts: an unknown currency is refused; create, change and removal are audited; text clears")
    void accountChangesAreAudited() {
        Books b = freshBooks();
        Map<String, Object> body = new HashMap<>(Map.of("code", "RDY-1", "name", "Second bank", "accountType", "bank",
                "currencyId", "QQQ", "accountNumber", "0011"));
        assertThat(as(b, "POST", "/accounts/cash-flow", body).status()).isEqualTo(400);
        body.put("currencyId", baseCurrency(b.org()));
        String id = okAs(b, 201, "POST", "/accounts/cash-flow", body).get("id").asString();
        okAs(b, 200, "PATCH", "/accounts/cash-flow/" + id, Map.of("accountNumber", "0099"));
        okAs(b, 200, "PATCH", "/accounts/cash-flow/" + id, Map.of("accountNumber", ""));
        assertThat(jdbc.sql("SELECT count(*) FROM \"Account\" WHERE id = ? AND \"accountNumber\" IS NULL").param(id)
                .query(Long.class).single()).isEqualTo(1);
        assertThat(as(b, "DELETE", "/accounts/cash-flow/" + id, null).status()).isEqualTo(204);
        List<String> actions = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT action::text FROM \"AuditLog\""
                + " WHERE entity = 'Account' AND \"entityId\" = ? ORDER BY \"createdAt\"").param(id)
                .query(String.class).list());
        assertThat(actions).containsExactly("create", "update", "update", "delete");
    }

    @Test
    @DisplayName("bank account rows point at a bank account of the same company")
    void bankAccountRowChecked() {
        Books b = freshBooks();
        Books other = freshBooks();
        assertThat(as(b, "POST", "/bank-accounts", Map.of("accountId", bank(other), "name", "Theirs")).status())
                .isEqualTo(400);
        assertThat(as(b, "POST", "/bank-accounts", Map.of("accountId", account(b.org(), "3100"), "name", "Equity"))
                .status()).isEqualTo(400);
        okAs(b, 201, "POST", "/bank-accounts", Map.of("accountId", bank(b), "name", "Ours"));
    }
}
