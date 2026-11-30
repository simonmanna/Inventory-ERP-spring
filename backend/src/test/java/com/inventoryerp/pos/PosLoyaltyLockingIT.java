package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.pos.application.PosLoyaltyService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * POS remediation W7: loyalty points, store credit and customer tabs read a balance and write a new one. Without a
 * per-customer lock two tills at once lost an update (a charge vanished from the balance while its ledger row stayed) or
 * redeemed the same points twice. Contract and messages are unchanged; only concurrent calls now serialise.
 */
class PosLoyaltyLockingIT extends ApiTestSupport {

    @Autowired
    PosLoyaltyService loyalty;

    @Autowired
    PlatformTransactionManager txm;

    String customer() {
        String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        return ok(201, "POST", "/partners", Map.of("code", "LK-" + sfx, "name", "Lock " + sfx, "isCustomer", true))
                .get("id").asString();
    }

    static List<Res> race(int n, IntFunction<Res> body) {
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Res>> fs = new ArrayList<>();
        // #114 review: a thread per caller — the common pool may have one worker on a small CI runner.
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < n; i++) {
            int idx = i;
            fs.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return body.apply(idx);
            }, pool));
        }
        go.countDown();
        try {
            return fs.stream().map(CompletableFuture::join).toList();
        } finally {
            pool.shutdown();
        }
    }

    @Test
    @DisplayName("parallel tab charges: the balance equals the sum of the charges and the ledger's last balance")
    void parallelTabCharges() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/tab/open", Map.of("partnerId", c, "creditLimit", 0));
        List<Res> res = race(8, i -> as("POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId",
                "doc-" + i, "amount", 1000)));
        assertThat(res).allMatch(r -> r.status() == 201);
        BigDecimal balance = jdbc.sql("SELECT balance FROM \"CustomerTab\" WHERE \"partnerId\" = ? AND \"isOpen\"")
                .param(c).query(BigDecimal.class).single();
        assertThat(balance).as("no lost update").isEqualByComparingTo("8000");
        assertThat(jdbc.sql("SELECT count(*) FROM \"CustomerTab\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).as("one tab").isEqualTo(1);
        assertThat(jdbc.sql("SELECT max(\"balanceAfter\") FROM \"CustomerTabLedger\" l JOIN \"CustomerTab\" t"
                + " ON t.id = l.\"tabId\" WHERE t.\"partnerId\" = ?").param(c).query(BigDecimal.class).single())
                .isEqualByComparingTo("8000");
    }

    @Test
    @DisplayName("parallel point redemptions never spend more points than the customer has")
    void parallelRedemptions() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/program/ensure", null);
        // 100 points (pointsPerCurrency 0.01 → 10 000 earns 100).
        ok(201, "POST", "/pos/loyalty/earn", Map.of("partnerId", c, "documentId", "seed-" + c, "amount", 10000));
        List<Res> res = race(6, i -> as("POST", "/pos/loyalty/redeem", Map.of("partnerId", c, "points", 50)));
        long ok = res.stream().filter(r -> r.status() == 201).count();
        assertThat(ok).as("100 points pay for exactly two redemptions of 50").isEqualTo(2);
        assertThat(res.stream().filter(r -> r.status() != 201)).as("the rest are refused for want of points")
                .allMatch(r -> r.status() == 400 && r.raw().body().contains("Insufficient points"));
        BigDecimal spent = jdbc.sql("SELECT coalesce(-sum(delta), 0) FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ?"
                + " AND delta < 0").param(c).query(BigDecimal.class).single();
        assertThat(spent).isEqualByComparingTo(new BigDecimal(50 * ok));
        BigDecimal last = jdbc.sql("SELECT \"balanceAfter\" FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ?"
                + " ORDER BY \"createdAt\" DESC, \"balanceAfter\" ASC LIMIT 1").param(c).query(BigDecimal.class).single();
        assertThat(last).as("ledger balance never negative").isGreaterThanOrEqualTo(BigDecimal.ZERO);
    }

    BigDecimal tabBalance(String c) {
        return jdbc.sql("SELECT balance FROM \"CustomerTab\" WHERE \"partnerId\" = ? AND \"isOpen\"").param(c)
                .query(BigDecimal.class).single();
    }

    BigDecimal points(String c) {
        return jdbc.sql("SELECT coalesce(sum(delta), 0) FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ?").param(c)
                .query(BigDecimal.class).single();
    }

    String fundingAccount() {
        return jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.key IN ('bank', 'operating_expense') AND a.\"isPostable\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL AND a.id NOT IN (SELECT \"defaultAccountId\""
                + " FROM \"CashRegister\" WHERE \"defaultAccountId\" IS NOT NULL) ORDER BY a.code LIMIT 1")
                .param(demoOrg).query(String.class).single();
    }

    @Test
    @DisplayName("initial balance: parallel first charges with no tab open create one tab holding every charge")
    void parallelFirstChargesCreateOneTab() {
        String c = customer();
        List<Res> res = race(6, i -> as("POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId",
                "first-" + i, "amount", 500)));
        assertThat(res).as(res.stream().map(r -> r.raw().body()).toList().toString()).allMatch(r -> r.status() == 201);
        assertThat(jdbc.sql("SELECT count(*) FROM \"CustomerTab\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).as("one tab").isEqualTo(1);
        assertThat(tabBalance(c)).isEqualByComparingTo("3000");
    }

    @Test
    @DisplayName("initial balance: parallel tab opens for one customer open exactly one tab")
    void parallelOpensOneTab() {
        String c = customer();
        List<Res> res = race(5, i -> as("POST", "/pos/loyalty/tab/open", Map.of("partnerId", c, "creditLimit", 0)));
        assertThat(res).allMatch(r -> r.status() == 201);
        assertThat(res.stream().map(r -> r.body().get("id").asString()).distinct().count()).as("same tab").isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM \"CustomerTab\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).isEqualTo(1);
    }

    @Test
    @DisplayName("initial balance: parallel first earns for a new customer add up, each ledger row has its own balance")
    void parallelFirstEarns() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/program/ensure", null);
        List<Res> res = race(5, i -> as("POST", "/pos/loyalty/earn", Map.of("partnerId", c, "documentId", "e-" + i,
                "amount", 10000)));
        assertThat(res).allMatch(r -> r.status() == 201);
        assertThat(points(c)).isEqualByComparingTo("500");
        List<BigDecimal> after = jdbc.sql("SELECT \"balanceAfter\" FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ?"
                + " ORDER BY \"balanceAfter\"").param(c).query(BigDecimal.class).list();
        assertThat(after).as("a running balance, no two rows read the same old balance")
                .usingElementComparator(BigDecimal::compareTo).containsExactly(new BigDecimal("100"),
                        new BigDecimal("200"), new BigDecimal("300"), new BigDecimal("400"), new BigDecimal("500"));
    }

    @Test
    @DisplayName("initial balance: parallel first store-credit issues create one credit row holding every issue")
    void parallelFirstCreditIssues() {
        String c = customer();
        String funding = fundingAccount();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        List<Res> res = race(4, i -> as("POST", "/pos/loyalty/credit/issue", Map.of("partnerId", c, "amount", 1000,
                "source", "gift_card", "fundingAccountId", funding)));
        assertThat(res).as(res.stream().map(r -> r.raw().body()).toList().toString()).allMatch(r -> r.status() == 201);
        assertThat(jdbc.sql("SELECT count(*) FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(c)
                .query(BigDecimal.class).single()).isEqualByComparingTo("4000");
    }

    @Test
    @DisplayName("parallel store-credit redemptions never spend more than the balance")
    void parallelCreditRedemptions() {
        String c = customer();
        ok(200, "PUT", "/settings/pos.storeCreditIssueLimit", Map.of("value", 50000));
        ok(201, "POST", "/pos/loyalty/credit/issue", Map.of("partnerId", c, "amount", 1000, "source", "gift_card",
                "fundingAccountId", fundingAccount()));
        List<Res> res = race(5, i -> as("POST", "/pos/loyalty/credit/redeem", Map.of("partnerId", c, "amount", 300,
                "documentId", "r-" + i)));
        long ok = res.stream().filter(r -> r.status() == 201).count();
        assertThat(ok).isEqualTo(3);
        assertThat(jdbc.sql("SELECT balance FROM \"StoreCredit\" WHERE \"partnerId\" = ?").param(c)
                .query(BigDecimal.class).single()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("different customers in parallel: every call succeeds and each customer's balance is right")
    void differentCustomersDoNotInterfere() {
        ok(201, "POST", "/pos/loyalty/program/ensure", null);
        List<String> cs = List.of(customer(), customer(), customer(), customer());
        // 4 customers × (2 tab charges + 2 earns), all released at once.
        List<Res> res = race(16, i -> {
            String c = cs.get(i % 4);
            return i < 8 ? as("POST", "/pos/loyalty/tab/charge", Map.of("partnerId", c, "documentId", "dc-" + i,
                    "amount", 700)) : as("POST", "/pos/loyalty/earn", Map.of("partnerId", c, "documentId", "de-" + i,
                    "amount", 10000));
        });
        assertThat(res).as(res.stream().map(r -> r.raw().body()).toList().toString()).allMatch(r -> r.status() == 201);
        for (String c : cs) {
            assertThat(tabBalance(c)).as("tab of %s", c).isEqualByComparingTo("1400");
            assertThat(points(c)).as("points of %s", c).isEqualByComparingTo("200");
        }
    }

    // ─────────────────────────── #114 review ───────────────────────────

    @Test
    @DisplayName("#114: the balance follows insert order under the lock, even when the latest row's time is ahead")
    void balanceFollowsInsertOrder() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/program/ensure", null);
        // A row stamped ahead of this server's clock (another replica's skew; same effect as two rows in one ms).
        jdbc.sql("INSERT INTO \"LoyaltyLedger\" (id, \"organizationId\", \"partnerId\", delta, \"balanceAfter\", reason,"
                + " \"createdAt\") VALUES (?, ?, ?, 100, 100, 'sale', now() + interval '5 seconds')")
                .params(UUID.randomUUID().toString(), demoOrg, c).update();
        ok(201, "POST", "/pos/loyalty/earn", Map.of("partnerId", c, "documentId", "o1-" + c, "amount", 10000));
        ok(201, "POST", "/pos/loyalty/earn", Map.of("partnerId", c, "documentId", "o2-" + c, "amount", 10000));
        assertThat(ok(200, "GET", "/pos/loyalty/balance/" + c, null).get("points").asDouble())
                .as("100 + 100 + 100, no earn lost").isEqualTo(300.0);
    }

    @Test
    @DisplayName("#114: a failed earn inside a sale's transaction never fails the sale (loyalty is best effort)")
    void failedEarnKeepsTheOuterTransaction() {
        String c = customer();
        ok(201, "POST", "/pos/loyalty/program/ensure", null);
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        Integer days = jdbc.sql("SELECT \"pointsExpireDays\" FROM \"LoyaltyProgram\" WHERE \"organizationId\" = ?"
                + " AND \"isActive\" LIMIT 1").param(demoOrg).query(Integer.class).single();
        String marker = UUID.randomUUID().toString();
        try {
            // An expiry far beyond Postgres' timestamp range makes the earn's INSERT fail inside the database.
            jdbc.sql("UPDATE \"LoyaltyProgram\" SET \"pointsExpireDays\" = 2000000000 WHERE \"organizationId\" = ?"
                    + " AND \"isActive\"").param(demoOrg).update();
            TransactionTemplate outer = new TransactionTemplate(txm);
            TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> outer.executeWithoutResult(st -> {
                jdbc.sql("INSERT INTO \"LoyaltyLedger\" (id, \"organizationId\", \"partnerId\", delta, \"balanceAfter\","
                        + " reason) VALUES (?, ?, ?, 0, 0, 'marker')").params(marker, demoOrg, c).update();
                try {
                    loyalty.earnPoints(c, "doc-" + marker, 10000, "sale");
                } catch (RuntimeException expected) {
                    // PosService.afterSettle logs and carries on
                }
            }));
        } finally {
            jdbc.sql("UPDATE \"LoyaltyProgram\" SET \"pointsExpireDays\" = ? WHERE \"organizationId\" = ? AND \"isActive\"")
                    .params(days, demoOrg).update();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM \"LoyaltyLedger\" WHERE id = ?").param(marker).query(Long.class)
                .single()).as("the sale's own work committed").isEqualTo(1);
    }
}
