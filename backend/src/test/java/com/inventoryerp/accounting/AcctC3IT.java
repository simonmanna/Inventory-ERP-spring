package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Accounting readiness Wave C, step C3: sub-ledger tie-outs in the ledger integrity checks (I14–I19), the blocking
 * "ledger integrity clean" close gate with its audited override, and the review of posting-key conflicts (I13).
 */
class AcctC3IT extends AccountingFixtures {

    private static final String CASH = "1100";

    @Test
    @DisplayName("I15 / I19: a gift-card liability and a locked bank statement tie out; a drift is reported with the"
            + " difference; unmapped features are skipped")
    void subledgerTieOuts() {
        Books b = freshBooks();
        JsonNode clean = report(b);
        assertThat(failing(clean)).as(clean.toString()).isEmpty();
        assertThat(clean.get("checks")).hasSize(LedgerIntegrityService.CHECKS.size());
        assertThat(check(clean, LedgerIntegrityService.TIPS_PAYABLE).get("skipped").asBoolean()).isTrue();

        // Gift cards: a liability account mapped as gift_card, 500 sold, card balance 500.
        String liability = accountCodeOfCategory(b.org(), "current_liability");
        jdbc.sql("INSERT INTO \"AccountMapping\" (id, \"organizationId\", key, \"accountId\", \"updatedAt\") VALUES"
                + " (?, ?, 'gift_card', ?, now()) ON CONFLICT (\"organizationId\", key) DO UPDATE SET \"accountId\" ="
                + " EXCLUDED.\"accountId\", \"deletedAt\" = NULL").params(UUID.randomUUID().toString(), b.org(),
                account(b.org(), liability)).update();
        postJe(b, today(), List.of(dr(CASH, 500), cr(liability, 500)));
        String card = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PosGiftCard\" (id, \"organizationId\", code, \"initialAmount\", balance) VALUES"
                + " (?, ?, ?, 500, 500)").params(card, b.org(), "GC-" + card.substring(0, 8)).update();
        JsonNode tied = check(report(b), LedgerIntegrityService.GIFT_CARDS);
        assertThat(tied.get("ok").asBoolean()).as(tied.toString()).isTrue();
        assertThat(tied.get("skipped").asBoolean()).isFalse();

        // A redemption written to the card but not to the GL.
        jdbc.sql("UPDATE \"PosGiftCard\" SET balance = 380 WHERE id = ?").param(card).update();
        JsonNode drift = check(report(b), LedgerIntegrityService.GIFT_CARDS);
        assertThat(drift.get("ok").asBoolean()).isFalse();
        assertThat(drift.get("rows").get(0).get("accountCode").asString()).isEqualTo(liability);
        assertThat(new BigDecimal(drift.get("rows").get(0).get("difference").asString())).isEqualByComparingTo("-120");

