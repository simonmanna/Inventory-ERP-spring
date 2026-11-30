package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.pos.application.PosPrintJobService;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * POS remediation W6: the failure and concurrency cases a restaurant hits on a busy night — a create whose response
 * was lost, two waiters on one table, a split racing the tab settle, the kitchen printer down at checkout, a server
 * that dies mid-send, and a disabled station. Each must end with no lost lines, no double payment and no silent loss.
 */
class PosResilienceW6IT extends ApiTestSupport {

    static final AtomicInteger NUMBER = new AtomicInteger((int) (Math.random() * 1000) * 1000 + 800_000);

    @Autowired
    PosPrintJobService jobs;

    String sfx;
    String productId;
    String registerId;
    String sessionId;
    final List<String> orders = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "W6-" + sfx, "name", "W6 Soup " + sfx,
                "productType", "service", "salesPrice", 5000)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "W6-" + sfx, "name", "W6 till " + sfx))
                .get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        for (String id : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status NOT IN ('closed', 'cancelled')")
                    .param(id).update();
        }
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    String table() {
        int n = NUMBER.incrementAndGet();
        return ok(201, "POST", "/pos/tables", Map.of("name", "W6 " + n, "number", n)).get("id").asString();
    }

    Map<String, Object> line(String description, int qty) {
        return Map.of("productId", productId, "description", description, "quantity", qty, "unitPrice", 5000);
    }

    Res keyed(String method, String path, Object body, String key) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", key));
    }

    static List<Res> race(int n, IntFunction<Res> body) {
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Res>> fs = new ArrayList<>();
        // A thread per caller: the common pool may have one worker on a small CI runner and run them one by one.
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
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

    static String deadConnection() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return "127.0.0.1:" + s.getLocalPort();
        }
    }

    BigDecimal paid(String orderId) {
        return jdbc.sql("SELECT coalesce(sum(pa.amount), 0) FROM \"PaymentAllocation\" pa WHERE pa.\"invoiceId\" IN"
                + " (SELECT id FROM \"Invoice\" WHERE \"orderId\" = ? UNION SELECT \"invoiceId\" FROM \"Order\" WHERE id = ?)")
                .params(orderId, orderId).query(BigDecimal.class).single();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("a create retried after its response was lost returns the same order (no orphan open order)")
    void createRetryIsIdempotent() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId", sessionId,
                "lines", List.of(line("Soup", 1)));
        Res first = keyed("POST", "/pos/orders", body, key);
        Res retry = keyed("POST", "/pos/orders", body, key);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        String id = first.body().get("id").asString();
        orders.add(id);
        assertThat(retry.status()).isEqualTo(201);
        orders.add(retry.body().get("id").asString());
        assertThat(retry.body().get("id").asString()).as("the retry replays the first create").isEqualTo(id);
    }

    @Test
    @DisplayName("#113: a create refused with a 4xx keeps nothing reserved — the same key re-runs and answers again")
    void refusedCreateReleasesKey() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> bad = Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                UUID.randomUUID().toString(), "lines", List.of(line("Soup", 1)));
        Res first = keyed("POST", "/pos/orders", bad, key);
        assertThat(first.status()).as(first.raw().body()).isBetween(400, 499);
        Res again = keyed("POST", "/pos/orders", bad, key);
        assertThat(again.status()).as("not OPERATION_PENDING: " + again.raw().body()).isEqualTo(first.status());
    }

    @Test
    @DisplayName("#113: the key names the sale — a retry with more lines returns the order already made, never a second")
    void retryWithMoreLinesReturnsFirstOrder() {
        String key = UUID.randomUUID().toString();
        Res first = keyed("POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(line("Soup", 1))), key);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        String id = first.body().get("id").asString();
        orders.add(id);
        Res retry = keyed("POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(line("Soup", 1), line("Bread", 1))), key);
        assertThat(retry.status()).as(retry.raw().body()).isEqualTo(201);
        orders.add(retry.body().get("id").asString());
        assertThat(retry.body().get("id").asString()).as("same order; the client then saves the new line").isEqualTo(id);
    }

    @Test
    @DisplayName("two waiters save the same table at once: one wins, the other is told to reload; no mixed lines")
    void twoWaitersOneTable() {
        String tableId = table();
        JsonNode tab = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line("Bread", 1)), "newRound", true));
        orders.add(tab.get("id").asString());
        double version = tab.get("version").asDouble();
        List<Res> res = race(2, i -> as("POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "expectedVersion", version, "lines", List.of(line("Bread", 1), line(i == 0 ? "Steak" : "Fish", 1)))));
        long won = res.stream().filter(r -> r.status() == 201).count();
        assertThat(won).as(res.get(0).raw().body() + " | " + res.get(1).raw().body()).isEqualTo(1);
        Res lost = res.stream().filter(r -> r.status() != 201).findFirst().orElseThrow();
        assertThat(lost.status()).isBetween(400, 409);
        List<String> lines = jdbc.sql("SELECT description FROM \"OrderItem\" WHERE \"orderId\" = ? AND NOT cancelled"
                + " ORDER BY description").param(tab.get("id").asString()).query(String.class).list();
        assertThat(lines).hasSize(2).contains("Bread");
        assertThat(lines.contains("Steak") ^ lines.contains("Fish")).as("exactly one waiter's line, never both: " + lines)
                .isTrue();
    }

    @Test
    @DisplayName("a split racing the tab settle: never both — at most one full payment, nothing over-collected")
    void splitRacesTabSettle() {
        String tableId = table();
        JsonNode tab = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line("Soup", 2)), "newRound", true));
        String orderId = tab.get("id").asString();
        orders.add(orderId);
        List<Res> res = race(2, i -> i == 0
                ? as("POST", "/pos/tabs/" + tableId + "/split/equal", Map.of("count", 2))
                : keyed("POST", "/pos/tabs/" + tableId + "/settle", Map.of("cashSessionId", sessionId,
                        "tenders", List.of(Map.of("method", "cash", "amount", 10000))), UUID.randomUUID().toString()));
        boolean split = res.get(0).status() == 201;
        boolean settled = res.get(1).status() == 200;
        String both = res.get(0).raw().body() + " | " + res.get(1).raw().body();
        assertThat(split && settled).as("never both: " + both).isFalse();
        // #113 review: the race was really run — one side won, and the loser was refused cleanly (never a 5xx).
        assertThat(split || settled).as("one of them succeeds: " + both).isTrue();
        Res loser = split ? res.get(1) : res.get(0);
        assertThat(loser.status()).as("the loser is refused, not crashed: " + both).isBetween(400, 499);
        assertThat(paid(orderId)).as("never over-collected").isLessThanOrEqualTo(new BigDecimal("10000"));
    }

    @Test
    @DisplayName("kitchen printer down at dispatch: the KOT is queued (visible, retryable), and the sale still settles")
    void printerDownAtDispatch() throws IOException {
        String printerId = ok(201, "POST", "/pos/printers", Map.of("name", "W6 dead " + sfx, "kind", "kitchen",
                "deliveryMode", "server", "connection", deadConnection())).get("id").asString();
        String code = "w6" + UUID.randomUUID().toString().substring(0, 6);
        ok(201, "POST", "/pos/kitchen-stations", Map.of("name", "W6 " + code, "code", code, "printerId", printerId));
        String item = ok(201, "POST", "/pos/menu/items", Map.of("name", "W6 dish " + code, "basePrice", 5000,
                "isInventoryTracked", false, "stationCode", code)).get("id").asString();
        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(Map.of("menuItemId", item, "description", "Dish", "quantity", 1,
                        "unitPrice", 5000)))).get("id").asString();
        orders.add(orderId);
        Res kot = as("POST", "/pos/receipts/" + orderId + "/print-kot", Map.of());
        assertThat(kot.status()).as(kot.raw().body()).isIn(200, 201);
        assertThat(kot.body().toString()).as("never reported as printed").doesNotContain("\"printed\":true");
        Res settled = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId,
                "tenders", List.of(Map.of("method", "cash", "amount", 5000))), UUID.randomUUID().toString());
        assertThat(settled.status()).as(settled.raw().body()).isEqualTo(200);
        List<String> statuses = jdbc.sql("SELECT status FROM \"PosPrintJob\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).list();
        assertThat(statuses).as("ticket recorded, not lost").isNotEmpty().noneMatch("printed"::equals);
    }

    @Test
    @DisplayName("the API dies mid-send: the job is never re-sent on its own — it waits for a person (uncertain)")
    void crashMidSendIsUncertain() throws IOException {
        String printerId = ok(201, "POST", "/pos/printers", Map.of("name", "W6 crash " + sfx, "kind", "kitchen",
                "deliveryMode", "server", "connection", deadConnection())).get("id").asString();
        String jobId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PosPrintJob\" (id, \"organizationId\", \"printerId\", \"deliveryMode\", kind, payload,"
                + " status, attempts, \"maxAttempts\", \"leaseOwner\", \"leaseExpiresAt\", \"nextRetryAt\", \"updatedAt\")"
                + " VALUES (?, ?, ?, 'server', 'kot', 'TEST', 'printing', 1, 5, 'dead-replica', now() - interval '1 minute',"
                + " now(), now())").params(jobId, demoOrg, printerId).update();
        jobs.processDue();
        assertThat(jdbc.sql("SELECT status FROM \"PosPrintJob\" WHERE id = ?").param(jobId).query(String.class).single())
                .isEqualTo("uncertain");
        jobs.processDue();
        assertThat(jdbc.sql("SELECT attempts FROM \"PosPrintJob\" WHERE id = ?").param(jobId).query(Integer.class).single())
                .as("no automatic resend").isEqualTo(1);
    }

    @Test
    @DisplayName("a disabled kitchen station never swallows a ticket: the line still reaches the board")
    void disabledStationStillTickets() {
        String code = "w6d" + UUID.randomUUID().toString().substring(0, 5);
        String stationId = ok(201, "POST", "/pos/kitchen-stations", Map.of("name", "W6 off " + code, "code", code))
                .get("id").asString();
        String item = ok(201, "POST", "/pos/menu/items", Map.of("name", "W6 off dish " + code, "basePrice", 5000,
                "isInventoryTracked", false, "stationCode", code)).get("id").asString();
        jdbc.sql("UPDATE \"KitchenStation\" SET \"isActive\" = false WHERE id = ?").param(stationId).update();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(Map.of("menuItemId", item, "description", "Dish", "quantity", 1,
                        "unitPrice", 5000))));
        String orderId = ok(201, "POST", "/pos/orders", body).get("id").asString();
        orders.add(orderId);
        ok(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        assertThat(jdbc.sql("SELECT count(*) FROM \"KitchenTicket\" WHERE \"orderId\" = ?").param(orderId)
                .query(Long.class).single()).as("the ticket exists somewhere a cook can see it").isPositive();
    }
}
