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
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * EXP-R5 (expenses readiness audit 2026-12-03): idempotent replay of the money routes, tenant isolation of every
 * expense write, claim rejection, capitalisation, spend reports and a prepaid release in a closed period.
 */
class ExpenseReplayIsolationIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    String bank;
    String expenseAcc;
    String category;
    String checkerToken;

    @BeforeAll
    void fixtures() {
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class)
                .single();
        bank = account("1200");
        expenseAcc = account("5200");
        String equity = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key = 'equity' AND a.\"isPostable\" AND a.\"isActive\" AND"
                + " a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg).query(String.class).single();
        String sfx = sfx();
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> posting.post(PostingRequest.of("GEN", Instant.now(), "Replay float",
                        "expense_it", sfx, "expense_it:replay:" + sfx, List.of(Line.debit(bank, "5000000", "Float"),
                                Line.credit(equity, "5000000", "Float"))))));
        category = ok(201, "POST", "/expense-categories", Map.of("name", "Replay " + sfx, "ledgerAccountId",
                expenseAcc)).get("id").asString();
        String adminRole = jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur ON ur.\"A\" = r.id JOIN \"User\""
                + " u ON u.id = ur.\"B\" WHERE u.email = 'admin@demo.test' LIMIT 1").query(String.class).single();
        String email = "exp-replay-" + sfx + "@demo.test";
        createUser(demoOrg, email, "Check@12345", adminRole);
        checkerToken = login("DEMO", email, "Check@12345");
    }

    /** The parts of an expense response a replay must reproduce (the stored snapshot re-serialises nested decimals). */
    static String essence(JsonNode e) {
        return e.get("id").asString() + "|" + e.get("status").asString() + "|" + e.get("paymentStatus").asString() + "|"
                + e.get("amountPaid").asDouble() + "|" + e.get("payments").size();
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    String account(String code) {
        return jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?").params(demoOrg, code)
                .query(String.class).single();
    }

    Res keyed(String token, String path, Object body, String key) {
        return call("POST", path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key", key));
    }

    Res money(String token, String path, Object body) {
        return keyed(token, path, body, UUID.randomUUID().toString());
    }

    long entries(String sourceType, String sourceId) {
        return jdbc.sql("SELECT count(*) FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND \"sourceType\" = ? AND"
                + " \"sourceId\" = ?").params(demoOrg, sourceType, sourceId).query(Long.class).single();
    }

    Map<String, Object> cash(String title, int amount) {
        return Map.of("title", title, "amount", amount, "expenseDate", LocalDate.now().toString(), "paymentType",
                "CREDIT", "categoryId", category);
    }

    @Test
    @DisplayName("a repeated Idempotency-Key on create, pay and void replays the first answer and posts once")
    void replay() {
        String title = "Replay " + sfx();
        String createKey = UUID.randomUUID().toString();
        Res first = keyed(adminToken, "/expenses", cash(title, 90), createKey);
        Res again = keyed(adminToken, "/expenses", cash(title, 90), createKey);
        assertThat(first.status()).as(first.raw().body()).isLessThan(300);
        assertThat(again.status()).isEqualTo(first.status());
        String id = first.body().get("id").asString();
        assertThat(again.body().get("id").asString()).isEqualTo(id);
        assertThat(jdbc.sql("SELECT count(*) FROM \"Expense\" WHERE \"organizationId\" = ? AND title = ?")
                .params(demoOrg, title).query(Long.class).single()).isEqualTo(1L);

        String payKey = UUID.randomUUID().toString();
        Map<String, Object> pay = Map.of("paymentMethod", "BANK_TRANSFER", "accountId", bank, "amount", 40);
        Res p1 = keyed(adminToken, "/expenses/" + id + "/pay", pay, payKey);
        Res p2 = keyed(adminToken, "/expenses/" + id + "/pay", pay, payKey);
        assertThat(p1.status()).as(p1.raw().body()).isLessThan(300);
        assertThat(p2.status()).isEqualTo(p1.status());
        assertThat(essence(p2.body())).isEqualTo(essence(p1.body()));
        assertThat(entries("expense_payment", id)).isEqualTo(1L);
        assertThat(ok(200, "GET", "/expenses/" + id, null).get("amountPaid").asDouble()).isEqualTo(40);

        String voidKey = UUID.randomUUID().toString();
        Res v1 = keyed(adminToken, "/expenses/" + id + "/void", Map.of("voidReason", "duplicate"), voidKey);
        Res v2 = keyed(adminToken, "/expenses/" + id + "/void", Map.of("voidReason", "duplicate"), voidKey);
        assertThat(v1.status()).as(v1.raw().body()).isLessThan(300);
        assertThat(v2.status()).isEqualTo(v1.status());
        assertThat(essence(v2.body())).isEqualTo(essence(v1.body()));
        assertThat(jdbc.sql("SELECT count(*) FROM \"JournalEntry\" r JOIN \"JournalEntry\" o ON o.id = r.\"reversalOfId\""
                + " WHERE o.\"sourceId\" = ? AND o.\"sourceType\" IN ('expense_payment', 'expense_accrual')").param(id)
                .query(Long.class).single()).isEqualTo(2L);
        Res noKey = as("POST", "/expenses", cash("No key " + sfx(), 10));
        assertThat(noKey.status()).isGreaterThanOrEqualTo(400).isLessThan(500);
    }

    @Test
    @DisplayName("another organization can neither read nor act on this organization's expenses, claims, advances, funds")
    void tenantIsolation() {
        String id = money(adminToken, "/expenses", cash("Isolated " + sfx(), 50)).body().get("id").asString();
        String claim = money(adminToken, "/expense-claims", Map.of("title", "Isolated claim " + sfx(), "lines",
                List.of(Map.of("title", "Taxi", "amount", 20, "expenseDate", LocalDate.now().toString(), "categoryId",
                        category)))).body().get("id").asString();
        String advance = money(adminToken, "/expense-advances", Map.of("purpose", "Isolated " + sfx(), "amount", 30))
                .body().get("id").asString();
        String pettyCategory = jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE \"organizationId\" = ? AND code ="
                + " 'PETTY'").param(demoOrg).query(String.class).single();
        String fundAcc = ok(201, "POST", "/accounts", Map.of("code", "PI" + (int) (Math.random() * 90000 + 10000),
                "name", "Isolated petty " + sfx(), "categoryId", pettyCategory)).get("id").asString();
        String fund = ok(201, "POST", "/petty-cash-funds", Map.of("name", "Isolated " + sfx(), "accountId", fundAcc,
                "floatAmount", 100)).get("id").asString();

        assertThat(call("GET", "/expenses/" + id, null, otherToken).status()).isEqualTo(404);
        for (String[] w : new String[][] {
            {"/expenses/" + id + "/pay", "{\"paymentMethod\":\"CASH\",\"accountId\":\"" + bank + "\"}"},
            {"/expenses/" + id + "/void", "{\"voidReason\":\"x\"}"},
            {"/expenses/" + id + "/approve", "{}"},
            {"/expenses/" + id + "/reject", "{\"reason\":\"x\"}"},
            {"/expense-claims/" + claim + "/submit", "{}"},
            {"/expense-claims/" + claim + "/cancel", "{}"},
            {"/expense-advances/" + advance + "/approve", "{}"},
            {"/expense-advances/" + advance + "/disburse", "{\"paymentMethod\":\"CASH\",\"accountId\":\"" + bank + "\"}"},
            {"/petty-cash-funds/" + fund + "/replenish", "{\"sourceAccountId\":\"" + bank + "\"}"},
            {"/petty-cash-funds/" + fund + "/counts", "{\"countedAmount\":0}"}}) {
            Res r = money(otherToken, w[0], json(w[1]));
            assertThat(r.status()).as(w[0] + " " + r.raw().body()).isIn(400, 404);
        }
        Res del = call("DELETE", "/expenses/" + id, null, otherToken);
        assertThat(del.status()).isIn(400, 404);
        JsonNode mine = ok(200, "GET", "/expenses/" + id, null);
        assertThat(mine.get("status").asString()).isEqualTo("APPROVED");
        assertThat(mine.get("amountPaid").asDouble()).isZero();
        assertThat(ok(200, "GET", "/expense-advances/" + advance, null).get("status").asString())
                .isEqualTo("requested");
        assertThat(ok(200, "GET", "/petty-cash-funds/" + fund, null).get("balance").asDouble()).isZero();
    }

    Object json(String raw) {
        return tools.jackson.databind.json.JsonMapper.builder().build().readValue(raw, Map.class);
    }

    @Test
    @DisplayName("a rejected claim rejects its lines and posts nothing")
    void claimReject() {
        JsonNode claim = money(adminToken, "/expense-claims", Map.of("title", "Reject me " + sfx(), "lines",
                List.of(Map.of("title", "Lunch", "amount", 35, "expenseDate", LocalDate.now().toString(), "categoryId",
                        category)))).body();
        String id = claim.get("id").asString();
        String line = claim.get("lines").get(0).get("id").asString();
        assertThat(money(adminToken, "/expense-claims/" + id + "/submit", Map.of()).status()).isLessThan(300);
        Res rejected = money(checkerToken, "/expense-claims/" + id + "/reject", Map.of("reason", "no receipt"));
        assertThat(rejected.status()).as(rejected.raw().body()).isLessThan(300);
        JsonNode after = ok(200, "GET", "/expense-claims/" + id, null);
        assertThat(after.get("status").asString()).isEqualTo("rejected");
        assertThat(after.get("lines").get(0).get("status").asString()).isEqualTo("REJECTED");
        assertThat(entries("expense_accrual", line)).isZero();
    }

    @Test
    @DisplayName("a capitalised expense on a fixed-asset account debits asset clearing (ADR-S103) and shows in capital"
            + " purchases")
    void capitalise() {
        String asset = account("1600");
        String clearing = jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key ="
                + " 'suspense' AND \"deletedAt\" IS NULL").param(demoOrg).query(String.class).single();
        String cat = ok(201, "POST", "/expense-categories", Map.of("name", "Equipment " + sfx(), "ledgerAccountId",
                expenseAcc, "canCapitalise", true, "assetAccountId", asset)).get("id").asString();
        Res r = money(adminToken, "/expenses", Map.of("title", "Drill " + sfx(), "amount", 400, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CREDIT", "categoryId", cat, "capitalize", true));
        assertThat(r.status()).as(r.raw().body()).isLessThan(300);
        String id = r.body().get("id").asString();
        // The fixed-asset register carries 1600: while the module is on, the cost waits in asset clearing until the
        // asset's acquisition record moves it (Dr cost / Cr clearing), so the GL never holds cost with no asset behind it.
        String debitOn = "SELECT COALESCE(SUM(l.debit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id ="
                + " l.\"journalEntryId\" WHERE e.\"sourceId\" = ? AND l.\"accountId\" = ?";
        assertThat(jdbc.sql(debitOn).params(id, asset).query(BigDecimal.class).single()).isEqualByComparingTo("0");
        assertThat(jdbc.sql(debitOn).params(id, clearing).query(BigDecimal.class).single())
                .isEqualByComparingTo("400");
        JsonNode capital = ok(200, "GET", "/expense-reports/capital-purchases", null);
        assertThat(capital.toString()).contains(id);
    }

    @Test
    @DisplayName("spend reports count approved expenses, not drafts")
    void spendExcludesDrafts() {
        String cat = ok(201, "POST", "/expense-categories", Map.of("name", "Spend " + sfx(), "ledgerAccountId",
                expenseAcc, "approvalRequired", true)).get("id").asString();
        Res draft = money(adminToken, "/expenses", Map.of("title", "Draft " + sfx(), "amount", 77, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CREDIT", "categoryId", cat));
        assertThat(draft.body().get("status").asString()).isEqualTo("DRAFT");
        String approvedCat = ok(201, "POST", "/expense-categories", Map.of("name", "Spent " + sfx(), "ledgerAccountId",
                expenseAcc)).get("id").asString();
        Res approved = money(adminToken, "/expenses", Map.of("title", "Approved " + sfx(), "amount", 66, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CREDIT", "categoryId", approvedCat));
        assertThat(approved.body().get("status").asString()).isEqualTo("APPROVED");
        JsonNode summary = ok(200, "GET", "/expense-reports/summary?groupBy=category", null);
        assertThat(summary.toString()).contains(approvedCat).doesNotContain(cat);
    }

    @Test
    @DisplayName("a prepaid month in a closed period is released on the next open date instead of blocking")
    void closedPeriodRelease() {
        YearMonth start = YearMonth.now().minusMonths(2);
        String id = money(adminToken, "/expenses", Map.of("title", "Closed cover " + sfx(), "amount", 300,
                "expenseDate", LocalDate.now().toString(), "paymentType", "CASH", "paymentMethod", "BANK_TRANSFER",
                "accountId", bank, "categoryId", category, "prepaidMonths", 3, "prepaidStart",
                start.atDay(1).toString())).body().get("id").asString();
        jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = ? WHERE id = ?")
                .params(java.sql.Date.valueOf(start.atEndOfMonth()), demoOrg).update();
        try {
            Res run = money(adminToken, "/expense-schedules/run", Map.of("asOf", LocalDate.now().toString()));
            assertThat(run.status()).as(run.raw().body()).isLessThan(300);
        } finally {
            jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = NULL WHERE id = ?").param(demoOrg).update();
        }
        List<Map<String, Object>> releases = jdbc.sql("SELECT e.\"postingDate\", e.description FROM \"JournalEntry\" e"
                + " WHERE e.\"sourceType\" = 'expense_prepaid_release' AND e.\"sourceId\" = ? ORDER BY e.description")
                .param(id).query().listOfRows();
        assertThat(releases).hasSize(3);
        assertThat(releases.getFirst().get("description").toString()).contains(start.toString())
                .contains("period closed");
    }
}
