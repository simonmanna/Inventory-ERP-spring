package com.inventoryerp.sync.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.idempotency.IdempotencyService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * A till that gave up waiting for its answer sends the same ops again: while the first request still works on them, or
 * after the server was restarted in the middle of one. Nothing runs out of the order of the till, and nothing gets
 * stuck.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncResentBatchIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    IdempotencyService idempotency;

    final List<String> registers = new ArrayList<>();
    String token;
    String deviceId;
    String adminId;
    String warehouse;
    int seq;

    @BeforeAll
    void fixtures() {
        JsonNode d = ok(201, "POST", "/sync/devices/register", Map.of("name", "Resent tablet " + suffix(), "platform",
                "web"));
        token = d.get("deviceToken").asString();
        deviceId = d.get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        warehouse = pinPosWarehouse();
    }

    @AfterAll
    void cleanup() {
        SyncPushService.afterRunHook = null;
        discardReviews();
        forceCloseSessions(registers);
    }

    static String suffix() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    /** A shift of the admin at a new till (one open shift per cashier). */
    String shift() {
        forceCloseSessions(registers);
        releaseHeldOrders();
        return openAdminShift("RB-" + suffix(), registers);
    }

    String product(String type) {
        String suffix = suffix();
        return ok(201, "POST", "/products", Map.of("code", "RB-" + suffix, "name", "Resent " + suffix, "productType",
                type, "trackInventory", "stockable".equals(type), "salesPrice", 100, "costPrice", 10)).get("id")
                .asString();
    }

    Map<String, Object> op(String type, Map<String, Object> payload) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("opId", UUID.randomUUID().toString());
        o.put("deviceSeq", ++seq);
        o.put("type", type);
        o.put("actorUserId", adminId);
        o.put("occurredAt", Instant.now().toString());
        o.put("payload", payload);
        return o;
    }

    Map<String, Object> sale(String session, String product, String printedNumber) {
        return op("sale.checkout", Map.of("clientId", "sale-" + UUID.randomUUID(), "cashSessionId", session,
                "provisionalNumber", printedNumber, "expectedTotal", 100, "lines", List.of(Map.of("productId", product,
                        "description", "Tea", "quantity", 1, "unitPrice", 100)),
                "tenders", List.of(Map.of("method", "cash", "amount", 100))));
    }

    Map<String, Object> close(String session) {
        return op("cash_session.close", withUncountedTenders(Map.of("sessionId", session, "closingCounted", 100)));
    }

    List<JsonNode> push(List<Map<String, Object>> ops) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", ops), Map.of("X-Device-Token", token));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        List<JsonNode> out = new ArrayList<>();
        r.body().get("results").forEach(out::add);
        return out;
    }

    static void assertAll(String status, List<JsonNode> results) {
        assertThat(results).allSatisfy(r -> assertThat(r.get("status").asString()).as(r.toString()).isEqualTo(status));
    }

    static void assertSendAgain(List<JsonNode> results) {
        assertThat(results).allSatisfy(r -> {
            assertThat(r.path("code").asString("")).as(r.toString()).isEqualTo("OPERATION_PENDING");
            assertThat(r.get("retryable").asBoolean()).as(r.toString()).isTrue();
        });
    }

    void assertClosedWithTheSale(String session) {
        Map<String, Object> s = jdbc.sql("SELECT status::text AS status, \"closingExpected\" FROM \"CashSession\""
                + " WHERE id = ?").param(session).query().singleRow();
        assertThat(s.get("status")).isEqualTo("closed");
        assertThat((BigDecimal) s.get("closingExpected")).isEqualByComparingTo("100");
    }

    String shiftStatus(String session) {
        return jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ?").param(session).query(String.class)
                .single();
    }

    long reviews() {
        return jdbc.sql("SELECT count(*) FROM \"SyncOpDeadLetter\" WHERE \"deviceId\" = ? AND status = 'open'")
                .param(deviceId).query(Long.class).single();
    }

    void discardReviews() {
        jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'discarded' WHERE \"deviceId\" = ? AND status IN ('open',"
                + " 'investigating')").param(deviceId).update();
    }

    @Test
    @DisplayName("while the first request still books the sale, the till is told to ask again")
    void whileTheFirstRequestRuns() throws Exception {
        String session = shift();
        List<Map<String, Object>> batch = List.of(sale(session, product("service"), "RB-" + suffix()), close(session));
        CountDownLatch booked = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        AtomicBoolean held = new AtomicBoolean();
        SyncPushService.afterRunHook = () -> {
            if (held.compareAndSet(false, true)) {
                booked.countDown(); // the sale is booked, its result not recorded yet
                try {
                    goOn.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        List<JsonNode> first;
        try {
            CompletableFuture<List<JsonNode>> running = CompletableFuture.supplyAsync(() -> push(batch));
            assertThat(booked.await(60, TimeUnit.SECONDS)).isTrue();
            List<JsonNode> again = push(batch);
            long reviews = reviews();
            String status = shiftStatus(session);
            goOn.countDown();
            first = running.get(60, TimeUnit.SECONDS);
            assertSendAgain(again);
            assertThat(reviews).as("a sale being booked is no case for a supervisor").isZero();
            assertThat(status).isEqualTo("open");
        } finally {
            goOn.countDown();
            SyncPushService.afterRunHook = null;
        }
        assertAll("applied", first);
        assertClosedWithTheSale(session);
        assertAll("replayed", push(batch));
    }

    @Test
    @DisplayName("after a restart in the middle of a sale: what follows waits until the sale can be booked")
    void afterARestart() {
        String session = shift();
        Map<String, Object> sale = sale(session, product("service"), "RB-" + suffix());
        List<Map<String, Object>> batch = List.of(sale, close(session));
        Map<String, Object> hashed = new LinkedHashMap<>();
        hashed.put("type", sale.get("type"));
        hashed.put("payload", SyncPushService.canonical(sale.get("payload")));
        jdbc.sql("INSERT INTO \"IdempotencyRecord\" (id, \"organizationId\", key, \"requestHash\", method, path,"
                + " \"statusCode\", \"responseJson\", status, \"createdAt\", attempt, \"ownerToken\","
                + " \"leaseExpiresAt\") VALUES (?, ?, ?, ?, 'SYNC', 'sale.checkout', 0, '{}'::jsonb, 'pending', now(),"
                + " 1, 'gone', now() + interval '2 minutes')").params(UUID.randomUUID().toString(), demoOrg,
                        sale.get("opId"), idempotency.hashPayload(hashed)).update();

        assertSendAgain(push(batch));
        assertThat(shiftStatus(session)).isEqualTo("open");
        assertThat(reviews()).isZero();

        jdbc.sql("UPDATE \"IdempotencyRecord\" SET \"createdAt\" = now() - interval '3 minutes',"
                + " \"leaseExpiresAt\" = now() - interval '1 minute' WHERE key = ?").param(sale.get("opId")).update();
        assertAll("applied", push(batch));
        assertClosedWithTheSale(session);
    }

    @Test
    @DisplayName("a shift close that is refused after it booked the open stock postings can run again")
    void closeAfterItsStockWasBooked() {
        String session = shift();
        String water = product("stockable");
        TenantContext.run(TenantStore.organization(demoOrg), () -> stock.receive(StockMove.of(water, warehouse,
                BigDecimal.TEN).unitCost(BigDecimal.TEN)));
        assertAll("applied", push(List.of(sale(session, water, "RB-" + suffix()))));
        assertThat(openStockPostings(session)).isEqualTo(1);
        jdbc.sql("INSERT INTO \"SyncOpDeadLetter\" (id, \"organizationId\", \"deviceId\", \"opId\", \"deviceSeq\","
                + " \"opType\", \"actorUserId\", payload, error, \"httpStatus\", status, \"failureCode\") VALUES"
                + " (?, ?, ?, ?, ?, 'sale.checkout', ?, jsonb_build_object('cashSessionId', ?::text), 'Refused', 400,"
                + " 'open', 'BUSINESS_RULE')").params(UUID.randomUUID().toString(), demoOrg, deviceId,
                        UUID.randomUUID().toString(), ++seq, adminId, session).update();

        List<Map<String, Object>> close = List.of(close(session));
        JsonNode refused = push(close).getFirst();
        assertThat(refused.get("error").asString()).as(refused.toString()).contains("rejected sync operation");
        assertThat(openStockPostings(session)).isZero();

        discardReviews();
        assertAll("applied", push(close));
        assertClosedWithTheSale(session);
    }

    long openStockPostings(String session) {
        return jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" j JOIN \"Invoice\" i ON i.id = j.\"invoiceId\" WHERE"
                + " i.\"cashSessionId\" = ? AND j.status::text <> 'done'").param(session).query(Long.class).single();
    }

    @Test
    @DisplayName("the customer's receipt keeps the till and the number the till printed")
    void receiptKeepsThePrintedNumber() {
        String printed = "RB-" + suffix();
        JsonNode sold = push(List.of(sale(shift(), product("service"), printed))).getFirst();
        assertThat(sold.get("status").asString()).as(sold.toString()).isEqualTo("applied");
        Map<String, Object> receipt = jdbc.sql("SELECT \"provisionalNumber\", \"deviceId\" FROM \"Receipt\" WHERE"
                + " \"invoiceId\" = ? AND type::text <> 'merchant_copy'")
                .param(sold.get("mapping").get("invoiceId").asString()).query().singleRow();
        assertThat(receipt.get("provisionalNumber")).isEqualTo(printed);
        assertThat(receipt.get("deviceId")).isEqualTo(deviceId);
    }
}