        // Bank: the latest locked statement recorded the ledger balance; a later change behind it is reported.
        String bank = account(b.org(), CASH);
        insertStatement(b, bank, "500");
        assertThat(check(report(b), LedgerIntegrityService.BANK_STATEMENTS).get("ok").asBoolean()).isTrue();
        // a locked statement cannot be rewritten (V875), so a later one records the other balance
        insertStatement(b, bank, "450", LocalDate.now().plusDays(1).toString());
        JsonNode bankDrift = check(report(b), LedgerIntegrityService.BANK_STATEMENTS);
        assertThat(bankDrift.get("ok").asBoolean()).isFalse();
        assertThat(new BigDecimal(bankDrift.get("rows").get(0).get("difference").asString()))
                .isEqualByComparingTo("50");
    }

    @Test
    @DisplayName("close: an open ledger finding holds the close (blocking checklist item); the override needs"
            + " fiscal_period:close_override and a reason, and is audited")
    void closeGate() {
        Books b = freshBooks();
        LocalDate[] months = lastAndThisMonth();
        List<String> periods = monthlyPeriods(b, months);
        String last = periods.getFirst();
        String finding = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LedgerIntegrityFinding\" (id, \"organizationId\", \"checkKey\", failures, invariant)"
                + " VALUES (?, ?, 'gift_cards', 1, 'test')").params(finding, b.org()).update();

        JsonNode checklist = okAs(b, 200, "GET", "/fiscal-periods/" + last + "/close-checklist", null);
        JsonNode item = null;
        for (JsonNode c : checklist.get("checks")) {
            if ("ledger_integrity".equals(c.get("key").asString())) {
                item = c;
            }
        }
        assertThat(item).as(checklist.toString()).isNotNull();
        assertThat(item.get("blocking").asBoolean()).isTrue();
        assertThat(item.get("ok").asBoolean()).isFalse();

        Res held = as(b, "POST", "/fiscal-periods/" + last + "/close", null);
        assertThat(held.status()).as(held.raw().body()).isEqualTo(400);
        assertThat(held.body().get("message").asString()).contains("ledger integrity check has open findings")
                .contains("gift_cards (1)");

        // A closer without the override permission cannot override.
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "Closer " + role,
                new String[] {"fiscal_period:read", "fiscal_period:update", "fiscal_period:close"}).update();
        String email = "closer-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Closer@12345", role);
        String closer = login(b.code(), email, "Closer@12345");
        Res refused = call("POST", "/fiscal-periods/" + last + "/close", Map.of("integrityOverrideReason", "audit"),
                closer);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);

        okAs(b, 200, "POST", "/fiscal-periods/" + last + "/close",
                Map.of("integrityOverrideReason", "gift-card drift is a known test row"));
        assertThat(jdbc.sql("SELECT status::text FROM \"FiscalPeriod\" WHERE id = ?").param(last).query(String.class)
                .single()).isEqualTo("closed");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity ="
                + " 'FiscalPeriod' AND \"entityId\" = ? AND \"newValues\"::text LIKE '%close_integrity_override%'")
                .params(b.org(), last).query(Long.class).single()).isEqualTo(1);

        // Once resolved, the next period closes with no override.
        jdbc.sql("UPDATE \"LedgerIntegrityFinding\" SET status = 'resolved', \"resolvedAt\" = now() WHERE id = ?")
                .param(finding).update();
        okAs(b, 200, "POST", "/fiscal-periods/" + periods.get(1) + "/close", null);
    }

    @Test
    @DisplayName("I13: posting-key conflicts are listed and resolved with a reason (audited); findings route needs"
            + " report:accounting")
    void conflictsAndFindings() {
        Books b = freshBooks();
        String entry = postJe(b, today(), List.of(dr(CASH, 10), cr(accountCodeOfSection(b.org(), "revenue"), 10)));
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PostingKeyConflict\" (id, \"organizationId\", \"postingKey\", \"journalEntryId\","
                + " \"sourceType\", \"pairCount\", pairs) VALUES (?, ?, 'it:key', ?, 'it', 2, '[]'::jsonb)")
                .params(id, b.org(), entry).update();

        JsonNode listed = okAs(b, 200, "GET", "/reports/accounting/integrity/posting-key-conflicts", null);
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).get("postingKey").asString()).isEqualTo("it:key");

        Res blank = as(b, "POST", "/reports/accounting/integrity/posting-key-conflicts/" + id + "/resolve",
                Map.of("resolution", " "));
        assertThat(blank.status()).isEqualTo(400);
        okAs(b, 200, "POST", "/reports/accounting/integrity/posting-key-conflicts/" + id + "/resolve",
                Map.of("resolution", "second posting made by hand as JE-42"));
        assertThat(okAs(b, 200, "GET", "/reports/accounting/integrity/posting-key-conflicts", null)).isEmpty();
        Res again = as(b, "POST", "/reports/accounting/integrity/posting-key-conflicts/" + id + "/resolve",
                Map.of("resolution", "again"));
        assertThat(again.status()).isEqualTo(400);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity ="
                + " 'PostingKeyConflict' AND \"entityId\" = ?").params(b.org(), id).query(Long.class).single())
                .isEqualTo(1);

        // Another org cannot resolve it (not found).
        Books other = freshBooks();
        Res foreign = as(other, "POST", "/reports/accounting/integrity/posting-key-conflicts/" + id + "/resolve",
                Map.of("resolution", "x"));
        assertThat(foreign.status()).isEqualTo(404);

        // Run now records findings; the findings list is served.
        JsonNode run = okAs(b, 200, "POST", "/reports/accounting/integrity/run", null);
        assertThat(run.get("ok").asBoolean()).as(run.toString()).isTrue();
        assertThat(okAs(b, 200, "GET", "/reports/accounting/integrity/findings", null).isArray()).isTrue();

        // Without report:accounting: 403.
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "Clerk " + role,
                new String[] {"journal_entry:read"}).update();
        String email = "clerk-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Clerk@12345", role);
        String clerk = login(b.code(), email, "Clerk@12345");
        assertThat(call("GET", "/reports/accounting/integrity/findings", null, clerk).status()).isEqualTo(403);
        assertThat(call("POST", "/reports/accounting/integrity/run", null, clerk).status()).isEqualTo(403);
    }

    private void insertStatement(Books b, String accountId, String ledgerBalance) {
        insertStatement(b, accountId, ledgerBalance, today());
    }

    private void insertStatement(Books b, String accountId, String ledgerBalance, String day) {
        jdbc.sql("INSERT INTO \"BankReconciliationStatement\" (id, \"organizationId\", \"bankAccountId\","
                + " \"statementDate\", \"closingBalance\", \"ledgerBalance\", \"outstandingBook\","
                + " \"unrecordedStatement\", difference) VALUES (?, ?, ?, ?::timestamp, ?, ?, 0, 0, 0)")
                .params(UUID.randomUUID().toString(), b.org(), accountId, day + " 23:59:59.999",
                        new BigDecimal(ledgerBalance), new BigDecimal(ledgerBalance)).update();
    }

    private JsonNode report(Books b) {
        return okAs(b, 200, "GET", "/reports/accounting/integrity/live", null);
    }

    private static JsonNode check(JsonNode report, String key) {
        for (JsonNode c : report.get("checks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no check " + key + " in " + report);
    }

    private static List<String> failing(JsonNode report) {
        List<String> out = new ArrayList<>();
        report.get("checks").forEach(c -> {
            if (!c.get("ok").asBoolean()) {
                out.add(c.get("key").asString());
            }
        });
        return out;
    }
}
