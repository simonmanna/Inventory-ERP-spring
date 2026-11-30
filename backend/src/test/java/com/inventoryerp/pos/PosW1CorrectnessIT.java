package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS remediation W1 (restaurant readiness audit 2026-11-29): order guards, lock order, KDS transitions, concurrent
 * settlement and the split-bill permission. Each test reproduced a finding before its fix.
 */
class PosW1CorrectnessIT extends ApiTestSupport {

    static final AtomicInteger NUMBER = new AtomicInteger((int) (Math.random() * 1000) * 1000 + 700_000);

    String productId;
    String sessionId;
    String registerId;

    @BeforeAll
    void fixtures() {
        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "W1-" + suffix, "name", "W1 Burger " + suffix,
                "productType", "service", "salesPrice", 10000)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "W1REG-" + suffix, "name", "W1 till"))
                .get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    String table() {
        int n = NUMBER.incrementAndGet();
        return ok(201, "POST", "/pos/tables", Map.of("name", "W1 " + n, "number", n)).get("id").asString();
    }

    Map<String, Object> line(int qty) {
        return Map.of("productId", productId, "description", "Burger", "quantity", qty, "unitPrice", 10000);
    }

    String order(String tableId, int qty) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("orderType", tableId == null ? "takeaway" : "dine_in",
                "guestCount", 1, "cashSessionId", sessionId, "lines", List.of(line(qty))));
        if (tableId != null) {
            body.put("tableId", tableId);
        }
        return ok(201, "POST", "/pos/orders", body).get("id").asString();
    }

    Res keyed(String method, String path, Object body, String key) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", key));
    }

    Res cancel(String orderId) {
        return keyed("POST", "/pos/orders/" + orderId + "/cancel", Map.of("reason", "W1 test"),
                UUID.randomUUID().toString());
    }

    long tickets(String orderId) {
        return jdbc.sql("SELECT count(*) FROM \"KitchenTicket\" WHERE \"orderId\" = ?").param(orderId).query(Long.class)
                .single();
    }

    String kitchenStatus(String orderId) {
        return jdbc.sql("SELECT \"kitchenStatus\"::text FROM \"OrderItem\" WHERE \"orderId\" = ? AND NOT cancelled"
                + " ORDER BY \"createdAt\" LIMIT 1").param(orderId).query(String.class).single();
    }

    /** Run {@code n} copies of {@code body} released together. */
    static List<Res> race(int n, java.util.function.IntFunction<Res> body) {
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

    // ------------------------------------------------------------------ order guards

    @Test
    @DisplayName("fire-kitchen on a cancelled order is refused and raises no kitchen ticket")
    void fireKitchenRefusesCancelledOrder() {
        String orderId = order(null, 1);
        assertThat(cancel(orderId).status()).isIn(200, 201);
        Res fired = as("POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        assertThat(fired.status()).as(fired.raw().body()).isEqualTo(409);
        assertThat(fired.body().get("message").asString()).isEqualTo("Order is cancelled");
        assertThat(tickets(orderId)).isZero();
    }

    @Test
    @DisplayName("reopen is refused while the table already holds another open tab")
    void reopenRefusesSecondOpenTab() {
        String tableId = table();
        String first = order(tableId, 1);
        assertThat(cancel(first).status()).isIn(200, 201);
        String second = order(tableId, 1);
        String secondNumber = ok(200, "GET", "/pos/orders/" + second, null).get("orderNumber").asString();
        Res reopened = as("POST", "/pos/orders/" + first + "/reopen", null);
        assertThat(reopened.status()).as(reopened.raw().body()).isEqualTo(409);
        assertThat(reopened.body().get("message").asString())
                .isEqualTo("Table already has an open order (" + secondNumber + ")");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Order\" WHERE \"tableId\" = ? AND status::text <> 'cancelled'")
                .param(tableId).query(Long.class).single()).isEqualTo(1);
        // With the other tab gone the reopen goes through.
        assertThat(cancel(second).status()).isIn(200, 201);
        assertThat(as("POST", "/pos/orders/" + first + "/reopen", null).status()).isIn(200, 201);
    }

    @Test
    @DisplayName("opposite merges at the same moment never deadlock: one wins, the other sees a cancelled source")
    void oppositeMergesDoNotDeadlock() {
        for (int round = 0; round < 6; round++) {
            String a = order(null, 1);
            String b = order(null, 1);
            List<Res> results = race(2, i -> i == 0
                    ? as("POST", "/pos/orders/" + a + "/merge", Map.of("sourceOrderId", b))
                    : as("POST", "/pos/orders/" + b + "/merge", Map.of("sourceOrderId", a)));
            List<Integer> statuses = results.stream().map(Res::status).toList();
            assertThat(statuses).as(String.valueOf(results.stream().map(r -> r.raw().body()).toList()))
                    .containsExactlyInAnyOrder(201, 409);
            Res loser = results.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
            assertThat(loser.body().get("message").asString()).as("a deadlock surfaces as a collision")
                    .isEqualTo("Order is cancelled");
        }
    }

    // ------------------------------------------------------------------ KDS

    @Test
    @DisplayName("two KDS screens starting the same ticket at once: exactly one wins, the other is told it moved on")
    void kdsTransitionRace() {
        String orderId = order(null, 1);
        ok(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        String ticketId = jdbc.sql("SELECT id FROM \"KitchenTicket\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).single();
        for (String action : List.of("start", "ready")) {
            List<Res> results = race(2, i -> as("POST", "/pos/kds/tickets/" + ticketId + "/transition",
                    Map.of("action", action)));
            assertThat(results.stream().map(Res::status).toList()).as(action)
                    .containsExactlyInAnyOrder(201, 400);
            Res loser = results.stream().filter(r -> r.status() == 400).findFirst().orElseThrow();
            assertThat(loser.body().get("message").asString()).startsWith("Cannot " + action + " a ");
        }
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'KitchenTicket'"
                + " AND \"entityId\" = ?").param(ticketId).query(Long.class).single())
                .as("one audit row per applied transition").isEqualTo(2);
    }

    @Test
    @DisplayName("KDS progress is mirrored onto the order line: sent → preparing → ready → served")
    void kdsMirrorsKitchenStatus() {
        String orderId = order(null, 2);
        assertThat(kitchenStatus(orderId)).isEqualTo("pending");
        ok(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        assertThat(kitchenStatus(orderId)).isEqualTo("sent");
        String ticketId = jdbc.sql("SELECT id FROM \"KitchenTicket\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).single();
        ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "start"));
        assertThat(kitchenStatus(orderId)).isEqualTo("preparing");
        ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "ready"));
        assertThat(kitchenStatus(orderId)).isEqualTo("ready");
        ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "recall", "reason", "cold"));
        assertThat(kitchenStatus(orderId)).isEqualTo("preparing");
        ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "ready"));
        ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "serve"));
        assertThat(kitchenStatus(orderId)).isEqualTo("served");
    }

    @Test
    @DisplayName("a line on two tickets shows the least advanced one: round 2 new keeps it at sent")
    void kdsMirrorUsesLeastAdvancedTicket() {
        String tableId = table();
        ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId, "guestCount", 1,
                "newRound", true, "lines", List.of(line(1))));
        String orderId = ok(200, "GET", "/pos/tabs/" + tableId, null).get("id").asString();
        ok(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        String first = jdbc.sql("SELECT id FROM \"KitchenTicket\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).single();
        ok(201, "POST", "/pos/kds/tickets/" + first + "/transition", Map.of("action", "start"));
        ok(201, "POST", "/pos/kds/tickets/" + first + "/transition", Map.of("action", "ready"));
        assertThat(kitchenStatus(orderId)).isEqualTo("ready");
        // One more of the same line: a second ticket for the delta.
        JsonNode tab = ok(200, "GET", "/pos/tabs/" + tableId, null);
        ok(200, "PUT", "/pos/orders/" + orderId + "/items", Map.of("expectedVersion", tab.get("version").asInt(),
                "lines", List.of(line(2))));
        ok(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        assertThat(tickets(orderId)).isEqualTo(2);
        assertThat(kitchenStatus(orderId)).isEqualTo("sent");
        ok(201, "POST", "/pos/kds/tickets/" + first + "/transition", Map.of("action", "serve"));
        assertThat(kitchenStatus(orderId)).as("the undelivered round still holds it back").isEqualTo("sent");
    }

    // ------------------------------------------------------------------ settlement

    BigDecimal paidOn(String orderId) {
        return jdbc.sql("SELECT coalesce(sum(pa.amount), 0) FROM \"PaymentAllocation\" pa JOIN \"Order\" o"
                + " ON o.\"invoiceId\" = pa.\"invoiceId\" WHERE o.id = ?").param(orderId).query(BigDecimal.class)
                .single();
    }

    long invoicesFor(String orderId) {
        return jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"orderId\" = ?").param(orderId).query(Long.class)
                .single();
    }

    @Test
    @DisplayName("two terminals settle the same order with different keys: exactly one payment, one invoice")
    void concurrentSettleDifferentKeys() {
        for (int round = 0; round < 4; round++) {
            String orderId = order(null, 1);
            Map<String, Object> body = Map.of("cashSessionId", sessionId, "tenders",
                    List.of(Map.of("method", "cash", "amount", 10000)));
            List<Res> results = race(2, i -> keyed("POST", "/pos/orders/" + orderId + "/settle", body,
                    UUID.randomUUID().toString()));
            List<Integer> statuses = results.stream().map(Res::status).toList();
            assertThat(statuses).as(String.valueOf(results.stream().map(r -> r.raw().body()).toList())).contains(200);
            assertThat(statuses.stream().filter(s -> s == 200).count()).as("exactly one settle succeeds").isEqualTo(1);
            assertThat(invoicesFor(orderId)).isEqualTo(1);
            assertThat(paidOn(orderId)).isEqualByComparingTo("10000");
        }
    }

    @Test
    @DisplayName("the same settle sent twice in parallel with one key: one payment, both answers agree or one waits")
    void concurrentSettleSameKey() {
        String orderId = order(null, 1);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", 10000)));
        List<Res> results = race(2, i -> keyed("POST", "/pos/orders/" + orderId + "/settle", body, key));
        assertThat(results.stream().map(Res::status).toList()).as(String.valueOf(results.stream().map(r -> r.raw().body()).toList()))
                .allMatch(s -> s == 200 || s == 409);
        assertThat(results.stream().filter(r -> r.status() == 200).count()).isGreaterThanOrEqualTo(1);
        assertThat(invoicesFor(orderId)).isEqualTo(1);
        assertThat(paidOn(orderId)).isEqualByComparingTo("10000");
        Res replay = keyed("POST", "/pos/orders/" + orderId + "/settle", body, key);
        assertThat(replay.status()).isEqualTo(200);
        assertThat(paidOn(orderId)).isEqualByComparingTo("10000");
    }

    // ------------------------------------------------------------------ authorization

    @Test
    @DisplayName("split-bill needs pos:checkout (deviation: Nest left it open to any signed-in user)")
    void splitBillNeedsPermission() {
        String tableId = table();
        String orderId = order(tableId, 2);
        Map<String, Object> body = Map.of("sourceOrderId", orderId, "splits", List.of());
        Res denied = call("POST", "/pos/tables/" + tableId + "/split-bill", body, weakToken());
        assertThat(denied.status()).as(denied.raw().body()).isEqualTo(403);
        assertThat(denied.body().get("message").asString())
                .isEqualTo("Missing required permission(s): " + Permissions.POS__CHECKOUT);
        Res allowed = call("POST", "/pos/tables/" + tableId + "/split-bill", body,
                tokenHolding(Permissions.POS__CHECKOUT));
        assertThat(allowed.status()).as("the permission lets the request reach validation").isNotEqualTo(403);
    }
}
