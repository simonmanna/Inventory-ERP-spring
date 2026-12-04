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
import java.time.ZoneOffset;
import java.util.HashMap;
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
 * EXP-R2 (expenses readiness audit 2026-12-03): expense input VAT reaches the VAT return and the tax summary; petty
 * cash counts, replenishments and inactive funds; accrual accounts; limit PATCH scope; category ledger checks and
 * delete guard; void separation of duties.
 */
class ExpenseControlsReadinessIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    String adminId;
    String checkerToken;
    String bank;
    String expenseAcc;
    String supplier;
    String category;
    String pettyCategory;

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
                .executeWithoutResult(s -> posting.post(PostingRequest.of("GEN", Instant.now(), "Readiness float",
                        "expense_it", sfx, "expense_it:readiness:" + sfx, List.of(Line.debit(bank, "5000000", "Float"),
                                Line.credit(equity, "5000000", "Float"))))));
        supplier = ok(201, "POST", "/partners", Map.of("code", "EXR-" + sfx, "name", "Readiness supplier " + sfx,
                "isSupplier", true)).get("id").asString();
        category = ok(201, "POST", "/expense-categories", Map.of("name", "Readiness " + sfx, "ledgerAccountId",
                expenseAcc)).get("id").asString();
        pettyCategory = jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE \"organizationId\" = ? AND code ="
                + " 'PETTY'").param(demoOrg).query(String.class).single();
        String adminRole = jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur ON ur.\"A\" = r.id JOIN \"User\""
                + " u ON u.id = ur.\"B\" WHERE u.email = 'admin@demo.test' LIMIT 1").query(String.class).single();
        String email = "exp-readiness-" + sfx + "@demo.test";
        createUser(demoOrg, email, "Check@12345", adminRole);
        checkerToken = login("DEMO", email, "Check@12345");
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    String account(String code) {
        return jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?").params(demoOrg, code)
                .query(String.class).single();
    }

    String vatTax() {
        return jdbc.sql("SELECT id FROM \"Tax\" WHERE \"organizationId\" = ? AND type::text = 'vat' AND NOT \"isGroup\""
                + " AND coalesce(recoverability, 'full') <> 'none' AND NOT \"reverseCharge\" AND \"deletedAt\" IS NULL"
                + " ORDER BY rate DESC LIMIT 1").param(demoOrg).query(String.class).single();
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

    Map<String, Object> credit(int amount) {
        return new HashMap<>(Map.of("title", "Readiness " + sfx(), "amount", amount, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CREDIT", "supplierId", supplier, "categoryId", category));
    }

    String fund(int tolerance) {
        String fundAcc = ok(201, "POST", "/accounts", Map.of("code", "PR" + (int) (Math.random() * 90000 + 10000),
                "name", "Readiness petty cash " + sfx(), "categoryId", pettyCategory)).get("id").asString();
        return ok(201, "POST", "/petty-cash-funds", Map.of("name", "Readiness " + sfx(), "accountId", fundAcc,
                "custodianId", adminId, "floatAmount", 500, "countTolerance", tolerance)).get("id").asString();
    }

    BigDecimal posted(String sourceType, String sourceId) {
        return jdbc.sql("SELECT COALESCE(SUM(l.debit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id ="
                + " l.\"journalEntryId\" WHERE e.\"organizationId\" = ? AND e.\"sourceType\" = ? AND e.\"sourceId\" = ?")
                .params(demoOrg, sourceType, sourceId).query(BigDecimal.class).single();
    }

    BigDecimal inputTax() {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        JsonNode s = ok(200, "GET", "/reports/tax/summary?from=" + day + "&to=" + day, null);
        return new BigDecimal(s.get("input").get("taxTotal").asString());
    }

    BigDecimal returnBox7() {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        Res r = call("POST", "/reports/run/tax.vat-return", Map.of("from", day, "to", day), adminToken);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        for (JsonNode row : r.body().get("rows")) {
            if ("BOX7".equals(row.get("id").asString())) {
                return new BigDecimal(row.get("values").get("amount").asString());
            }
        }
        throw new AssertionError("no BOX7");
    }

    @Test
    @DisplayName("expense input VAT is in the tax summary and the VAT return; void takes it out; a tax amount names a tax")
    void vatIncludesExpenseTax() {
        BigDecimal summary0 = inputTax();
        BigDecimal box0 = returnBox7();
        Map<String, Object> body = credit(118);
        body.put("taxId", vatTax());
        body.put("taxAmount", 18);
        String id = okMoney(adminToken, "/expenses", body).get("id").asString();
        assertThat(inputTax().subtract(summary0)).isEqualByComparingTo("18");
        assertThat(returnBox7().subtract(box0)).isEqualByComparingTo("18");

        okMoney(checkerToken, "/expenses/" + id + "/void", Map.of("voidReason", "wrong supplier"));
        assertThat(inputTax()).isEqualByComparingTo(summary0);
        assertThat(returnBox7()).isEqualByComparingTo(box0);

        Map<String, Object> bare = credit(118);
        bare.put("taxAmount", 18);
        Res r = money(adminToken, "POST", "/expenses", bare);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.raw().body()).contains("Choose the tax");
    }

    @Test
    @DisplayName("custodian's own count above the tolerance waits for another approver; within it, it posts")
    void custodianCountHeld() {
        String id = fund(5);
        okMoney(adminToken, "/petty-cash-funds/" + id + "/replenish", Map.of("sourceAccountId", bank));

        JsonNode held = okMoney(adminToken, "/petty-cash-funds/" + id + "/counts", Map.of("countedAmount", 490));
        String countId = held.get("pendingCountId").asString();
        assertThat(countId).isNotBlank();
        assertThat(held.get("balance").asDouble()).isEqualTo(500);
        assertThat(posted("petty_cash_count", id)).isEqualByComparingTo("0");
        Res again = money(adminToken, "POST", "/petty-cash-funds/" + id + "/counts", Map.of("countedAmount", 490));
        assertThat(again.status()).as(again.raw().body()).isEqualTo(400);
        Res self = money(adminToken, "POST", "/petty-cash-funds/" + id + "/counts/" + countId + "/approve", Map.of());
        assertThat(self.status()).as(self.raw().body()).isEqualTo(403);

        JsonNode approved = okMoney(checkerToken, "/petty-cash-funds/" + id + "/counts/" + countId + "/approve",
                Map.of("notes", "checked the tin"));
        assertThat(approved.get("balance").asDouble()).isEqualTo(490);
        assertThat(approved.get("pendingCountId").isNull()).isTrue();
        assertThat(posted("petty_cash_count", id)).isEqualByComparingTo("10");

        JsonNode small = okMoney(adminToken, "/petty-cash-funds/" + id + "/counts", Map.of("countedAmount", 487));
        assertThat(small.get("balance").asDouble()).isEqualTo(487);
        assertThat(small.get("pendingCountId").isNull()).isTrue();

        // rejected: nothing posts
        String rejectId = okMoney(adminToken, "/petty-cash-funds/" + id + "/counts", Map.of("countedAmount", 400))
                .get("pendingCountId").asString();
        JsonNode rejected = call("POST", "/petty-cash-funds/" + id + "/counts/" + rejectId + "/reject",
                Map.of("notes", "recount"), checkerToken).body();
        assertThat(rejected.get("balance").asDouble()).isEqualTo(487);
    }

    @Test
    @DisplayName("replenish: capped at the float, not from another fund, two at once top up once; inactive fund is shut")
    void replenishAndInactive() {
        String id = fund(0);
        String other = fund(0);
        String otherAcc = ok(200, "GET", "/petty-cash-funds/" + other, null).get("accountId").asString();
        Res over = money(adminToken, "POST", "/petty-cash-funds/" + id + "/replenish", Map.of("sourceAccountId", bank,
                "amount", 600));
        assertThat(over.status()).as(over.raw().body()).isEqualTo(400);
        Res fromFund = money(adminToken, "POST", "/petty-cash-funds/" + id + "/replenish", Map.of("sourceAccountId",
                otherAcc));
        assertThat(fromFund.status()).as(fromFund.raw().body()).isEqualTo(400);

        int[] s = race(() -> money(adminToken, "POST", "/petty-cash-funds/" + id + "/replenish",
                Map.of("sourceAccountId", bank)), () -> money(checkerToken, "POST", "/petty-cash-funds/" + id
                        + "/replenish", Map.of("sourceAccountId", bank)));
        assertThat(s[0] >= 500 || s[1] >= 500).as("%d %d", s[0], s[1]).isFalse();
        JsonNode f = ok(200, "GET", "/petty-cash-funds/" + id, null);
        assertThat(f.get("balance").asDouble()).isEqualTo(500);

        ok(200, "PATCH", "/petty-cash-funds/" + id, Map.of("isActive", false));
        assertThat(money(adminToken, "POST", "/petty-cash-funds/" + id + "/counts", Map.of("countedAmount", 500))
                .status()).isEqualTo(400);
        Res pay = money(adminToken, "POST", "/expenses", Map.of("title", "Tea " + sfx(), "amount", 10, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CASH", "paymentMethod", "CASH", "accountId",
                f.get("accountId").asString(), "categoryId", category));
        assertThat(pay.status()).as(pay.raw().body()).isEqualTo(400);
        assertThat(pay.raw().body()).contains("inactive");
    }

    @Test
    @DisplayName("accruals debit expense accounts only; an unknown category is a 400")
    void accrualAccounts() {
        String day = LocalDate.now().toString();
        Res toBank = money(adminToken, "POST", "/expense-accruals", Map.of("title", "Bad " + sfx(), "amount", 50,
                "accountId", bank, "accrualDate", day));
        assertThat(toBank.status()).as(toBank.raw().body()).isEqualTo(400);
        Res unknown = money(adminToken, "POST", "/expense-accruals", Map.of("title", "Bad " + sfx(), "amount", 50,
                "categoryId", UUID.randomUUID().toString(), "accrualDate", day));
        assertThat(unknown.status()).as(unknown.raw().body()).isEqualTo(400);
        okMoney(adminToken, "/expense-accruals", Map.of("title", "Power " + sfx(), "amount", 50, "accountId",
                expenseAcc, "accrualDate", day));
    }

    @Test
    @DisplayName("toggling a limit keeps its scope; category ledgers are classified; a used category is not deleted")
    void limitsAndCategories() {
        String limit = ok(201, "POST", "/expense-limits", Map.of("name", "Scoped " + sfx(), "categoryId", category,
                "amount", 1000, "action", "block")).get("id").asString();
        JsonNode toggled = ok(200, "PATCH", "/expense-limits/" + limit, Map.of("isActive", false));
        assertThat(toggled.get("categoryId").asString()).isEqualTo(category);
        assertThat(toggled.get("isActive").asBoolean()).isFalse();

        assertThat(as("POST", "/expense-categories", Map.of("name", "Bank " + sfx(), "ledgerAccountId", bank))
                .status()).isEqualTo(400);
        assertThat(as("POST", "/expense-categories", Map.of("name", "Cap " + sfx(), "ledgerAccountId", expenseAcc,
                "canCapitalise", true, "assetAccountId", expenseAcc)).status()).isEqualTo(400);

        String used = ok(201, "POST", "/expense-categories", Map.of("name", "Used " + sfx(), "ledgerAccountId",
                expenseAcc)).get("id").asString();
        Map<String, Object> body = credit(20);
        body.put("categoryId", used);
        okMoney(adminToken, "/expenses", body);
        Res del = as("DELETE", "/expense-categories/" + used, null);
        assertThat(del.status()).as(del.raw().body()).isEqualTo(400);
    }

    @Test
    @DisplayName("document-reversal pair on: whoever raised an expense does not void it")
    void voidSeparated() {
        boolean was = false;
        for (JsonNode r : ok(200, "GET", "/approval-controls/sod-rules", null)) {
            if ("document_reversal".equals(r.get("pairKey").asString())) {
                was = r.get("isActive").asBoolean();
            }
        }
        boolean wasOn = was;
        Res on = as("PUT", "/approval-controls/sod-rules/document_reversal", Map.of("isActive", true));
        assertThat(on.status()).as(on.raw().body()).isLessThan(300);
        try {
            String id = okMoney(adminToken, "/expenses", credit(30)).get("id").asString();
            Res own = money(adminToken, "POST", "/expenses/" + id + "/void", Map.of("voidReason", "mine"));
            assertThat(own.status()).as(own.raw().body()).isEqualTo(403);
            okMoney(checkerToken, "/expenses/" + id + "/void", Map.of("voidReason", "checked"));
        } finally {
            as("PUT", "/approval-controls/sod-rules/document_reversal", Map.of("isActive", wasOn));
        }
    }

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
}
