package com.inventoryerp.expenses;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * EXP-R1 (expenses readiness audit 2026-12-03): claim lines are acted on through their claim only, an approval covers
 * what was approved (edits re-gate), approvals-inbox decisions reach the expense, the supplier is validated, and the
 * write paths serialise on the expense row.
 */
class ExpenseIntegrityIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    String adminId;
    String checkerId;
    String checkerToken;
    String bank;
    String expenseAcc;
    String supplier;

    @BeforeAll
    void fixtures() {
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        bank = account("1200");
        expenseAcc = account("5200");
        String equity = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key = 'equity' AND a.\"isPostable\" AND a.\"isActive\" AND"
                + " a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg).query(String.class).single();
        String sfx = sfx();
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> posting.post(PostingRequest.of("GEN", Instant.now(), "Integrity float",
                        "expense_it", sfx, "expense_it:integrity:" + sfx, List.of(Line.debit(bank, "5000000", "Float"),
                                Line.credit(equity, "5000000", "Float"))))));
        supplier = ok(201, "POST", "/partners", Map.of("code", "EXI-" + sfx, "name", "Integrity supplier " + sfx,
                "isSupplier", true)).get("id").asString();
        String adminRole = jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur ON ur.\"A\" = r.id JOIN \"User\""
                + " u ON u.id = ur.\"B\" WHERE u.email = 'admin@demo.test' LIMIT 1").query(String.class).single();
        String email = "exp-integrity-" + sfx + "@demo.test";
        checkerId = createUser(demoOrg, email, "Check@12345", adminRole);
        checkerToken = login("DEMO", email, "Check@12345");
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    String account(String code) {
        return jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?").params(demoOrg, code)
                .query(String.class).single();
    }

    Res money(String token, String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode okMoney(String token, String path, Object body) {
        Res r = money(token, "POST", path, body);
        assertThat(r.status()).as(path + " " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    String category(Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "Int " + sfx(), "ledgerAccountId", expenseAcc));
        body.putAll(extra);
        return ok(201, "POST", "/expense-categories", body).get("id").asString();
    }

    Map<String, Object> credit(String categoryId, int amount) {
        Map<String, Object> body = new HashMap<>(Map.of("title", "Int " + sfx(), "amount", amount, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CREDIT", "supplierId", supplier));
        if (categoryId != null) {
            body.put("categoryId", categoryId);
        }
        return body;
    }

    /** Live (posted, not reversed) accrual entries of an expense with their credit total. */
    List<Map<String, Object>> liveAccruals(String expenseId) {
        return jdbc.sql("SELECT e.id, (SELECT SUM(l.credit) FROM \"JournalLine\" l WHERE l.\"journalEntryId\" = e.id) AS"
                + " amount FROM \"JournalEntry\" e WHERE e.\"organizationId\" = ? AND e.\"sourceType\" = 'expense_accrual'"
                + " AND e.\"sourceId\" = ? AND e.status = 'posted'").params(demoOrg, expenseId).query().listOfRows();
    }

    JsonNode expense(String id) {
        return ok(200, "GET", "/expenses/" + id, null);
    }

    String workflow(int minAmount) {
        return ok(201, "POST", "/approval-workflows", Map.of("name", "Expense " + sfx(), "entityType", "expense",
                "minAmount", minAmount, "steps", List.of(Map.of("stepOrder", 1, "name", "Finance",
                        "approverPermissions", List.of("expense:approve"), "requiredCount", 1)))).get("id").asString();
    }

    String pendingRequest(String expenseId) {
        return jdbc.sql("SELECT id FROM \"ApprovalRequest\" WHERE \"organizationId\" = ? AND \"entityType\" = 'expense'"
                + " AND \"entityId\" = ? AND status = 'pending'").params(demoOrg, expenseId).query(String.class)
                .optional().orElse(null);
    }

    @Test
    @DisplayName("a claim line cannot be voided or deleted through /expenses")
    void claimLinesActThroughTheClaim() {
        String cat = category(Map.of());
        JsonNode claim = okMoney(adminToken, "/expense-claims", Map.of("title", "Trip " + sfx(), "lines",
                List.of(Map.of("title", "Taxi", "amount", 40, "expenseDate", LocalDate.now().toString(), "categoryId",
                        cat))));
        String line = claim.get("lines").get(0).get("id").asString();
        Res voided = money(adminToken, "POST", "/expenses/" + line + "/void", Map.of("voidReason", "x"));
        assertThat(voided.status()).as(voided.raw().body()).isEqualTo(400);
        assertThat(voided.raw().body()).contains("line of an expense claim");
        Res deleted = as("DELETE", "/expenses/" + line, null);
        assertThat(deleted.status()).as(deleted.raw().body()).isEqualTo(400);
        assertThat(jdbc.sql("SELECT \"deletedAt\" IS NULL FROM \"Expense\" WHERE id = ?").param(line)
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    @DisplayName("an approved expense edited above its category threshold goes back to approval; its accrual is reversed")
    void editUpReGates() {
        String cat = category(Map.of("approvalThreshold", 500));
        JsonNode exp = okMoney(adminToken, "/expenses", credit(cat, 100));
        String id = exp.get("id").asString();
        assertThat(exp.get("status").asString()).isEqualTo("APPROVED");
        assertThat(liveAccruals(id)).hasSize(1);

        // a decrease or a note keeps the approval
        ok(200, "PATCH", "/expenses/" + id, Map.of("amount", 90, "notes", "fewer parts"));
        assertThat(expense(id).get("status").asString()).isEqualTo("APPROVED");

        JsonNode edited = ok(200, "PATCH", "/expenses/" + id, Map.of("amount", 600));
        assertThat(edited.get("status").asString()).isEqualTo("DRAFT");
        assertThat(liveAccruals(id)).isEmpty();
        Res pay = money(adminToken, "POST", "/expenses/" + id + "/pay", Map.of("paymentMethod", "BANK_TRANSFER",
                "accountId", bank));
        assertThat(pay.status()).isEqualTo(400);

        JsonNode approved = okMoney(checkerToken, "/expenses/" + id + "/approve", Map.of("approvalNotes", "ok"));
        assertThat(approved.get("status").asString()).isEqualTo("APPROVED");
        List<Map<String, Object>> live = liveAccruals(id);
        assertThat(live).hasSize(1);
        assertThat((BigDecimal) live.getFirst().get("amount")).isEqualByComparingTo("600");
    }

    @Test
    @DisplayName("approvals inbox: approve reaches the expense, reject is final, an edit re-asks a pending request")
    void inboxDecisions() {
        String wf = workflow(700_000);
        try {
            String id = okMoney(adminToken, "/expenses", credit(null, 700_001)).get("id").asString();
            assertThat(expense(id).get("status").asString()).isEqualTo("DRAFT");
            String req = pendingRequest(id);
            assertThat(req).isNotNull();
            Res decided = call("POST", "/approvals/" + req + "/decide", Map.of("status", "approved", "comment",
                    "inbox ok"), checkerToken);
            assertThat(decided.status()).as(decided.raw().body()).isLessThan(300);
            drainOutboxFully();
            JsonNode approved = expense(id);
            assertThat(approved.get("status").asString()).isEqualTo("APPROVED");
            assertThat(approved.get("approvedById").asString()).isEqualTo(checkerId);
            assertThat(liveAccruals(id)).hasSize(1);
            drainOutboxFully(); // at least once: a replay changes nothing
            assertThat(liveAccruals(id)).hasSize(1);

            String other = okMoney(adminToken, "/expenses", credit(null, 700_002)).get("id").asString();
            call("POST", "/approvals/" + pendingRequest(other) + "/decide", Map.of("status", "rejected", "comment",
                    "no budget"), checkerToken);
            drainOutboxFully();
            assertThat(expense(other).get("status").asString()).isEqualTo("REJECTED");
            assertThat(money(checkerToken, "POST", "/expenses/" + other + "/approve", Map.of()).status())
                    .isEqualTo(400);
            assertThat(liveAccruals(other)).isEmpty();

            String third = okMoney(adminToken, "/expenses", credit(null, 700_003)).get("id").asString();
            String first = pendingRequest(third);
            ok(200, "PATCH", "/expenses/" + third, Map.of("amount", 900_000));
            String again = pendingRequest(third);
            assertThat(again).isNotNull().isNotEqualTo(first);
            assertThat(jdbc.sql("SELECT status::text FROM \"ApprovalRequest\" WHERE id = ?").param(first)
                    .query(String.class).single()).isEqualTo("cancelled");
        } finally {
            ok(200, "DELETE", "/approval-workflows/" + wf, null);
        }
    }

    @Test
    @DisplayName("the supplier must be a live partner of the organization; null clears it")
    void supplierValidated() {
        Map<String, Object> none = credit(null, 10);
        none.put("supplierId", "none");
        Res r = money(adminToken, "POST", "/expenses", none);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.raw().body()).contains("Supplier not found");

        String foreign = jdbc.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" <> ? LIMIT 1").param(demoOrg)
                .query(String.class).optional().orElse(null);
        if (foreign != null) {
            Map<String, Object> cross = credit(null, 10);
            cross.put("supplierId", foreign);
            assertThat(money(adminToken, "POST", "/expenses", cross).status()).isEqualTo(400);
        }

        String id = okMoney(adminToken, "/expenses", credit(null, 10)).get("id").asString();
        Map<String, Object> clear = new LinkedHashMap<>();
        clear.put("supplierId", null);
        assertThat(ok(200, "PATCH", "/expenses/" + id, clear).get("supplier").isNull()).isTrue();
    }

    /** Runs both calls at once and returns their statuses. */
    int[] race(Supplier<Res> a, Supplier<Res> b) {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Res> fa = CompletableFuture.supplyAsync(() -> {
            await(go);
            return a.get();
        });
        CompletableFuture<Res> fb = CompletableFuture.supplyAsync(() -> {
            await(go);
            return b.get();
        });
        go.countDown();
        return new int[] {fa.join().status(), fb.join().status()};
    }

    static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("concurrent pay and delete: never both; concurrent pay and edit: paid never exceeds the amount")
    void concurrentWritesSerialise() {
        for (int i = 0; i < 4; i++) {
            String id = okMoney(adminToken, "/expenses", credit(null, 100)).get("id").asString();
            int[] s = race(() -> money(adminToken, "POST", "/expenses/" + id + "/pay", Map.of("paymentMethod",
                    "BANK_TRANSFER", "accountId", bank)), () -> as("DELETE", "/expenses/" + id, null));
            assertThat(s[0] < 300 && s[1] < 300).as("pay %d, delete %d", s[0], s[1]).isFalse();
            assertThat(s[0] >= 500 || s[1] >= 500).as("pay %d, delete %d", s[0], s[1]).isFalse();

            String id2 = okMoney(adminToken, "/expenses", credit(null, 100)).get("id").asString();
            int[] t = race(() -> money(adminToken, "POST", "/expenses/" + id2 + "/pay", Map.of("paymentMethod",
                    "BANK_TRANSFER", "accountId", bank, "amount", 100)),
                    () -> as("PATCH", "/expenses/" + id2, Map.of("amount", 80)));
            assertThat(t[0] >= 500 || t[1] >= 500).as("pay %d, edit %d", t[0], t[1]).isFalse();
            Map<String, Object> row = jdbc.sql("SELECT amount, \"amountPaid\" FROM \"Expense\" WHERE id = ?").param(id2)
                    .query().singleRow();
            assertThat((BigDecimal) row.get("amountPaid")).isLessThanOrEqualTo((BigDecimal) row.get("amount"));
            List<Map<String, Object>> live = liveAccruals(id2);
            assertThat(live).hasSize(1);
            assertThat((BigDecimal) live.getFirst().get("amount")).isEqualByComparingTo((BigDecimal) row.get("amount"));
        }
    }
}
