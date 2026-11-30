package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import com.inventoryerp.pos.application.PosOrdersService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * POS remediation W1 / owner consideration C2: a voided line, kitchen waste and the sale's stock issue never consume
 * the same ingredient twice, under both bill-level stock timings (at invoice, at payment). Invariant per scenario:
 * {@code stock consumed = quantity sold (net of restocked refunds) + quantity wasted}; a replayed void or a second
 * outbox pass changes nothing; the waste is written in the void's own transaction (no crash window).
 */
class PosVoidWasteStockIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    PosInvoiceService billing;

    @Autowired
    SettingResolverService resolver;

    @Autowired
    PosOrdersService orders;

    final String pin = String.valueOf(10_000_000 + (int) (Math.random() * 89_999_999));
    String sfx;
    String adminId;
    String warehouseId;
    String registerId;
    String sessionId;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        warehouseId = pinPosWarehouse();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", pin));
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "VWS-" + sfx, "name", "Waste till " + sfx))
                .get("id").asString();
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                UUID.randomUUID().toString());
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        setTiming("at_invoice");
        releaseHeldOrders(); // the void-only cases leave unbilled orders, which block later suites' shift close
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    void setTiming(String timing) {
        ok(200, "PUT", "/settings/inventory.stockPostingTiming", Map.of("value", timing));
        resolver.invalidate(demoOrg);
    }

    Res keyed(String method, String path, Object body, String key) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", key);
        return call(method, path, body, h);
    }

    String product(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true,"
                + " 'AVCO', 0, 100, now())").params(id, demoOrg, "VWS-" + UUID.randomUUID().toString().substring(0, 8),
                        name + " " + sfx).update();
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(StockMove.of(id, warehouseId,
                BigDecimal.valueOf(20)).unitCost(BigDecimal.TEN)));
        return id;
    }

    String order(String productId, int qty) {
        return ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(Map.of("productId", productId, "description", "Item", "quantity", qty,
                        "unitPrice", 100)))).get("id").asString();
    }

    String itemId(String orderId) {
        return jdbc.sql("SELECT id FROM \"OrderItem\" WHERE \"orderId\" = ?").param(orderId).query(String.class).single();
    }

    void fire(String orderId) {
        ok(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
    }

    Res voidItem(String orderId, int qty, String key, boolean manager) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Dropped", "quantity", qty));
        if (manager) {
            body.put("overrideById", adminId);
            body.put("overridePin", pin);
        }
        Res r = keyed("DELETE", "/pos/orders/" + orderId + "/items/" + itemId(orderId), body, key);
        assertThat(r.status()).as(r.raw().body()).isIn(200, 201);
        return r;
    }

    /** Settle in cash, then run the sale's stock job as the worker would. */
    String settleAndPost(String orderId, int qty) {
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", 100 * qty))), UUID.randomUUID().toString());
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        drainOutboxFully();
        List<String> jobs = jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"orderId\" = ? AND status <> 'done'")
                .param(orderId).query(String.class).list();
        for (String job : jobs) {
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> billing.processStockPostingJob(job));
        }
        return paid.body().get("invoiceId").asString();
    }

    BigDecimal onHand(String productId) {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ?")
                .param(productId).query(BigDecimal.class).single();
    }

    BigDecimal wasted(String productId) {
        return jdbc.sql("SELECT coalesce(-sum(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE \"organizationId\" = ?"
                + " AND \"productId\" = ? AND \"referenceType\" = 'pos_kitchen_waste'").params(demoOrg, productId)
                .query(BigDecimal.class).single();
    }

    /** Stock left the shelf exactly once: 20 received − on hand = sold + wasted. */
    void assertConsumed(String productId, int sold, int wasted) {
        assertThat(wasted(productId)).as("wasted").isEqualByComparingTo(String.valueOf(wasted));
        assertThat(BigDecimal.valueOf(20).subtract(onHand(productId))).as("consumed = sold + wasted")
                .isEqualByComparingTo(String.valueOf(sold + wasted));
    }

    // ------------------------------------------------------------------ matrix

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"at_invoice", "at_payment"})
    @DisplayName("void before the kitchen saw it: no waste; the sale issues only what is left")
    void voidBeforeFire(String timing) {
        setTiming(timing);
        String p = product("Unfired");
        String orderId = order(p, 3);
        voidItem(orderId, 1, UUID.randomUUID().toString(), false);
        assertConsumed(p, 0, 0);
        settleAndPost(orderId, 2);
        assertConsumed(p, 2, 0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"at_invoice", "at_payment"})
    @DisplayName("void after firing: one waste issue; the sale issues the rest; a replayed void and outbox pass are inert")
    void voidAfterFire(String timing) {
        setTiming(timing);
        String p = product("Fired");
        String orderId = order(p, 3);
        fire(orderId);
        String key = UUID.randomUUID().toString();
        voidItem(orderId, 1, key, true);
        assertConsumed(p, 0, 1);
        voidItem(orderId, 1, key, true); // same key: replayed answer, nothing new
        drainOutboxFully();
        assertConsumed(p, 0, 1);
        settleAndPost(orderId, 2);
        assertConsumed(p, 2, 1);
        drainOutboxFully();
        assertConsumed(p, 2, 1);
    }

    @Test
    @DisplayName("kitchen waste belongs to the void's transaction: rolling the void back leaves no waste behind")
    void wasteRollsBackWithTheVoid() {
        setTiming("at_invoice");
        String p = product("Atomic");
        String orderId = order(p, 2);
        fire(orderId);
        String item = itemId(orderId);
        TransactionTemplate outer = new TransactionTemplate(txm);
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> outer.executeWithoutResult(st -> {
            orders.voidItem(orderId, item, new LinkedHashMap<>(Map.of("reason", "Dropped", "quantity", 1,
                    "overrideById", adminId, "overridePin", pin)));
            st.setRollbackOnly(); // the void "crashes" before it commits
        }));
        detachedWrites.awaitIdle(java.time.Duration.ofSeconds(10));
        assertThat(jdbc.sql("SELECT \"voidedQty\" FROM \"OrderItem\" WHERE id = ?").param(item)
                .query(BigDecimal.class).optional().orElse(null)).as("void rolled back")
                .satisfiesAnyOf(v -> assertThat(v).isNull(), v -> assertThat(v).isEqualByComparingTo("0"));
        assertConsumed(p, 0, 0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"at_invoice", "at_payment"})
    @DisplayName("two partial voids after firing: each wasted once under its own key; the sale issues the remainder")
    void twoPartialVoids(String timing) {
        setTiming(timing);
        String p = product("Partial");
        String orderId = order(p, 4);
        fire(orderId);
        voidItem(orderId, 1, UUID.randomUUID().toString(), true);
        voidItem(orderId, 2, UUID.randomUUID().toString(), true);
        assertConsumed(p, 0, 3);
        assertThat(jdbc.sql("SELECT count(DISTINCT \"referenceId\") FROM \"InventoryLedger\" WHERE \"referenceType\" ="
                + " 'pos_kitchen_waste' AND \"productId\" = ?").param(p).query(Long.class).single()).isEqualTo(2);
        settleAndPost(orderId, 1);
        assertConsumed(p, 1, 3);
    }

    @Test
    @DisplayName("review #108: a whole void after a partial void wastes the rest; the second void does not reuse the key")
    void partialThenWholeVoid() {
        setTiming("at_invoice");
        String p = product("PartWhole");
        String orderId = order(p, 4);
        fire(orderId);
        voidItem(orderId, 2, UUID.randomUUID().toString(), true);
        voidItem(orderId, 2, UUID.randomUUID().toString(), true); // the whole remaining line
        assertConsumed(p, 0, 4);
        assertThat(voidedQty(orderId)).as("voidedQty is the running total").isEqualByComparingTo("4");
    }

    BigDecimal voidedQty(String orderId) {
        return jdbc.sql("SELECT \"voidedQty\" FROM \"OrderItem\" WHERE \"orderId\" = ?").param(orderId)
                .query(BigDecimal.class).single();
    }

    String openWasteException(String orderId) {
        return jdbc.sql("SELECT id FROM \"InventoryException\" WHERE \"organizationId\" = ? AND kind = 'kitchen_waste'"
                + " AND status = 'open' AND payload->>'orderId' = ?").params(demoOrg, orderId).query(String.class)
                .optional().orElse(null);
    }

    @Test
    @DisplayName("review #108: a waste that cannot be issued keeps the void, leaves an open exception, and a retry"
            + " issues it exactly once")
    void wasteFailureIsDurableAndRetryable() {
        setTiming("at_invoice");
        // A variant-tracked product with no variant on the line and no variant-less stock cannot be issued.
        String p = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"hasVariants\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'stockable', true, 'AVCO', 0, 100, true, now())").params(p, demoOrg, "VWF-" + UUID.randomUUID()
                        .toString().substring(0, 8), "WasteFail " + sfx).update();
        String orderId = order(p, 2);
        fire(orderId);
        voidItem(orderId, 1, UUID.randomUUID().toString(), true);
        assertThat(voidedQty(orderId)).as("the void committed").isEqualByComparingTo("1");
        assertThat(wasted(p)).isEqualByComparingTo("0");
        String ex = openWasteException(orderId);
        assertThat(ex).as("an open kitchen_waste exception on the Posting Monitor").isNotNull();
        assertThat(jdbc.sql("SELECT payload->>'unitsGone' FROM \"InventoryException\" WHERE id = ?").param(ex)
                .query(String.class).single()).as("the retry payload").isEqualTo("1.0");

        Res stillFailing = as("POST", "/pos/posting-monitor/exceptions/" + ex + "/retry", null);
        assertThat(stillFailing.status()).as(stillFailing.raw().body()).isEqualTo(201);
        assertThat(stillFailing.body().get("status").asString()).isEqualTo("open");
        assertThat(wasted(p)).isEqualByComparingTo("0");

        // The cause is fixed (the product is not variant-tracked after all, and has stock), then the retry issues once.
        jdbc.sql("UPDATE \"Product\" SET \"hasVariants\" = false WHERE id = ?").param(p).update();
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(StockMove.of(p, warehouseId,
                BigDecimal.valueOf(5)).unitCost(BigDecimal.TEN)));
        Res fixed = as("POST", "/pos/posting-monitor/exceptions/" + ex + "/retry", null);
        assertThat(fixed.status()).as(fixed.raw().body()).isEqualTo(201);
        assertThat(fixed.body().get("status").asString()).isEqualTo("resolved");
        assertThat(wasted(p)).isEqualByComparingTo("1");
        assertThat(as("POST", "/pos/posting-monitor/exceptions/" + ex + "/retry", null).status()).isEqualTo(400);
        assertThat(wasted(p)).as("a second retry issues nothing").isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("review #108: cancelling an order after a partial void wastes the rest of the fired line")
    void partialVoidThenCancel() {
        setTiming("at_invoice");
        String p = product("PartCancel");
        String orderId = order(p, 3);
        fire(orderId);
        voidItem(orderId, 1, UUID.randomUUID().toString(), true);
        Res cancel = keyed("POST", "/pos/orders/" + orderId + "/cancel", Map.of("reason", "Guest left", "overrideById",
                adminId, "overridePin", pin), UUID.randomUUID().toString());
        assertThat(cancel.status()).as(cancel.raw().body()).isIn(200, 201);
        assertConsumed(p, 0, 3);
        assertThat(voidedQty(orderId)).as("the cancel leaves the line's void history alone").isEqualByComparingTo("1");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"at_invoice", "at_payment"})
    @DisplayName("void then refund: a waste refund moves nothing more; a restock refund returns only what was sold")
    void voidThenRefund(String timing) {
        setTiming(timing);
        String wasteP = product("RefundWaste");
        String wasteOrder = order(wasteP, 2);
        fire(wasteOrder);
        voidItem(wasteOrder, 1, UUID.randomUUID().toString(), true);
        String wasteInvoice = settleAndPost(wasteOrder, 1);
        Res refunded = keyed("POST", "/pos/invoices/" + wasteInvoice + "/refund", Map.of("stockDisposition", "waste",
                "reason", "Burnt", "overrideById", adminId, "overridePin", pin, "cashSessionId", sessionId),
                UUID.randomUUID().toString());
        assertThat(refunded.status()).as(refunded.raw().body()).isIn(200, 201);
        assertConsumed(wasteP, 1, 1);

        String restockP = product("RefundRestock");
        String restockOrder = order(restockP, 2);
        fire(restockOrder);
        voidItem(restockOrder, 1, UUID.randomUUID().toString(), true);
        String restockInvoice = settleAndPost(restockOrder, 1);
        Res restocked = keyed("POST", "/pos/invoices/" + restockInvoice + "/refund", Map.of("stockDisposition",
                "restock", "reason", "Unopened", "overrideById", adminId, "overridePin", pin, "cashSessionId", sessionId),
                UUID.randomUUID().toString());
        assertThat(restocked.status()).as(restocked.raw().body()).isIn(200, 201);
        drainOutboxFully();
        assertConsumed(restockP, 0, 1);
    }
}
