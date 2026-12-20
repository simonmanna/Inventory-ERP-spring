package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.pos.application.PosKdsService;
import com.inventoryerp.pos.application.PosRealtime;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * POS remediation W3 (ADR-S097): live updates that survive several API replicas and never put a long-lived token in a
 * URL. A change is announced over Postgres {@code NOTIFY} (a signal only — clients refetch), every replica relays it to
 * its own SSE clients, a rolled-back change announces nothing, streams are filtered by branch, and a stream opens with a
 * one-time short-lived ticket.
 */
class PosRealtimeIT extends ApiTestSupport {

    @Autowired
    PosRealtime realtime;

    @Autowired
    PlatformTransactionManager txm;

    @Autowired
    PosKdsService kds;

    /** An open SSE stream; its {@code data:} payloads land in {@link #events}. */
    final class Sse implements AutoCloseable {
        final int status;
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        final CompletableFuture<HttpResponse<Stream<String>>> future;

        Sse(String path) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                    .header("Accept", "text/event-stream").GET().build();
            future = HttpClient.newHttpClient().sendAsync(req, HttpResponse.BodyHandlers.ofLines());
            HttpResponse<Stream<String>> res = future.get(10, TimeUnit.SECONDS);
            status = res.statusCode();
            Thread t = new Thread(() -> {
                try {
                    res.body().forEach(line -> {
                        if (line.startsWith("data:")) {
                            try {
                                events.add(mapper.readTree(line.substring(5).trim()));
                            } catch (RuntimeException ignored) {
                                // not JSON
                            }
                        }
                    });
                } catch (RuntimeException closed) {
                    // stream closed
                }
            });
            t.setDaemon(true);
            t.start();
        }

