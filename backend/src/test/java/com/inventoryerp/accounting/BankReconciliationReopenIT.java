package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Controlled reopening of the latest bank reconciliation lock (V875): latest only, with a reason and its own permission,
 * the original lock kept, every attempt on record.
 */
class BankReconciliationReopenIT extends AccountingFixtures {

    static final String WHY = "Bank charge of 5 was missing from the ledger";

    static String daysAgo(int n) {
        return LocalDate.now().minusDays(n).toString();
    }

    String bankCode(Books b) {
        return mappedCode(b.org(), "default_bank");
    }

    String bank(Books b) {
        return account(b.org(), bankCode(b));
    }

    Res tryLock(Books b, String day, int closing) {
        return as(b, "POST", "/bank-reconciliation/statement", Map.of("bankAccountId", bank(b), "asOf", day,
                "closingBalance", closing));
    }

    String lock(Books b, String day, int closing) {
        Res r = tryLock(b, day, closing);
        assertThat(r.status()).as(r.raw().body()).isLessThan(300);
        for (JsonNode s : history(b)) {
            if (s.get("latest").asBoolean()) {
                return s.get("id").asString();
            }
        }
        throw new AssertionError("no lock in force");
    }

    JsonNode history(Books b) {
        return okAs(b, 200, "GET", "/bank-reconciliation/statements?bankAccountId=" + bank(b), null);
    }

    Res reopen(Books b, String id, Object reason) {
        return as(b, "POST", "/bank-reconciliation/statements/" + id + "/reopen", Map.of("reason", reason));
    }

