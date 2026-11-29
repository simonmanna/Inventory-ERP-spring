package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.IntFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * POS remediation W7: loyalty points, store credit and customer tabs read a balance and write a new one. Without a
 * per-customer lock two tills at once lost an update (a charge vanished from the balance while its ledger row stayed) or
 * redeemed the same points twice. Contract and messages are unchanged; only concurrent calls now serialise.
 */
class PosLoyaltyLockingIT extends ApiTestSupport {

    String customer() {
        String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        return ok(201, "POST", "/partners", Map.of("code", "LK-" + sfx, "name", "Lock " + sfx, "isCustomer", true))
                .get("id").asString();
    }

    static List<Res> race(int n, IntFunction<Res> body) {
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Res>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int idx = i;
            fs.add(CompletableFuture.supplyAsync(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return body.apply(idx);
            }));
        }
        go.countDown();
        return fs.stream().map(CompletableFuture::join).toList();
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
        assertThat(ok).as("100 points pay for two redemptions of 50 at most").isLessThanOrEqualTo(2);
        BigDecimal spent = jdbc.sql("SELECT coalesce(-sum(delta), 0) FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ?"
                + " AND delta < 0").param(c).query(BigDecimal.class).single();
        assertThat(spent).isEqualByComparingTo(new BigDecimal(50 * ok));
        BigDecimal last = jdbc.sql("SELECT \"balanceAfter\" FROM \"LoyaltyLedger\" WHERE \"partnerId\" = ?"
                + " ORDER BY \"createdAt\" DESC, \"balanceAfter\" ASC LIMIT 1").param(c).query(BigDecimal.class).single();
        assertThat(last).as("ledger balance never negative").isGreaterThanOrEqualTo(BigDecimal.ZERO);
    }
}
