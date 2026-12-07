package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * Android till review 2026-12-01, stages A0/A1: what the server does with sales replayed from an offline till —
 * service charge the till collected (B2), kitchen tickets the till already printed (H1), a table the web holds (H2),
 * the company-wide POS mode (H3) and a correction for an op a supervisor already recovered (H4).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncAndroidReplayIT extends ApiTestSupport {

    static final AtomicInteger TABLE = new AtomicInteger(940_000 + (int) (Math.random() * 9_000));

    String token;
    String deviceId;
    String adminId;
    String productId;
    String registerId;
    String session;
    int seq;

    @BeforeAll
    void fixtures() {
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Replay tablet", "platform",
                "android"));
        token = device.get("deviceToken").asString();
        deviceId = device.get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "AREP-" + sfx, "name", "Replay soup " + sfx,
                "productType", "service", "salesPrice", 100, "costPrice", 0)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "AREP-" + sfx, "name", "Replay till " + sfx))
                .get("id").asString();
        pinPosWarehouse();
        session = "sess-" + UUID.randomUUID();
        JsonNode open = push(List.of(op("cash_session.open", Map.of("clientId", session, "cashRegisterId", registerId,
                "openingFloat", 0), null)));
        assertThat(open.get("results").get(0).get("status").asString()).as(open.toString()).isEqualTo("applied");
    }

    @AfterEach
    void backToDefaults() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe", "capabilities", Map.of(), "serviceCharge",
                Map.of("enabled", false, "percent", 0, "taxable", true, "appliesTo", "dine_in", "taxId", "")));
    }

    @AfterAll
    void cleanup() {
        jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'discarded' WHERE \"deviceId\" = ? AND status = 'open'")
                .param(deviceId).update();
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    Map<String, Object> op(String type, Map<String, Object> payload, String supersedes) {
        return op(type, payload, adminId, supersedes);
    }

    Map<String, Object> op(String type, Map<String, Object> payload, String actor, String supersedes) {
        seq++;
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("opId", "op-" + UUID.randomUUID());
        o.put("deviceSeq", seq);
        o.put("type", type);
        o.put("actorUserId", actor);
        o.put("occurredAt", Instant.now().toString());
        o.put("payload", payload);
        if (supersedes != null) {
            o.put("supersedesOpId", supersedes);
        }
        return o;
    }

    JsonNode push(List<Map<String, Object>> ops) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", ops), Map.of("X-Device-Token", token));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body();
    }

    JsonNode pushOne(Map<String, Object> op) {
        return push(List.of(op)).get("results").get(0);
    }

    String table() {
        int n = TABLE.incrementAndGet();
        return ok(201, "POST", "/pos/tables", Map.of("name", "AR " + n, "number", n)).get("id").asString();
    }

    /** A dine-in sale of {@code qty} soups at 100 on {@code table}, paid {@code paid} in cash. */
    Map<String, Object> sale(String table, int qty, int paid, Map<String, Object> extra) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("clientId", "sale-" + UUID.randomUUID());
        p.put("cashSessionId", session);
        p.put("orderType", "dine_in");
        p.put("tableId", table);
        p.put("lines", List.of(Map.of("productId", productId, "description", "Soup", "quantity", qty, "unitPrice",
                100)));
        p.put("tenders", List.of(Map.of("method", "cash", "amount", paid)));
        p.put("amountTendered", paid);
        p.putAll(extra);
        return p;
    }

    BigDecimal invoiceTotal(JsonNode result) {
        return jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?")
                .param(result.get("mapping").get("invoiceId").asString()).query(BigDecimal.class).single();
    }

    String orderId(JsonNode result) {
        return result.get("mapping").get("orderId").asString();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("H3: a till user without setting:update cannot flip the company-wide pos.mode")
    void posModeNeedsPermission() {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "ReplayCashier-" + role,
                new String[] {"pos:read", "pos:checkout"}).update();
        String cashier = createUser(demoOrg, "arep-c-" + UUID.randomUUID() + "@demo.test", "Sync@12345", role);
        JsonNode r = pushOne(op("setting.set", Map.of("key", "pos.mode", "value", "retail"), cashier, null));
        assertThat(r.get("status").asString()).isEqualTo("failed");
        assertThat(r.get("httpStatus").asInt()).isEqualTo(403);
        assertThat(r.get("error").asString()).isEqualTo("Changing the POS mode needs the setting:update permission");
        assertThat(ok(200, "GET", "/pos/settings", null).get("posMode").asString()).isNotEqualTo("retail");
        JsonNode admin = pushOne(op("setting.set", Map.of("key", "pos.mode", "value", "cafe"), null));
        assertThat(admin.get("status").asString()).as(admin.toString()).isEqualTo("applied");
    }

    @Test
    @DisplayName("B2: the service charge a till collected is recorded; an older till's sale is kept without it")
    void serviceChargeFromTill() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant", "serviceCharge", Map.of("enabled", true,
                "percent", 10, "taxable", false)));
        JsonNode policy = null;
        for (JsonNode row : call("GET", "/sync/pull?scopes=settings", null, Map.of("X-Device-Token", token)).body()
                .get("data").get("settings")) {
            if ("pos.serviceCharge".equals(row.get("key").asString())) {
                policy = row.get("value");
            }
        }
        assertThat(policy).as("the till is told the service-charge policy").isNotNull();
        assertThat(policy.get("active").asBoolean()).isTrue();
        assertThat(policy.get("percent").asDouble()).isEqualTo(10.0);
        assertThat(policy.get("appliesTo").asString()).isEqualTo("dine_in");
        assertThat(policy.get("effectiveTaxId").isNull()).isTrue();
        assertThat(policy.get("lineLabel").asString()).isEqualTo("Service charge 10%");
        JsonNode caps = null;
        for (JsonNode row : call("GET", "/sync/pull?scopes=settings", null, Map.of("X-Device-Token", token)).body()
                .get("data").get("settings")) {
            if ("pos.capabilities".equals(row.get("key").asString())) {
                caps = row.get("value");
            }
        }
        assertThat(caps).as("the till is told the resolved capabilities").isNotNull();
        assertThat(caps.get("tips").asBoolean()).as("restaurant mode takes tips").isTrue();
        assertThat(caps.get("serviceCharge").asBoolean()).isTrue();
        JsonNode charged = pushOne(op("sale.checkout", sale(table(), 3, 330, Map.of("serviceChargeApplied", true)),
                null));
        assertThat(charged.get("status").asString()).as(charged.toString()).isEqualTo("applied");
        assertThat(invoiceTotal(charged)).isEqualByComparingTo("330");
        assertThat(jdbc.sql("SELECT count(*)::int FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? AND \"lineKind\" = ?")
                .params(charged.get("mapping").get("invoiceId").asString(), "service_charge").query(Integer.class)
                .single()).isEqualTo(1);
        JsonNode legacy = pushOne(op("sale.checkout", sale(table(), 3, 300, Map.of()), null));
        assertThat(legacy.get("status").asString()).as(legacy.toString()).isEqualTo("applied");
        assertThat(invoiceTotal(legacy)).isEqualByComparingTo("300");
    }

    @Test
    @DisplayName("M2: a cash tip taken on the till is recorded with the sale, the bill stays the bill")
    void cashTipFromTill() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        // 100 bill + 20 tip handed over in cash as 150: the legs settle the bill, the tip comes out of the cash.
        Map<String, Object> s = sale(table(), 1, 100, Map.of("tip", Map.of("amount", 20, "method", "cash")));
        s.put("amountTendered", 150);
        JsonNode r = pushOne(op("sale.checkout", s, null));
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        assertThat(invoiceTotal(r)).isEqualByComparingTo("100");
        assertThat(jdbc.sql("SELECT amount FROM \"PosTip\" WHERE \"invoiceId\" = ? AND kind = 'tip'")
                .param(r.get("mapping").get("invoiceId").asString()).query(BigDecimal.class).single())
                .isEqualByComparingTo("20");
    }

    @Test
    @DisplayName("H1: a sale whose till printed the kitchen ticket is not fired again at sync")
    void noSecondKitchenTicket() {
        JsonNode printed = pushOne(op("sale.checkout", sale(table(), 1, 100, Map.of("kitchenFired", true)), null));
        assertThat(printed.get("status").asString()).as(printed.toString()).isEqualTo("applied");
        assertThat(jdbc.sql("SELECT coalesce(sum(\"kitchenPrintCount\"), 0)::int FROM \"OrderItem\" WHERE \"orderId\" = ?")
                .param(orderId(printed)).query(Integer.class).single()).isZero();
        JsonNode unprinted = pushOne(op("sale.checkout", sale(table(), 1, 100, Map.of()), null));
        assertThat(jdbc.sql("SELECT coalesce(sum(\"kitchenPrintCount\"), 0)::int FROM \"OrderItem\" WHERE \"orderId\" = ?")
                .param(orderId(unprinted)).query(Integer.class).single())
                .as(unprinted + " items " + jdbc.sql("SELECT \"productId\", \"kitchenStatus\", \"kitchenPrintCount\""
                        + " FROM \"OrderItem\" WHERE \"orderId\" = ?").param(orderId(unprinted)).query().listOfRows())
                .isPositive(); // one fire counts the kitchen-screen ticket and the paper KOT
    }

    @Test
    @DisplayName("H2: a paid offline sale on a table the web holds is kept off the table, not dead-lettered")
    void heldTableKeepsTheSale() {
        String table = table();
        Res web = as("POST", "/pos/orders", Map.of("orderType", "dine_in", "tableId", table, "guestCount", 2, "lines",
                List.of(Map.of("productId", productId, "description", "Soup", "quantity", 1, "unitPrice", 100))));
        assertThat(web.status()).as(web.raw().body()).isEqualTo(201);
        String held = web.body().get("orderNumber").asString();
        try {
            JsonNode r = pushOne(op("sale.checkout", sale(table, 2, 200, Map.of()), null));
            assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
            Map<String, Object> order = jdbc.sql("SELECT \"tableId\", notes FROM \"Order\" WHERE id = ?")
                    .param(orderId(r)).query().singleRow();
            assertThat(order.get("tableId")).isNull();
            assertThat((String) order.get("notes")).contains("table held by order " + held);
            Res online = as("POST", "/pos/orders", Map.of("orderType", "dine_in", "tableId", table, "guestCount", 2,
                    "lines",
                    List.of(Map.of("productId", productId, "description", "Soup", "quantity", 1, "unitPrice", 100))));
            assertThat(online.status()).isEqualTo(409);
        } finally {
            releaseHeldOrders();
        }
    }

    @Test
    @DisplayName("H4: a correction for an op a supervisor already recovered is refused, so the sale posts once")
    void correctionAfterRecovery() {
        Map<String, Object> bad = op("sale.checkout", sale(table(), 1, 100, Map.of("cashSessionId",
                "sess-missing-" + UUID.randomUUID())), null);
        JsonNode first = pushOne(bad);
        assertThat(first.get("status").asString()).isEqualTo("failed");
        String original = (String) bad.get("opId");
        // A supervisor recovered it on the server (SyncDeadLetterService.recover marks it like this).
        jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'resolved', \"recoveredById\" = ?, \"recoveredAt\" = now()"
                + " WHERE \"organizationId\" = ? AND \"opId\" = ?").params(adminId, demoOrg, original).update();
        JsonNode correction = pushOne(op("sale.checkout", sale(table(), 1, 100, Map.of()), original));
        assertThat(correction.get("status").asString()).isEqualTo("failed");
        assertThat(correction.get("code").asString()).isEqualTo("SUPERSEDED_ALREADY_APPLIED");
        assertThat(correction.get("httpStatus").asInt()).isEqualTo(409);
    }

    @Test
    @DisplayName("H8: only a revoked device gets code DEVICE_REVOKED; an unknown token does not")
    void revocationIsExplicit() {
        JsonNode d = ok(201, "POST", "/sync/devices/register", Map.of("name", "Revoked tablet", "platform", "android"));
        String t = d.get("deviceToken").asString();
        ok(201, "POST", "/sync/devices/" + d.get("id").asString() + "/revoke", null);
        Res revoked = call("GET", "/sync/pull?scopes=taxes", null, Map.of("X-Device-Token", t));
        assertThat(revoked.status()).isEqualTo(401);
        assertThat(revoked.body().get("message").asString()).isEqualTo("A valid X-Device-Token is required");
        assertThat(revoked.body().get("code").asString()).isEqualTo("DEVICE_REVOKED");
        Res unknown = call("GET", "/sync/pull?scopes=taxes", null, Map.of("X-Device-Token", "not-a-token"));
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(unknown.body().has("code") && "DEVICE_REVOKED".equals(unknown.body().get("code").asString()))
                .isFalse();
    }
}