    void refused(Res r, int status, String text) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").toString()).contains(text);
    }

    /** Books with 1000 in the bank since day −9, all of it on the statement, locked through −6 and −3. */
    record Locked(Books b, String first, String second) {}

    Locked locked() {
        Books b = freshBooks();
        booksFrom(b, LocalDate.now().minusDays(9));
        postJe(b, daysAgo(9), List.of(JeLine.dr(bankCode(b), 1000), JeLine.cr("3100", 1000)));
        okAs(b, 200, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank(b), "currencyCode",
                baseCurrency(b.org()), "lines", List.of(Map.of("postedAt", daysAgo(9), "externalRef", "IN", "description",
                        "Capital", "amount", 1000))));
        okAs(b, 200, "POST", "/bank-reconciliation/match?bankAccountId=" + bank(b), Map.of("dateToleranceDays", 5));
        return new Locked(b, lock(b, daysAgo(6), 1000), lock(b, daysAgo(3), 1000));
    }

    List<Map<String, Object>> audits(Books b, String id, String action) {
        return inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT \"actorId\", \"oldValues\"::text AS old,"
                + " \"newValues\"::text AS new FROM \"AuditLog\" WHERE \"organizationId\" = ? AND \"entityId\" = ? AND"
                + " action::text = ? ORDER BY \"createdAt\"").params(b.org(), id, action).query().listOfRows());
    }

    String tokenIn(Books b, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "R " + role, permissions).update();
        String email = "r-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "Clerk@12345", role);
        return login(b.code(), email, "Clerk@12345");
    }

    JsonNode bankCheck(Books b) {
        for (JsonNode c : okAs(b, 200, "GET", "/reports/accounting/integrity/live", null).get("checks")) {
            if (LedgerIntegrityService.BANK_STATEMENTS.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no bank check");
    }

    @Test
    @DisplayName("reopen → correct → lock again: the freeze falls back one lock, the original lock is kept, a new one added")
    void correctAndLockAgain() {
        Locked l = locked();
        Books b = l.b();
        String expense = accountCodeOfCategory(b.org(), "operating_expense");
        List<JeLine> charge = List.of(JeLine.dr(expense, 5), JeLine.cr(bankCode(b), 5));
        assertThatThrownBy(() -> postJe(b, daysAgo(4), charge)).hasMessageContaining("reconcil");

        JsonNode r = reopen(b, l.second(), "  " + WHY + " ").body();
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("reopened");
        assertThat(r.get("lockedThrough").asString()).isEqualTo(daysAgo(6));

        // behind the earlier lock the ledger stays frozen; after it the correction goes in
        assertThatThrownBy(() -> postJe(b, daysAgo(7), charge)).hasMessageContaining("reconcil");
        postJe(b, daysAgo(4), charge);
        assertThat(bankCheck(b).get("ok").asBoolean()).isTrue();
        okAs(b, 200, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank(b), "currencyCode",
                baseCurrency(b.org()), "lines", List.of(Map.of("postedAt", daysAgo(4), "externalRef", "FEE",
                        "description", "Charge", "amount", -5))));
        okAs(b, 200, "POST", "/bank-reconciliation/match?bankAccountId=" + bank(b), Map.of("dateToleranceDays", 5));
        String again = lock(b, daysAgo(3), 995);
        assertThatThrownBy(() -> postJe(b, daysAgo(4), charge)).hasMessageContaining("reconcil");

        JsonNode h = history(b);
        assertThat(h).hasSize(3);
        JsonNode old = null;
        for (JsonNode s : h) {
            old = s.get("id").asString().equals(l.second()) ? s : old;
        }
        assertThat(again).isNotEqualTo(l.second());
        assertThat(new BigDecimal(old.get("closingBalance").asString())).isEqualByComparingTo("1000");
        assertThat(old.get("reopenReason").asString()).isEqualTo(WHY);
        assertThat(old.get("lockedByName").asString()).isNotBlank();
        assertThat(old.get("reopenedByName").asString()).isNotBlank();
        assertThat(old.get("latest").asBoolean()).isFalse();

        List<Map<String, Object>> done = audits(b, l.second(), "reopen");
        assertThat(done).hasSize(1);
        assertThat(done.getFirst().get("actorId")).isEqualTo(b.ownerId());
        assertThat((String) done.getFirst().get("new")).contains(WHY);
        assertThat((String) done.getFirst().get("old")).contains("lockedBy", "lockedAt", "closingBalance", daysAgo(3));
    }

    @Test
    @DisplayName("refused, and each attempt recorded: no reason, not the latest, twice, unknown, another company, no permission")
    void refusals() {
        Locked l = locked();
        Books b = l.b();
        refused(reopen(b, l.second(), "   "), 400, "at least 10 characters");
        refused(reopen(b, l.first(), WHY), 400, "Only the latest");
        refused(reopen(freshBooks(), l.second(), WHY), 404, "not found");
        String locker = tokenIn(b, "bank_account:read", "bank_account:update", "bank_reconciliation:approve");
        refused(call("POST", "/bank-reconciliation/statements/" + l.second() + "/reopen", Map.of("reason", WHY), locker),
                403, "bank_reconciliation:reopen");
        assertThat(reopen(b, l.second(), WHY).status()).isLessThan(300);
        refused(reopen(b, l.second(), WHY), 400, "already reopened");
        // the one before is now the latest
        assertThat(reopen(b, l.first(), WHY).status()).isLessThan(300);

        List<Map<String, Object>> no = audits(b, l.second(), "reject");
        assertThat(no).hasSize(3);
        assertThat(no.toString()).contains("at least 10 characters", "bank_reconciliation:reopen", "already reopened");
        assertThat(audits(b, l.first(), "reject")).hasSize(1);
    }

    @Test
    @DisplayName("closed or locked books rest on the reconciliation: reopen them first")
    void closedBooks() {
        Locked l = locked();
        Books b = l.b();
        String period = periodFor(b.org(), daysAgo(3));
        jdbc.sql("UPDATE \"FiscalPeriod\" SET status = 'closed' WHERE id = ?").param(period).update();
        refused(reopen(b, l.second(), WHY), 400, "reopen the period first");
        jdbc.sql("UPDATE \"FiscalPeriod\" SET status = 'open' WHERE id = ?").param(period).update();
        jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = ?::timestamp WHERE id = ?").params(daysAgo(3)
                + " 23:59:59", b.org()).update();
        refused(reopen(b, l.second(), WHY), 400, "books are locked");
        jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = ?::timestamp WHERE id = ?").params(daysAgo(6)
                + " 23:59:59", b.org()).update();
        assertThat(reopen(b, l.second(), WHY).status()).isLessThan(300);
    }

    @Test
    @DisplayName("the close checklist's 'Bank accounts reconciled' signature of the open period is withdrawn")
    void withdrawsSignOff() {
        Locked l = locked();
        Books b = l.b();
        String period = periodFor(b.org(), daysAgo(3));
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("INSERT INTO \"PeriodCloseSignOff\" (id, \"organizationId\", \"periodId\", key, \"signedBy\") VALUES"
                    + " (?, ?, ?, 'bank_reconciled', ?)").params(UUID.randomUUID().toString(), b.org(), period,
                            b.ownerId()).update();
        });
        assertThat(reopen(b, l.second(), WHY).body().get("withdrawnSignOffs").asInt()).isEqualTo(1);
        assertThat(audits(b, period, "update").toString()).contains("bank_reconciled", "reopened");
    }

    @Test
    @DisplayName("with a workflow, somebody else approves first; the approval is used once and named in the report")
    void approval() {
        Locked l = locked();
        Books b = l.b();
        String wf = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ApprovalWorkflow\" (id, \"organizationId\", name, \"entityType\", \"updatedAt\") VALUES"
                + " (?, ?, 'Reopening', 'bank_reconciliation_reopen', now())").params(wf, b.org()).update();
        jdbc.sql("INSERT INTO \"ApprovalStep\" (id, \"organizationId\", \"workflowId\", \"stepOrder\", name,"
                + " \"approverPermissions\", \"updatedAt\") VALUES (?, ?, ?, 1, 'Finance', ?, now())")
                .params(UUID.randomUUID().toString(), b.org(), wf, new String[] {"bank_reconciliation:reopen_approve"})
                .update();
        Res held = reopen(b, l.second(), WHY);
        refused(held, 403, "requires approval");
        String request = held.body().get("message").asString().replaceAll(".*Request ID: ([^.]+)\\..*", "$1");
        Map<String, Object> yes = Map.of("status", "approved");
        assertThat(as(b, "POST", "/approvals/" + request + "/decide", yes).status()).as("own request").isEqualTo(400);
        String boss = tokenIn(b, "approvals:decide", "approvals:read", "bank_reconciliation:reopen_approve");
        Res ok = call("POST", "/approvals/" + request + "/decide", yes, boss);
        assertThat(ok.status()).as(ok.raw().body()).isEqualTo(201);
        Res done = reopen(b, l.second(), WHY);
        assertThat(done.status()).as(done.raw().body()).isLessThan(300);
        // the approval was for that lock only
        refused(reopen(b, l.first(), WHY), 403, "requires approval");

        JsonNode report = okAs(b, 200, "POST", "/reports/run/audit.reconciliation-reopenings", Map.of("from",
                daysAgo(1), "to", LocalDate.now().plusDays(1).toString()));
        assertThat(report.toString()).contains("Reopened", "Refused", WHY, "requires approval", "still open");
        assertThat(inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT \"consumedRef\" FROM \"ApprovalRequest\" WHERE"
                + " id = ?").param(request).query(String.class).single())).contains(l.second());
    }

    @Test
    @DisplayName("the database keeps the lock: it cannot be rewritten, deleted, or reopened without a reason or twice")
    void historyIsProtected() {
        Locked l = locked();
        Books b = l.b();
        for (String sql : List.of("UPDATE \"BankReconciliationStatement\" SET \"closingBalance\" = 1 WHERE id = ?",
                "DELETE FROM \"BankReconciliationStatement\" WHERE id = ?",
                "UPDATE \"BankReconciliationStatement\" SET \"reopenedAt\" = now() WHERE id = ?")) {
            assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> {
                jdbc.sql(sql).param(l.second()).update();
            })).as(sql).isInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        assertThat(reopen(b, l.second(), WHY).status()).isLessThan(300);
        assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("UPDATE \"BankReconciliationStatement\" SET \"reopenedAt\" = NULL WHERE id = ?").param(l.second())
                    .update();
        })).isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    @Test
    @DisplayName("two people reopening at once: one succeeds, the lock before it stays in force")
    void concurrent() throws Exception {
        Locked l = locked();
        Callable<Integer> go = () -> reopen(l.b(), l.second(), WHY).status();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            int ok = 0;
            for (Future<Integer> f : pool.invokeAll(List.of(go, go, go, go))) {
                ok += f.get() < 300 ? 1 : 0;
            }
            assertThat(ok).isEqualTo(1);
        }
        assertThat(audits(l.b(), l.second(), "reopen")).hasSize(1);
        for (JsonNode s : history(l.b())) {
            assertThat(s.get("latest").asBoolean()).isEqualTo(s.get("id").asString().equals(l.first()));
        }
    }

    @Test
    @DisplayName("a file that overlaps the locked days imports its new lines; an unknown line in the locked days is refused")
    void overlappingFile() {
        Locked l = locked();
        Books b = l.b();
        Map<String, Object> known = Map.of("postedAt", daysAgo(9), "externalRef", "IN", "description", "Capital", "amount",
                1000);
        Map<String, Object> fresh = Map.of("postedAt", daysAgo(1), "externalRef", "NEW", "description", "Sale", "amount", 7);
        JsonNode r = okAs(b, 200, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank(b), "currencyCode",
                baseCurrency(b.org()), "lines", List.of(known, fresh)));
        assertThat(r.get("imported").asInt()).isEqualTo(1);
        assertThat(r.get("skipped").asInt()).isEqualTo(1);
        Res late = as(b, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank(b), "currencyCode",
                baseCurrency(b.org()), "lines", List.of(Map.of("postedAt", daysAgo(5), "externalRef", "LATE", "description",
                        "x", "amount", 3))));
        assertThat(late.status()).as(late.raw().body()).isEqualTo(400);
    }
}
