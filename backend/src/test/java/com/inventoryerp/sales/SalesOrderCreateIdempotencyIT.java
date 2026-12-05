package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code POST /sales/orders} with an Idempotency-Key: a retried create never makes a second order. */
class SalesOrderCreateIdempotencyIT extends SaleTestBase {

    Map<String, String> headers(String key) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", key);
        return h;
    }

    Map<String, Object> body(String c, int qty) {
        return Map.of("partnerId", c, "branchId", branch, "lines", List.of(Map.of("productId", goods, "quantity", qty)));
    }

    long orders(String c) {
        return count("SELECT count(*) FROM \"SalesOrder\" WHERE \"organizationId\" = ? AND \"partnerId\" = ?", demoOrg, c);
    }

    @Test
    @DisplayName("same key and body twice: one order, the retry returns it")
    void sameKeyReplays() {
        String c = customer();
        String key = UUID.randomUUID().toString();
        Res first = call("POST", "/sales/orders", body(c, 3), headers(key));
        Res again = call("POST", "/sales/orders", body(c, 3), headers(key));
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        assertThat(again.status()).as(again.raw().body()).isLessThan(300);
        assertThat(again.body().get("id").asString()).isEqualTo(first.body().get("id").asString());
        assertThat(orders(c)).isEqualTo(1);
    }

    @Test
    @DisplayName("same key with a different body is refused")
    void sameKeyDifferentBody() {
        String c = customer();
        String key = UUID.randomUUID().toString();
        assertThat(call("POST", "/sales/orders", body(c, 3), headers(key)).status()).isEqualTo(201);
        Res other = call("POST", "/sales/orders", body(c, 4), headers(key));
        assertThat(other.status()).isEqualTo(409);
        assertThat(message(other)).contains("was previously used with a different request body");
        assertThat(orders(c)).isEqualTo(1);
    }

    @Test
    @DisplayName("concurrent creates with one key: one order")
    void concurrentSameKey() throws Exception {
        String c = customer();
        String key = UUID.randomUUID().toString();
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Res>> calls = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                calls.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return call("POST", "/sales/orders", body(c, 5), headers(key));
                }, pool));
            }
            go.countDown();
            for (CompletableFuture<Res> f : calls) {
                Res r = f.get();
                assertThat(r.status()).as(r.raw().body()).isIn(200, 201, 409);
            }
        }
        assertThat(orders(c)).isEqualTo(1);
    }

    @Test
    @DisplayName("without a key the create still works (other callers unchanged)")
    void noKey() {
        String c = customer();
        ok(201, "POST", "/sales/orders", body(c, 1));
        ok(201, "POST", "/sales/orders", body(c, 1));
        assertThat(orders(c)).isEqualTo(2);
    }
}