        /**
         * The next signal of {@code kind}, or null after {@code seconds}. Others stay for a later call: every signal is
         * written by its own thread, so two that were sent one after the other may arrive in either order.
         */
        JsonNode next(String kind, String id, long seconds) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            List<JsonNode> others = new ArrayList<>();
            try {
                while (System.nanoTime() < until) {
                    JsonNode e = events.poll(200, TimeUnit.MILLISECONDS);
                    if (e != null && kind.equals(e.path("kind").asString(""))
                            && (id == null || id.equals(e.path("id").asString("")))) {
                        return e;
                    }
                    if (e != null) {
                        others.add(e);
                    }
                }
                return null;
            } finally {
                events.addAll(others);
            }
        }

        @Override
        public void close() {
            future.thenAccept(r -> r.body().close());
            future.cancel(true);
        }
    }

    String ticket() {
        JsonNode t = ok(201, "POST", "/pos/stream-ticket", null);
        assertThat(t.get("expiresInSeconds").asInt()).isBetween(1, 120);
        return t.get("ticket").asString();
    }

    Sse events(String query) throws Exception {
        return new Sse("/pos/events/stream?ticket=" + ticket() + (query == null ? "" : "&" + query));
    }

    void notifyFromAnotherReplica(String kind, String id, String branchId) {
        String json = mapper.writeValueAsString(branchId == null
                ? Map.of("organizationId", demoOrg, "kind", kind, "id", id)
                : Map.of("organizationId", demoOrg, "kind", kind, "id", id, "branchId", branchId));
        jdbc.sql("SELECT pg_notify('pos_realtime', ?)").param(json).query().listOfRows();
    }

    @Test
    @DisplayName("a stream opens only with a fresh one-time ticket; the ticket is not a bearer token elsewhere")
    void ticketIsOneTime() throws Exception {
        try (Sse none = new Sse("/pos/events/stream")) {
            assertThat(none.status).isEqualTo(401);
        }
        String t = ticket();
        try (Sse first = new Sse("/pos/events/stream?ticket=" + t)) {
            assertThat(first.status).isEqualTo(200);
            assertThat(first.next("hello", null, 5)).as("hello on connect").isNotNull();
        }
        try (Sse again = new Sse("/pos/events/stream?ticket=" + t)) {
            assertThat(again.status).as("a used ticket is refused").isEqualTo(401);
        }
        String expired = ticket();
        jdbc.sql("UPDATE \"PosStreamTicket\" SET \"expiresAt\" = now() - interval '1 second'").update();
        try (Sse late = new Sse("/pos/events/stream?ticket=" + expired)) {
            assertThat(late.status).as("an expired ticket is refused").isEqualTo(401);
        }
        String other = ticket();
        Res notStream = call("GET", "/pos/orders?ticket=" + other, null, Map.of());
        assertThat(notStream.status()).as("tickets only open event streams").isEqualTo(401);
        try (Sse tables = new Sse("/pos/tables/stream?ticket=" + other)) {
            assertThat(tables.status).as("the same ticket opens the tables stream").isEqualTo(200);
        }
        try (Sse legacy = new Sse("/pos/tables/stream?access_token=" + adminToken)) {
            assertThat(legacy.status).as("older clients keep working (C5)").isEqualTo(200);
        }
    }

    @Test
    @DisplayName("a NOTIFY from another replica reaches this replica's stream clients")
    void crossReplicaFanOut() throws Exception {
        try (Sse s = events(null)) {
            assertThat(s.status).isEqualTo(200);
            String id = UUID.randomUUID().toString();
            notifyFromAnotherReplica("order", id, null);
            JsonNode e = s.next("order", id, 10);
            assertThat(e).as("signal relayed").isNotNull();
            assertThat(e.get("type").asString()).isEqualTo("signal");
        }
    }

    @Test
    @DisplayName("a rolled-back change announces nothing; a committed one is announced")
    void rollbackIsSilent() throws Exception {
        try (Sse s = events(null)) {
            String lost = UUID.randomUUID().toString();
            String kept = UUID.randomUUID().toString();
            TransactionTemplate tx = new TransactionTemplate(txm);
            TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> {
                tx.executeWithoutResult(st -> {
                    realtime.signal(demoOrg, null, "order", lost, null);
                    st.setRollbackOnly();
                });
                tx.executeWithoutResult(st -> realtime.signal(demoOrg, null, "order", kept, null));
                return null;
            });
            assertThat(s.next("order", kept, 10)).as("committed signal").isNotNull();
            assertThat(s.events.stream().noneMatch(e -> lost.equals(e.path("id").asString(""))))
                    .as("rolled-back signal never sent").isTrue();
        }
    }

    @Test
    @DisplayName("a branch-scoped stream sees its branch and organisation-wide signals, never another branch's")
    void branchFilter() throws Exception {
        String a = UUID.randomUUID().toString();
        String b = UUID.randomUUID().toString();
        try (Sse s = events("branchId=" + a)) {
            String other = UUID.randomUUID().toString();
            String mine = UUID.randomUUID().toString();
            String all = UUID.randomUUID().toString();
            notifyFromAnotherReplica("order", other, b);
            notifyFromAnotherReplica("order", mine, a);
            notifyFromAnotherReplica("order", all, null);
            assertThat(s.next("order", mine, 10)).isNotNull();
            assertThat(s.next("order", all, 10)).isNotNull();
            assertThat(s.events.stream().noneMatch(e -> other.equals(e.path("id").asString("")))).isTrue();
        }
    }

    @Test
    @DisplayName("another organisation's signals never reach this stream")
    void tenantIsolation() throws Exception {
        try (Sse s = events(null)) {
            String id = UUID.randomUUID().toString();
            jdbc.sql("SELECT pg_notify('pos_realtime', ?)").param(mapper.writeValueAsString(
                    Map.of("organizationId", UUID.randomUUID().toString(), "kind", "order", "id", id))).query()
                    .listOfRows();
            assertThat(s.next("order", id, 2)).isNull();
        }
    }

    @Test
    @DisplayName("a new kitchen ticket and a KDS 'ready' bump are announced (the waiter's ready badge)")
    void kitchenSignals() throws Exception {
        try (Sse s = events(null)) {
            JsonNode ids = ok(201, "POST", "/pos/kds/send-to-kitchen", Map.of("label", "RT " + UUID.randomUUID()
                    .toString().substring(0, 4), "items", java.util.List.of(Map.of("productId", UUID.randomUUID()
                    .toString(), "productName", "Soup", "quantity", 1))));
            String ticketId = ids.get(0).asString();
            JsonNode created = s.next("kitchen", ticketId, 10);
            assertThat(created).as("new ticket announced").isNotNull();
            assertThat(created.path("status").asString()).isEqualTo("new");
            ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "start"));
            ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/transition", Map.of("action", "ready"));
            JsonNode ready = null;
            for (int i = 0; i < 3 && (ready == null || !"ready".equals(ready.path("status").asString())); i++) {
                ready = s.next("kitchen", ticketId, 10);
            }
            assertThat(ready).isNotNull();
            assertThat(ready.path("status").asString()).isEqualTo("ready");
            assertThat(ready.has("label")).as("the badge can name the order").isTrue();
        }
    }

    @Test
    @DisplayName("stream tickets: POST /pos/stream-ticket needs a signed-in user")
    void ticketNeedsLogin() {
        assertThat(call("POST", "/pos/stream-ticket", null, Map.of()).status()).isEqualTo(401);
        assertThat(Duration.ofSeconds(ok(201, "POST", "/pos/stream-ticket", null).get("expiresInSeconds").asInt()))
                .isLessThanOrEqualTo(Duration.ofMinutes(2));
    }

    @Test
    @DisplayName("stream tickets: a user with neither pos:read nor pos:kds gets 403")
    void ticketNeedsPosOrKds() {
        assertThat(call("POST", "/pos/stream-ticket", null, weakToken()).status()).isEqualTo(403);
    }

    // ─────────────────────────── #110 review ───────────────────────────

    String tokenWith(String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "RT " + role, permissions).update();
        String email = "rt-" + role.substring(0, 8) + "@demo.test";
        createUser(demoOrg, email, "Realtime@12345", role);
        return login("DEMO", email, "Realtime@12345");
    }

    String sendToKitchen() {
        return ok(201, "POST", "/pos/kds/send-to-kitchen", Map.of("label", "RT " + UUID.randomUUID().toString()
                .substring(0, 4), "items", List.of(Map.of("productId", UUID.randomUUID().toString(), "productName",
                        "Soup", "quantity", 2)))).get(0).asString();
    }

    @Test
    @DisplayName("#110: KDS priority, chef assignment and a voided line are announced (screens poll slowly when live)")
    void kdsEditsAreAnnounced() throws Exception {
        try (Sse s = events(null)) {
            String ticketId = sendToKitchen();
            assertThat(s.next("kitchen", ticketId, 10)).as("new").isNotNull();
            ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/priority", Map.of("priority", "rush"));
            assertThat(s.next("kitchen", ticketId, 10)).as("priority announced").isNotNull();
            ok(201, "POST", "/pos/kds/tickets/" + ticketId + "/assign", Map.of("chefUserId", UUID.randomUUID()
                    .toString()));
            assertThat(s.next("kitchen", ticketId, 10)).as("assignment announced").isNotNull();

            // A voided order line: link the ticket to a real order line, then pull it off the board.
            String productId = jdbc.sql("SELECT id FROM \"Product\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                    + " AND \"isActive\" ORDER BY code LIMIT 1").param(demoOrg).query(String.class).single();
            String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "lines",
                    List.of(Map.of("productId", productId, "description", "Soup", "quantity", 2, "unitPrice", 100))))
                    .get("id").asString();
            String itemId = jdbc.sql("SELECT id FROM \"OrderItem\" WHERE \"orderId\" = ?").param(orderId)
                    .query(String.class).single();
            jdbc.sql("UPDATE \"KitchenTicket\" SET \"orderId\" = ?, items = jsonb_set(items, '{0,orderItemId}',"
                    + " to_jsonb(?::text)) WHERE id = ?").params(orderId, itemId, ticketId).update();
            String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class)
                    .single();
            TransactionTemplate tx = new TransactionTemplate(txm);
            TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> tx.executeWithoutResult(
                    st -> assertThat(kds.cancelOrderItemTickets(orderId, itemId, 1.0, "Dropped")).isEqualTo(1)));
            JsonNode voided = s.next("kitchen", ticketId, 10);
            assertThat(voided).as("voided line announced").isNotNull();
            assertThat(voided.path("orderId").asString()).isEqualTo(orderId);
            Res cancelled = call("POST", "/pos/orders/" + orderId + "/cancel", Map.of("reason", "test"), Map.of(
                    "Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
            assertThat(cancelled.status()).as(cancelled.raw().body()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("#110: a kitchen-only user (pos:kds) can open the events stream with its ticket")
    void kitchenOnlyUserGetsSignals() throws Exception {
        String kdsOnly = tokenWith("pos:kds");
        Res t = call("POST", "/pos/stream-ticket", null, kdsOnly);
        assertThat(t.status()).as(t.raw().body()).isEqualTo(201);
        try (Sse s = new Sse("/pos/events/stream?ticket=" + t.body().get("ticket").asString())) {
            assertThat(s.status).isEqualTo(200);
            String id = UUID.randomUUID().toString();
            notifyFromAnotherReplica("kitchen", id, null);
            assertThat(s.next("kitchen", id, 10)).isNotNull();
        }
    }

    @Test
    @DisplayName("#110: ?access_token= is refused on the new events stream and still works on the legacy streams")
    void accessTokenOnlyOnLegacyStreams() throws Exception {
        try (Sse s = new Sse("/pos/events/stream?access_token=" + adminToken)) {
            assertThat(s.status).isEqualTo(401);
        }
        try (Sse s = new Sse("/pos/tables/stream?access_token=" + adminToken)) {
            assertThat(s.status).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("#110: a long multi-byte label never makes pg_notify fail the change (8000-byte limit)")
    void multiByteLabelIsTrimmed() throws Exception {
        try (Sse s = events(null)) {
            String id = UUID.randomUUID().toString();
            TransactionTemplate tx = new TransactionTemplate(txm);
            TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> {
                tx.executeWithoutResult(st -> realtime.signal(demoOrg, null, "kitchen", id, Map.of("label",
                        "厨".repeat(3000))));
                return null;
            });
            JsonNode e = s.next("kitchen", id, 10);
            assertThat(e).as("delivered without the oversized label").isNotNull();
            assertThat(e.has("label")).isFalse();
        }
    }

    @Test
    @DisplayName("#110: the listening connection keeps the pool's driver properties and gets keepalive + a timeout")
    void listenerKeepsPoolProperties() {
        try (HikariDataSource h = new HikariDataSource()) {
            h.setJdbcUrl("jdbc:postgresql://db.invalid/erp");
            h.setUsername("u");
            h.setPassword("p");
            h.addDataSourceProperty("sslmode", "require");
            var p = PosRealtime.listenerProperties(h);
            assertThat(p.getProperty("sslmode")).isEqualTo("require");
            assertThat(p.getProperty("user")).isEqualTo("u");
            assertThat(p.getProperty("tcpKeepAlive")).isEqualTo("true");
            assertThat(Integer.parseInt(p.getProperty("socketTimeout"))).isBetween(6, 120);
        }
    }

    @Test
    @DisplayName("#110: when the LISTEN connection drops, clients are told (poll fast), then resync when it is back")
    void lostListenerIsReported() throws Exception {
        try (Sse s = events(null)) {
            int killed = jdbc.sql("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity"
                    + " WHERE application_name = 'pos-realtime-listen'").query(Integer.class).single();
            assertThat(killed).as("the listener connection is identifiable").isGreaterThanOrEqualTo(1);
            JsonNode lost = s.next("status", null, 15);
            assertThat(lost).as("listening=false announced").isNotNull();
            assertThat(lost.path("listening").asBoolean(true)).isFalse();
            // Then, after the reconnect: resync followed by listening=true (in that order, on one client's stream).
            JsonNode resync = s.next("resync", null, 20);
            assertThat(resync).as("resync after reconnect").isNotNull();
            JsonNode back = s.next("status", null, 20);
            assertThat(back).as("listening=true after the resync").isNotNull();
            assertThat(back.path("listening").asBoolean(false)).isTrue();
        }
    }
}
