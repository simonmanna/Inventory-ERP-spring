package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.invoicing.application.PaymentService;
import com.inventoryerp.invoicing.application.PaymentService.PaymentInput;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * POS remediation W8 (approved deviation): {@code StoreCredit} and {@code CustomerTab} are unique per customer, so a
 * credit spent to zero or a tab settled to zero is reused (reactivated / reopened) instead of a second row, which hit
 * the unique key (409). A refund to store credit leaves a positive balance usable.
 */
class PosLoyaltyReopenIT extends ApiTestSupport {

    @Autowired
    PaymentService payments;

    final List<String> registers = new java.util.ArrayList<>();
    String shiftId;

    /** Readiness 2026-12-08: a tab payment is a real payment, taken in an open shift. */
    String shift() {
        if (shiftId == null) {
            shiftId = openAdminShift("RO-T-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(), registers);
        }
        return shiftId;
    }

    @org.junit.jupiter.api.AfterAll
    void closeShift() {
        forceCloseSessions(registers);
    }

    String customer() {
        String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        return ok(201, "POST", "/partners", Map.of("code", "RO-" + sfx, "name", "Reopen " + sfx, "isCustomer", true))
                .get("id").asString();
    }

    String fundingAccount() {
        return jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key IN ('bank', 'operating_expense')"
                + " AND a.\"isPostable\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL"
                + " AND a.id NOT IN (SELECT \"defaultAccountId\""
                + " FROM \"CashRegister\" WHERE \"defaultAccountId\" IS NOT NULL) ORDER BY a.code LIMIT 1")
                .param(demoOrg).query(String.class).single();
    }

    Map<String, Object> issue(String c, int amount) {
        return Map.of("partnerId", c, "amount", amount, "source", "gift_card", "fundingAccountId", fundingAccount());
    }

    long rows(String table, String c) {
        return jdbc.sql("SELECT count(*) FROM \"" + table + "\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single();
    }

    BigDecimal creditBalance(String c) {
        return new BigDecimal(ok(200, "GET", "/pos/loyalty/credit/" + c, null).get("balance").asString());
    }

    @Test
    @DisplayName("store credit spent to zero is reissued on the same row and is usable again")
    void reissueAfterSpentToZero() {
        String c = customer();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        ok(201, "POST", "/pos/loyalty/credit/issue", issue(c, 1000));
        ok(201, "POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 1000));
        Res again = as("POST", "/pos/loyalty/credit/issue", issue(c, 500));
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
        assertThat(creditBalance(c)).isEqualByComparingTo("500");
        ok(201, "POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 200));
        assertThat(creditBalance(c)).isEqualByComparingTo("300");
        assertThat(rows("StoreCredit", c)).as("one credit row").isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM \"StoreCreditLedger\" l JOIN \"StoreCredit\" s"
                + " ON s.id = l.\"storeCreditId\" WHERE s.\"partnerId\" = ?").param(c).query(Long.class).single())
                .as("ledger history kept").isEqualTo(4);
    }

    @Test
    @DisplayName("a refund to store credit after the balance reached zero leaves the credit usable")
    void refundAfterZeroIsUsable() {
        String c = customer();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        ok(201, "POST", "/pos/loyalty/credit/issue", issue(c, 1000));
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class)
                .single();
        String today = LocalDate.now().toString();
        AtomicReference<String> receiptId = new AtomicReference<>();
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> receiptId.set((String) payments
                .createReceipt(new PaymentInput(c, today, new BigDecimal("400"), "store_credit", null, "spend",
                        null, List.of(), null, null, null, null), false, true).get("id")));
        ok(201, "POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 600));
        assertThat(creditBalance(c)).isEqualByComparingTo("0");
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> payments.createCustomerRefund(
                new PaymentInput(c, today, new BigDecimal("400"), "store_credit", null, "refund", null, List.of(),
                        null, null, null, receiptId.get()), false, true));
        assertThat(creditBalance(c)).as("refunded credit is visible").isEqualByComparingTo("400");
        Res redeem = as("POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 400));
        assertThat(redeem.status()).as(redeem.raw().body()).isEqualTo(201);
        assertThat(rows("StoreCredit", c)).isEqualTo(1);
    }

    @Test
    @DisplayName("a tab settled to zero reopens on the same row for open and for charge")
    void tabReopensAfterSettle() {
        String c = customer();
        String id = ok(201, "POST", "/pos/loyalty/tab/open", Map.of("partnerId", c, "creditLimit", 5000)).get("id")
                .asString();
        ok(201, "POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "t1-" + c, "amount", 1000));
        ok(201, "POST", "/pos/loyalty/tab/settle", Map.of("partnerId", c, "amount", 1000, "cashSessionId", shift()));
        Res reopen = as("POST", "/pos/loyalty/tab/open", Map.of("partnerId", c));
        assertThat(reopen.status()).as(reopen.raw().body()).isEqualTo(201);
        assertThat(reopen.body().get("id").asString()).as("same tab row").isEqualTo(id);
        assertThat(reopen.body().get("isOpen").asBoolean()).isTrue();
        Res charge = as("POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "t2-" + c,
                "amount", 300));
        assertThat(charge.status()).as(charge.raw().body()).isEqualTo(201);
        assertThat(charge.body().get("balance").asDouble()).isEqualTo(300.0);
        assertThat(jdbc.sql("SELECT \"creditLimit\" FROM \"CustomerTab\" WHERE id = ?").param(id)
                .query(BigDecimal.class).single()).as("credit limit kept").isEqualByComparingTo("5000");
        ok(201, "POST", "/pos/loyalty/tab/settle", Map.of("partnerId", c, "amount", 300, "cashSessionId", shift()));
        Res chargeClosed = as("POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "t3-" + c,
                "amount", 200));
        assertThat(chargeClosed.status()).as(chargeClosed.raw().body()).isEqualTo(201);
        assertThat(chargeClosed.body().get("balance").asDouble()).isEqualTo(200.0);
        assertThat(rows("CustomerTab", c)).as("one tab row").isEqualTo(1);
    }

    @Test
    @DisplayName("parallel re-issue and re-open for one customer: no 409, one row each, balances add up")
    void parallelReuse() {
        String c = customer();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        ok(201, "POST", "/pos/loyalty/credit/issue", issue(c, 1000));
        ok(201, "POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 1000));
        ok(201, "POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "p0-" + c, "amount", 100));
        ok(201, "POST", "/pos/loyalty/tab/settle", Map.of("partnerId", c, "amount", 100, "cashSessionId", shift()));
        Map<String, Object> credit = issue(c, 1000);
        List<Res> res = PosLoyaltyLockingIT.race(12, i -> switch (i % 3) {
            case 0 -> as("POST", "/pos/loyalty/credit/issue", credit);
            case 1 -> as("POST", "/pos/loyalty/tab/open", Map.of("partnerId", c));
            default -> as("POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "p-" + i,
                    "amount", 250));
        });
        assertThat(res).as(res.stream().map(r -> r.raw().body()).toList().toString()).allMatch(r -> r.status() == 201);
        assertThat(rows("StoreCredit", c)).isEqualTo(1);
        assertThat(rows("CustomerTab", c)).isEqualTo(1);
        assertThat(creditBalance(c)).isEqualByComparingTo("4000");
        assertThat(jdbc.sql("SELECT balance FROM \"CustomerTab\" WHERE \"partnerId\" = ? AND \"isOpen\"").param(c)
                .query(BigDecimal.class).single()).isEqualByComparingTo("1000");
    }
}
