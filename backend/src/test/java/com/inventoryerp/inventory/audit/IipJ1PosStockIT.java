package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * IIP stage J1 (docs/audits/2026-11-30-inventory-integration-audit.md): POS ↔ stock. One regression scenario per
 * finding (P1-A, P1-B, P2-1, P2-2, X-6, P2-4, P2-5, X-10), each ending on the integrity report and the GL tie-out of
 * an isolated organisation.
 */
class IipJ1PosStockIT extends InventoryAuditSupport {

    static final AtomicInteger NUMBER = new AtomicInteger((int) (Math.random() * 1000) * 1000 + 600_000);

    @Autowired
    PosInvoiceService billing;

    String pin;
    String register;
    String sessionId;

    @BeforeAll
    void till() {
        pin = String.valueOf(10_000_000 + (int) (Math.random() * 89_999_999));
        okA(201, "POST", "/pos/override/pin", Map.of("pin", pin));
        register = okA(201, "POST", "/cash-registers", Map.of("code", "J1-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "J1 till")).get("id").asString();
        sessionId = keyed(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0))
                .get("id").asString();
        orgSetting("inventory.stockPostingTiming", "\"at_invoice\"");
    }

    // ------------------------------------------------------------------ helpers

    Res keyedRes(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + auditToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    JsonNode keyed(int status, String method, String path, Object body) {
        Res r = keyedRes(method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    String table() {
        int n = NUMBER.incrementAndGet();
        return okA(201, "POST", "/pos/tables", Map.of("name", "J1 " + n, "number", n)).get("id").asString();
    }

    static Map<String, Object> line(String product, int qty) {
        return new LinkedHashMap<>(Map.of("productId", product, "description", "Item", "quantity", qty,
                "unitPrice", 100));
    }

    String order(String product, int qty) {
        return okA(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(line(product, qty)))).get("id").asString();
    }

    String itemOf(String orderId) {
        return asOrg(() -> jdbc.sql("SELECT id FROM \"OrderItem\" WHERE \"orderId\" = ? AND NOT cancelled")
                .param(orderId).query(String.class).single());
    }

    Map<String, Object> manager(Map<String, Object> body) {
        Map<String, Object> m = new LinkedHashMap<>(body);
        m.put("overrideById", auditUserId);
        m.put("overridePin", pin);
        return m;
    }

    String settle(String orderId, int amount) {
        JsonNode settled = keyed(200, "POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId,
                "tenders", List.of(Map.of("method", "cash", "amount", amount))));
        return settled.get("invoiceId").asString();
    }

    /** Run every pending stock-posting job of the organisation, as the (disabled) worker would. */
    void postJobs() {
        List<String> jobs = asOrg(() -> jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                + " status IN ('pending', 'failed')").param(org).query(String.class).list());
        for (String job : jobs) {
            TenantContext.run(TenantStore.user(org, auditUserId), () -> billing.processStockPostingJob(job));
        }
    }

    BigDecimal wasted(String productId) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(-SUM(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"referenceType\" = 'pos_kitchen_waste'")
                .params(org, productId).query(BigDecimal.class).single());
    }

    BigDecimal wastedAt(String productId, String loc) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(-SUM(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"locationId\" = ? AND \"referenceType\" ="
                + " 'pos_kitchen_waste'").params(org, productId, loc).query(BigDecimal.class).single());
    }

    void assertBooksGreen() {
        assertIntegrityGreen(true, "feature_risk", "negative_quants");
        assertGlTieOut();
    }

    static Map<String, Object> splits(String item) {
        return Map.of("sourceOrderId", "x", "splits", List.of(
                Map.of("label", "A", "lines", List.of(Map.of("sourceItemId", item, "quantity", 1))),
                Map.of("label", "B", "lines", List.of(Map.of("sourceItemId", item, "quantity", 1)))));
    }

    // ------------------------------------------------------------------ P1-A

    @Test
    @DisplayName("P1-A: a tab with a settled split bill refuses void, cancel, add/save, move, merge (both sides),"
            + " table split, item transfer and table transfer; the second bill then settles; stock leaves once")
    void splitBillFreezesTheSourceTab() {
        String p = product("J1-SPLIT", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String tableId = table();
        String other = table();
        String empty = table();
        String src = okA(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line(p, 2)), "newRound", true)).get("id").asString();
        String otherOrder = okA(201, "POST", "/pos/tabs/" + other + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line(p, 1)), "newRound", true)).get("id").asString();
        JsonNode state = okA(201, "POST", "/pos/tabs/" + tableId + "/split/equal", Map.of("count", 2));
        JsonNode bill1 = state.get("bills").get(0);
        JsonNode bill2 = state.get("bills").get(1);
        keyed(200, "POST", "/pos/split-bills/" + bill1.get("id").asString() + "/settle", Map.of("cashSessionId",
                sessionId, "tenders", List.of(Map.of("method", "cash", "amount", bill1.get("totalAmount")))));
        String item = itemOf(src);
        int version = asOrg(() -> jdbc.sql("SELECT version FROM \"Order\" WHERE id = ?").param(src).query(Integer.class)
                .single());

        Map<String, Res> attempts = new LinkedHashMap<>();
        attempts.put("void", keyedRes("DELETE", "/pos/orders/" + src + "/items/" + item, manager(Map.of("reason",
                "Dropped", "quantity", 1))));
        attempts.put("cancel", keyedRes("POST", "/pos/orders/" + src + "/cancel", manager(Map.of("reason", "Left"))));
        attempts.put("addItems", keyedRes("POST", "/pos/orders/" + src + "/items", Map.of("lines", List.of(line(p, 1)))));
        attempts.put("saveItems", api("PUT", "/pos/orders/" + src + "/items", Map.of("expectedVersion", version,
                "lines", List.of(line(p, 3)))));
        attempts.put("move", api("POST", "/pos/orders/" + src + "/move", Map.of("targetTableId", empty)));
        attempts.put("merge into src", api("POST", "/pos/orders/" + src + "/merge", Map.of("sourceOrderId", otherOrder)));
        attempts.put("merge src away", api("POST", "/pos/orders/" + otherOrder + "/merge", Map.of("sourceOrderId", src)));
        Map<String, Object> split = new LinkedHashMap<>(splits(item));
        split.put("sourceOrderId", src);
        attempts.put("table split", api("POST", "/pos/tables/" + tableId + "/split-bill", split));
        attempts.put("transfer items", api("POST", "/pos/tables/" + tableId + "/transfer-items/" + empty, Map.of(
                "items", List.of(Map.of("lineId", item, "quantity", 1)))));
        attempts.put("transfer table", api("POST", "/pos/tables/" + tableId + "/transfer/" + empty, null));
        attempts.put("table merge away", api("POST", "/pos/tables/" + tableId + "/merge/" + other, null));
        attempts.put("table merge into", api("POST", "/pos/tables/" + other + "/merge/" + tableId, null));
        attempts.forEach((name, r) -> assertThat(r.status()).as(name + " → " + r.raw().body()).isIn(400, 409));

        assertThat(wasted(p)).as("nothing wasted").isEqualByComparingTo("0");
        assertThat(asOrg(() -> jdbc.sql("SELECT quantity FROM \"OrderItem\" WHERE id = ?").param(item)
                .query(BigDecimal.class).single())).as("the source line is untouched").isEqualByComparingTo("2");
        keyed(200, "POST", "/pos/split-bills/" + bill2.get("id").asString() + "/settle", Map.of("cashSessionId",
                sessionId, "tenders", List.of(Map.of("method", "cash", "amount", bill2.get("totalAmount")))));
        assertThat(asOrg(() -> jdbc.sql("SELECT status::text FROM \"Order\" WHERE id = ?").param(src)
                .query(String.class).single())).isEqualTo("closed");
        postJobs();
        assertThat(onHand(p, main)).as("the two billed units left once").isEqualByComparingTo("8");
        assertBooksGreen();
    }

    @Test
    @DisplayName("IIP R1 P3-3: after a partial split settle and a cancelled split, the unbilled units can be voided"
            + " (never the billed ones) and the tab then closes; stock leaves once")
    void voidUnbilledAfterCancelledSplit() {
        String p = product("J1-SPLITV", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String tableId = table();
        String src = okA(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                "lines", List.of(line(p, 3)), "newRound", true)).get("id").asString();
        String item = itemOf(src);
        JsonNode state = okA(201, "POST", "/pos/tabs/" + tableId + "/split/bills", Map.of("count", 2));
        String bill1 = state.get("bills").get(0).get("id").asString();
        JsonNode assigned = okA(201, "POST", "/pos/split-bills/" + bill1 + "/assign", Map.of("items", List.of(Map.of(
                "sourceItemId", item, "quantity", 1))));
        JsonNode b1 = assigned.get("bills").get(0);
        keyed(200, "POST", "/pos/split-bills/" + bill1 + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", b1.get("totalAmount")))));
        okA(201, "POST", "/pos/tabs/" + tableId + "/split/cancel", null);

        Res billed = keyedRes("DELETE", "/pos/orders/" + src + "/items/" + item, manager(Map.of("reason", "Left",
                "quantity", 3)));
        assertThat(billed.status()).as("the settled unit cannot be voided: " + billed.raw().body()).isIn(400, 409);
        Res cancel = keyedRes("POST", "/pos/orders/" + src + "/cancel", manager(Map.of("reason", "Left")));
        assertThat(cancel.status()).as("a partly billed tab is not cancelled: " + cancel.raw().body()).isIn(400, 409);

        keyed(200, "DELETE", "/pos/orders/" + src + "/items/" + item, manager(Map.of("reason", "Left", "quantity", 2)));
        assertThat(asOrg(() -> jdbc.sql("SELECT quantity FROM \"OrderItem\" WHERE id = ?").param(item)
                .query(BigDecimal.class).single())).isEqualByComparingTo("1");
        assertThat(asOrg(() -> jdbc.sql("SELECT status::text FROM \"Order\" WHERE id = ?").param(src)
                .query(String.class).single())).as("everything left on the tab is paid").isEqualTo("closed");
        postJobs();
        assertThat(onHand(p, main)).as("only the billed unit left").isEqualByComparingTo("9");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ P1-B

    @Test
    @DisplayName("P1-B (deviation): voiding the unfired part of a partly fired line wastes nothing; a later void of"
            + " fired units wastes them; a cancel wastes only the fired units left")
    void partialVoidWastesOnlyFiredUnits() {
        String p = product("J1-FIRED", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 20, 5, null);
        String orderId = order(p, 3);
        okA(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        String item = itemOf(orderId);
        asOrgRun(() -> jdbc.sql("UPDATE \"OrderItem\" SET \"kitchenPrintedQty\" = 2 WHERE id = ?").param(item).update());
        keyed(200, "DELETE", "/pos/orders/" + orderId + "/items/" + item, manager(Map.of("reason", "Unfired",
                "quantity", 1)));
        assertThat(wasted(p)).as("the voided unit was never cooked").isEqualByComparingTo("0");
        keyed(200, "DELETE", "/pos/orders/" + orderId + "/items/" + item, manager(Map.of("reason", "Dropped",
                "quantity", 1)));
        assertThat(wasted(p)).as("now a cooked unit was voided").isEqualByComparingTo("1");
        settle(orderId, 100);
        postJobs();
        assertThat(onHand(p, main)).as("1 sold + 1 wasted").isEqualByComparingTo("18");

        String cancelled = order(p, 3);
        okA(201, "POST", "/pos/orders/" + cancelled + "/fire-kitchen", Map.of());
        String cItem = itemOf(cancelled);
        asOrgRun(() -> jdbc.sql("UPDATE \"OrderItem\" SET \"kitchenPrintedQty\" = 2 WHERE id = ?").param(cItem)
                .update());
        keyed(200, "POST", "/pos/orders/" + cancelled + "/cancel", manager(Map.of("reason", "Guest left")));
        assertThat(wasted(p)).as("the cancel wastes the 2 fired units only").isEqualByComparingTo("3");
        assertThat(onHand(p, main)).isEqualByComparingTo("16");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ P2-1

    @Test
    @DisplayName("P2-1: strict ATP and the invoice reservation use the till's location, not the default warehouse")
    void atpAndReservationAtTheTill() {
        String p = product("J1-ATP", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, alt, 5, 5, null);
        String altRegister = okA(201, "POST", "/cash-registers", Map.of("code", "J1A-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "J1 alt till", "locationId", alt)).get("id").asString();
        String altSession = keyed(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", altRegister,
                "openingFloat", 0)).get("id").asString();
        orgSetting("inventory.atpMode", "\"strict\"");
        orgSetting("inventory.reservationMode", "\"invoice\"");
        try {
            String orderId = okA(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                    "cashSessionId", altSession, "lines", List.of(line(p, 2)))).get("id").asString();
            JsonNode settled = keyed(200, "POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId",
                    altSession, "tenders", List.of(Map.of("method", "cash", "amount", 200))));
            String invoiceId = settled.get("invoiceId").asString();
            assertThat(asOrg(() -> jdbc.sql("SELECT \"locationId\" FROM \"StockReservation\" WHERE"
                    + " \"organizationId\" = ? AND \"sourceType\" = 'invoice' AND \"sourceId\" = ?").params(org, invoiceId)
                    .query(String.class).list())).as("reserved at the till").containsExactly(alt);
            String big = okA(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                    "cashSessionId", altSession, "lines", List.of(line(p, 9)))).get("id").asString();
            Res refused = keyedRes("POST", "/pos/orders/" + big + "/settle", Map.of("cashSessionId", altSession,
                    "tenders", List.of(Map.of("method", "cash", "amount", 900))));
            assertThat(refused.status()).as("online strict still refuses a real shortfall").isEqualTo(400);
            assertThat(refused.raw().body()).contains("Low stock");
            keyed(200, "POST", "/pos/orders/" + big + "/cancel", Map.of("reason", "x"));
        } finally {
            orgSetting("inventory.atpMode", "\"post_commit\"");
            orgSetting("inventory.reservationMode", "\"none\"");
        }
        postJobs();
        assertThat(onHand(p, alt)).isEqualByComparingTo("3");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ P2-2

    @Test
    @DisplayName("P2-2: kitchen waste issues combo components and paid-modifier components; a session-less tab"
            + " wastes at its branch till's location")
    void wasteCoversComboModifierAndLocation() {
        String c1 = product("J1-CMB", Map.of("salesPrice", 100, "costPrice", 5));
        String plain = product("J1-MODBASE", Map.of("salesPrice", 100, "costPrice", 5));
        String sauce = product("J1-SAUCE", Map.of("salesPrice", 10, "costPrice", 2));
        receive(c1, main, 10, 5, null);
        receive(plain, main, 10, 5, null);
        receive(sauce, main, 10, 2, null);
        String combo = insert("Combo", Map.of("organizationId", org, "name", "J1 combo " + UUID.randomUUID(),
                "price", 100, "isActive", true, "updatedAt", now()));
        insert("ComboItem", Map.of("organizationId", org, "comboId", combo, "productId", c1, "quantity", 2));
        String group = insert("ModifierGroup", Map.of("organizationId", org, "name", "J1 extras", "updatedAt", now()));
        String modifier = insert("Modifier", Map.of("organizationId", org, "groupId", group, "name", "Sauce",
                "priceDelta", 10, "inventoryItemId", sauce, "consumptionQty", 1, "updatedAt", now()));

        String comboOrder = insert("Order", Map.of("organizationId", org, "orderNumber", "J1C-" + UUID.randomUUID(),
                "orderType", "takeaway", "status", "confirmed", "cashSessionId", sessionId, "updatedAt", now()));
        String comboItem = insert("OrderItem", Map.of("organizationId", org, "orderId", comboOrder, "comboId", combo,
                "description", "Combo", "quantity", 1, "unitPrice", 100, "lineNumber", 1, "kitchenPrintedQty", 1,
                "updatedAt", now()));
        keyed(200, "DELETE", "/pos/orders/" + comboOrder + "/items/" + comboItem, manager(Map.of("reason", "Dropped")));
        assertThat(wasted(c1)).as("the combo's component (2 per combo) is wasted").isEqualByComparingTo("2");

        String modOrder = insert("Order", Map.of("organizationId", org, "orderNumber", "J1M-" + UUID.randomUUID(),
                "orderType", "takeaway", "status", "confirmed", "cashSessionId", sessionId, "updatedAt", now()));
        String modItem = insert("OrderItem", Map.of("organizationId", org, "orderId", modOrder, "productId", plain,
                "description", "Plain", "quantity", 1, "unitPrice", 110, "lineNumber", 1, "kitchenPrintedQty", 1,
                "updatedAt", now()));
        insert("OrderItemModifier", Map.of("organizationId", org, "orderItemId", modItem, "modifierId", modifier,
                "name", "Sauce", "priceDelta", 10, "createdAt", now()));
        keyed(200, "DELETE", "/pos/orders/" + modOrder + "/items/" + modItem, manager(Map.of("reason", "Dropped")));
        assertThat(wasted(plain)).isEqualByComparingTo("1");
        assertThat(wasted(sauce)).as("the paid modifier's stock is wasted with its line").isEqualByComparingTo("1");

        // A session-less tab (a split child, an item transfer) wastes where its branch's till sells.
        String branch = insert("Branch", Map.of("organizationId", org, "code", "J1B-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "J1 branch", "updatedAt", now()));
        okA(201, "POST", "/cash-registers", Map.of("code", "J1B-" + UUID.randomUUID().toString().substring(0, 6),
                "name", "J1 branch till", "locationId", alt, "branchId", branch));
        String moved = product("J1-MOVED", Map.of("salesPrice", 100, "costPrice", 5));
        receive(moved, alt, 5, 5, null);
        String bare = insert("Order", Map.of("organizationId", org, "orderNumber", "J1S-" + UUID.randomUUID(),
                "orderType", "dine_in", "status", "confirmed", "branchId", branch, "updatedAt", now()));
        String bareItem = insert("OrderItem", Map.of("organizationId", org, "orderId", bare, "productId", moved,
                "description", "Moved", "quantity", 1, "unitPrice", 100, "lineNumber", 1, "kitchenPrintedQty", 1,
                "updatedAt", now()));
        keyed(200, "DELETE", "/pos/orders/" + bare + "/items/" + bareItem, manager(Map.of("reason", "Dropped")));
        assertThat(wastedAt(moved, alt)).as("wasted at the branch till's location").isEqualByComparingTo("1");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ X-6

    @Test
    @DisplayName("X-6: an online restock refund drains the sale's pending job first, then restocks what was issued")
    void restockRefundDrainsPendingJob() {
        String p = product("J1-X6", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String orderId = order(p, 2);
        String invoiceId = settle(orderId, 200);
        assertThat(asOrg(() -> count("SELECT count(*) FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                + " \"invoiceId\" = ? AND status = 'pending'", org, invoiceId))).as("job left pending").isEqualTo(1);
        keyed(200, "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Returned", "overrideById",
                auditUserId, "overridePin", pin, "stockDisposition", "restock", "cashSessionId", sessionId));
        assertThat(onHand(p, main)).as("issued by the drain, then restocked").isEqualByComparingTo("10");
        assertThat(asOrg(() -> count("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND"
                + " \"referenceType\" = 'pos_refund' AND \"productId\" = ? AND \"reversesLedgerId\" IS NULL", org, p)))
                .as("restock rows linked").isZero();
        assertBooksGreen();
    }

    @Test
    @DisplayName("X-6: an abandoned job no longer blocks a restock refund; nothing issued, nothing restocked")
    void restockRefundAfterAbandonedJob() {
        String p = product("J1-X6A", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String orderId = order(p, 2);
        String invoiceId = settle(orderId, 200);
        asOrgRun(() -> jdbc.sql("UPDATE \"StockPostingJob\" SET status = 'abandoned', \"processedAt\" = now() WHERE"
                + " \"organizationId\" = ? AND \"invoiceId\" = ?").params(org, invoiceId).update());
        keyed(200, "POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", "Returned", "overrideById",
                auditUserId, "overridePin", pin, "stockDisposition", "restock", "cashSessionId", sessionId));
        assertThat(onHand(p, main)).as("never issued, so nothing comes back").isEqualByComparingTo("10");
        assertThat(asOrg(() -> count("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND"
                + " \"referenceType\" = 'pos_refund' AND \"productId\" = ?", org, p))).isZero();
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ P2-4 + P2-1 offline

    String deviceId;
    String deviceToken;
    int seq;

    Map<String, Object> op(String type, Map<String, Object> payload) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("opId", "op-" + UUID.randomUUID());
        o.put("deviceSeq", ++seq);
        o.put("type", type);
        o.put("actorUserId", auditUserId);
        o.put("occurredAt", Instant.now().toString());
        o.put("payload", payload);
        return o;
    }

    JsonNode push(Map<String, Object> op) {
        if (deviceId == null) {
            JsonNode d = okA(201, "POST", "/sync/devices/register", Map.of("name", "J1 tablet", "platform", "web"));
            deviceToken = d.get("deviceToken").asString();
            deviceId = d.get("id").asString();
        }
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(op)),
                Map.of("X-Device-Token", deviceToken));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    long shortfallFlags(String productId) {
        return asOrg(() -> count("SELECT count(*) FROM \"InventoryException\" WHERE \"organizationId\" = ? AND"
                + " kind = 'offline_atp_shortfall' AND \"productId\" = ? AND status = 'open'", org, productId));
    }

    @Test
    @DisplayName("P2-4 / P2-1: under strict ATP an offline checkout and an offline tab settle that are short are"
            + " accepted and flagged, never refused")
    void offlineShortfallIsFlaggedNotRefused() {
        String p = product("J1-OFF", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 1, 5, null);
        orgSetting("inventory.atpMode", "\"strict\"");
        try {
            JsonNode sale = push(op("sale.checkout", Map.of("clientId", "sale-" + UUID.randomUUID(), "cashSessionId",
                    sessionId, "lines", List.of(line(p, 3)), "tenders", List.of(Map.of("method", "cash",
                            "amount", 300)))));
            assertThat(sale.get("status").asString()).as(sale.toString()).isEqualTo("applied");
            assertThat(shortfallFlags(p)).as("the offline checkout is flagged").isEqualTo(1);
            // IIP R1 P3-1: the discrepancy report filters the flag by kind and by the selling device
            JsonNode listed = okA(200, "GET", "/sync/stock-discrepancies?kind=offline_atp_shortfall&deviceId="
                    + deviceId, null);
            assertThat(listed.toString()).as(listed.toString()).contains(p);
            assertThat(listed.get(0).get("deviceId").asString()).isEqualTo(deviceId);

            String tableId = table();
            okA(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId,
                    "lines", List.of(line(p, 2)), "newRound", true));
            JsonNode settle = push(op("tab.settle", Map.of("clientId", "tab-" + UUID.randomUUID(), "tableId", tableId,
                    "cashSessionId", sessionId, "tenders", List.of(Map.of("method", "cash", "amount", 200)))));
            assertThat(settle.get("status").asString()).as(settle.toString()).isEqualTo("applied");
            assertThat(shortfallFlags(p)).as("the offline tab settle is flagged too").isEqualTo(2);
        } finally {
            orgSetting("inventory.atpMode", "\"post_commit\"");
        }
    }

    long heldPostings(String invoiceId) {
        return asOrg(() -> count("SELECT count(*) FROM \"InventoryException\" WHERE \"organizationId\" = ? AND"
                + " kind = 'offline_held_posting' AND payload::text LIKE ?", org, "%" + invoiceId + "%"));
    }

    @Test
    @DisplayName("IIP R1 P3-2: an offline restock refund of a sale whose job was abandoned applies like the online one;"
            + " nothing is held, nothing comes back")
    void offlineRestockRefundAfterAbandonedJob() {
        String p = product("J1-R32", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String orderId = order(p, 2);
        String invoiceId = settle(orderId, 200);
        asOrgRun(() -> jdbc.sql("UPDATE \"StockPostingJob\" SET status = 'abandoned', \"processedAt\" = now() WHERE"
                + " \"organizationId\" = ? AND \"invoiceId\" = ?").params(org, invoiceId).update());
        JsonNode r = push(op("sale.refund", Map.of("invoiceId", invoiceId, "reason", "Returned", "overrideById",
                auditUserId, "overridePin", pin, "cashSessionId", sessionId, "stockDisposition", "restock")));
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        assertThat(heldPostings(invoiceId)).as("an abandoned job is not pending: nothing to hold").isZero();
        assertThat(onHand(p, main)).as("never issued, so nothing comes back").isEqualByComparingTo("10");
        assertBooksGreen();
    }

    @Test
    @DisplayName("IIP R1 P3-2: a restock refund without a reason is refused before the sale's pending stock is posted")
    void restockRefundValidatesBeforeDrain() {
        String p = product("J1-R32V", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String orderId = order(p, 1);
        String invoiceId = settle(orderId, 100);
        String status = "SELECT status::text FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND \"invoiceId\" = ?";
        assertThat(asOrg(() -> jdbc.sql(status).params(org, invoiceId).query(String.class).single()))
                .isEqualTo("pending");
        Res res = keyedRes("POST", "/pos/invoices/" + invoiceId + "/refund", Map.of("reason", " ", "overrideById",
                auditUserId, "overridePin", pin, "stockDisposition", "restock", "cashSessionId", sessionId));
        assertThat(res.status()).isEqualTo(400);
        assertThat(res.raw().body()).contains("A refund reason is required");
        assertThat(asOrg(() -> jdbc.sql(status).params(org, invoiceId).query(String.class).single()))
                .as("a refused refund posts nothing").isEqualTo("pending");
        postJobs();
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ P2-5

    @Test
    @DisplayName("P2-5: a closed POS sale with stock lines but no stock job and no issue is reported")
    void unpostedPosSaleIsReported() {
        String p = product("J1-P25", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String orderId = order(p, 1);
        // K-review 2: the sale is billed under a timing that enqueues no job at settle. Settling under at_invoice and
        // deleting the job raced the scheduled StockPostingWorker (every 30 s), which could post it first and leave
        // issue rows (the check then passed: the flake seen in combined runs).
        orgSetting("inventory.stockPostingTiming", "\"at_fulfillment_complete\"");
        String invoiceId;
        try {
            invoiceId = settle(orderId, 100);
            assertThat(asOrg(() -> jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                    + " \"orderId\" = ?").params(org, orderId).query(Long.class).single())).as("no job").isZero();
            JsonNode check = integrityCheck(integrityReport(), "pos_invoice_unposted");
            assertThat(check.get("ok").asBoolean()).as(check.toString()).isFalse();
            assertThat(check.get("rows").toString()).contains(invoiceId);
        } finally {
            orgSetting("inventory.stockPostingTiming", "\"at_invoice\"");
            asOrgRun(() -> billing.ensureSaleStockJob(orderId));
        }
        postJobs();
        assertThat(integrityCheck(integrityReport(), "pos_invoice_unposted").get("ok").asBoolean()).isTrue();
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ X-10

    @Test
    @DisplayName("X-10: when neither the waste nor its exception row can be written, the void is refused and rolled"
            + " back instead of committing with the failure only logged")
    void wasteFailureThatCannotBeRecordedFailsTheVoid() throws Exception {
        // A variant-tracked product with no variant on the line cannot be issued (PosVoidWasteStockIT).
        String p = product("J1-X10", Map.of("salesPrice", 100, "costPrice", 5, "hasVariants", true));
        String orderId = order(p, 2);
        okA(201, "POST", "/pos/orders/" + orderId + "/fire-kitchen", Map.of());
        String item = itemOf(orderId);
        Res voided;
        try (AutoCloseable fault = injectFault("InventoryException", "INSERT", "kind", "kitchen_waste",
                "organizationId", org)) {
            voided = keyedRes("DELETE", "/pos/orders/" + orderId + "/items/" + item, manager(Map.of("reason",
                    "Dropped", "quantity", 1)));
        }
        assertThat(voided.status()).as(voided.raw().body()).isEqualTo(503);
        assertThat(asOrg(() -> jdbc.sql("SELECT quantity FROM \"OrderItem\" WHERE id = ?").param(item)
                .query(BigDecimal.class).single())).as("the void rolled back").isEqualByComparingTo("2");
        keyed(200, "POST", "/pos/orders/" + orderId + "/cancel", manager(Map.of("reason", "cleanup")));
    }
}
