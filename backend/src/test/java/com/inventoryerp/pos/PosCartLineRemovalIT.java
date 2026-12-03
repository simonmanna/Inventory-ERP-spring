package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * Cart line removals (AI-0, ADR-S102): an Android till pushes the lines it took off or reduced before sending them to
 * the kitchen as the {@code sale.line_removed} op. Offline, resent, repeatedly changed and cleared carts each keep an
 * exact history; the projection puts every line on the loss-prevention ledger, where it opens no case on its own.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosCartLineRemovalIT extends ApiTestSupport {

    String registerId;
    String cashierId;
    String sessionId;
    String deviceId;
    String deviceToken;
    int seq;

    @BeforeAll
    void fixtures() {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "Cart-" + role,
                        new String[] {"cash_session:open", "cash_session:read", "pos:access"}).update();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        cashierId = createUser(demoOrg, "cart-" + suffix + "@demo.test", "Cart@12345", role);
        String cashier = login("DEMO", "cart-" + suffix + "@demo.test", "Cart@12345");
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "CLR-" + suffix.toUpperCase(), "name",
                "Cart till " + suffix)).get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + cashier, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Cart tablet", "platform",
                "android"));
        deviceId = device.get("id").asString();
        deviceToken = device.get("deviceToken").asString();
    }

    @AfterAll
    void cleanup() {
        ok(201, "POST", "/sync/devices/" + deviceId + "/revoke", null);
        forceCloseSessions(List.of(registerId));
    }

    Map<String, Object> op(String opId, int deviceSeq, Instant at, Map<String, Object> payload) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("opId", opId);
        op.put("deviceSeq", deviceSeq);
        op.put("type", "sale.line_removed");
        op.put("actorUserId", cashierId);
        op.put("occurredAt", at.toString());
        op.put("payload", payload);
        return op;
    }

    static Map<String, Object> line(String description, String action, Object previous, Object next, Object price) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("description", description);
        l.put("action", action);
        l.put("previousQuantity", previous);
        l.put("newQuantity", next);
        l.put("unitPrice", price);
        return l;
    }

    Map<String, Object> payload(String cart, List<Map<String, Object>> lines) {
        return new LinkedHashMap<>(Map.of("sessionId", sessionId, "cartRef", cart, "lines", lines));
    }

    JsonNode push(List<Map<String, Object>> ops) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", ops), Map.of("X-Device-Token",
                deviceToken));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results");
    }

    List<Map<String, Object>> rows(String cart) {
        return jdbc.sql("SELECT action, \"previousQuantity\", \"newQuantity\", amount, \"cashSessionId\","
                + " \"cashRegisterId\", \"userId\", \"deviceId\", \"occurredAt\" FROM \"PosCartLineRemoval\" WHERE"
                + " \"organizationId\" = ? AND \"cartRef\" = ? ORDER BY \"occurredAt\", \"lineNo\"").params(demoOrg,
                        cart).query().listOfRows();
    }

    @Test
    @Order(1)
    @DisplayName("a cleared cart of three lines is three rows; the same op resent is replayed and adds none")
    void clearedCartAndDuplicate() {
        String cart = "cart-" + UUID.randomUUID();
        String opId = "op-" + UUID.randomUUID();
        Map<String, Object> op = op(opId, ++seq, Instant.now(), payload(cart, List.of(
                line("Latte", "cleared", 2, 0, 4500), line("Muffin", "cleared", 1, 0, 3000),
                line("Water", "cleared", 3, 0, 1500))));
        JsonNode first = push(List.of(op)).get(0);
        assertThat(first.get("status").asString()).as(first.toString()).isEqualTo("applied");
        assertThat(rows(cart)).hasSize(3);
        Map<String, Object> r = rows(cart).getFirst();
        assertThat(r.get("cashSessionId")).isEqualTo(sessionId);
        assertThat(r.get("cashRegisterId")).isEqualTo(registerId);
        assertThat(r.get("userId")).isEqualTo(cashierId);
        assertThat(r.get("deviceId")).isEqualTo(deviceId);
        assertThat((BigDecimal) r.get("amount")).isEqualByComparingTo("9000");

        JsonNode again = push(List.of(op)).get(0);
        assertThat(again.get("status").asString()).as(again.toString()).isIn("replayed", "applied");
        assertThat(rows(cart)).as("a resend never records a line twice").hasSize(3);
    }

    @Test
    @Order(2)
    @DisplayName("repeated quantity changes on one line keep each step and add up to the line, never more")
    void repeatedChanges() {
        String cart = "cart-" + UUID.randomUUID();
        Instant t = Instant.now().minus(10, ChronoUnit.MINUTES);
        JsonNode results = push(List.of(
                op("op-" + UUID.randomUUID(), ++seq, t, payload(cart, List.of(line("Beer", "reduced", 5, 3, 6000)))),
                op("op-" + UUID.randomUUID(), ++seq, t.plusSeconds(30), payload(cart, List.of(line("Beer", "reduced",
                        3, 1, 6000)))),
                op("op-" + UUID.randomUUID(), ++seq, t.plusSeconds(60), payload(cart, List.of(line("Beer", "removed",
                        1, 0, 6000))))));
        for (JsonNode r : results) {
            assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        }
        List<Map<String, Object>> rows = rows(cart);
        assertThat(rows).extracting(x -> x.get("action")).containsExactly("reduced", "reduced", "removed");
        BigDecimal total = rows.stream().map(x -> (BigDecimal) x.get("amount")).reduce(BigDecimal.ZERO,
                BigDecimal::add);
        assertThat(total).as("2 + 2 + 1 beers at 6,000").isEqualByComparingTo("30000");
    }

    @Test
    @Order(3)
    @DisplayName("a removal made offline keeps the till's time when it syncs hours later")
    void offlineKeepsDeviceTime() {
        String cart = "cart-" + UUID.randomUUID();
        Instant then = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);
        JsonNode r = push(List.of(op("op-" + UUID.randomUUID(), ++seq, then, payload(cart, List.of(line("Tea",
                "removed", 1, 0, null)))))).get(0);
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        Map<String, Object> row = rows(cart).getFirst();
        assertThat(((java.sql.Timestamp) row.get("occurredAt")).toInstant()).isEqualTo(then);
        assertThat(row.get("amount")).as("no price, no amount").isNull();
    }

    @Test
    @Order(4)
    @DisplayName("inconsistent lines are refused; another organization's till cannot name this shift")
    void refusedAndIsolated() {
        JsonNode bad = push(List.of(op("op-" + UUID.randomUUID(), ++seq, Instant.now(), payload("cart-bad",
                List.of(line("Cake", "reduced", 2, 0, 100)))))).get(0);
        assertThat(bad.get("status").asString()).isEqualTo("failed");
        assertThat(bad.get("error").asString())
                .isEqualTo("A reduced line keeps a quantity above 0; a removed or cleared line keeps 0");
        JsonNode up = push(List.of(op("op-" + UUID.randomUUID(), ++seq, Instant.now(), payload("cart-bad",
                List.of(line("Cake", "removed", 1, 2, 100)))))).get(0);
        assertThat(up.get("error").asString()).isEqualTo("newQuantity must be at least 0 and below previousQuantity");

        Res other = call("POST", "/sync/devices/register", Map.of("name", "Other tablet", "platform", "android"),
                otherToken);
        JsonNode od = other.body();
        Map<String, Object> op = op("op-" + UUID.randomUUID(), 1, Instant.now(), payload("cart-x", List.of(line(
                "Cake", "removed", 1, 0, 100))));
        // The other organization's own staff member is the actor; only the shift id is borrowed from DEMO.
        op.put("actorUserId", jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? ORDER BY \"createdAt\""
                + " LIMIT 1").param(otherOrg).query(String.class).single());
        Res pushed = call("POST", "/sync/push", Map.of("deviceId", od.get("id").asString(), "ops", List.of(op)),
                Map.of("X-Device-Token", od.get("deviceToken").asString()));
        JsonNode res = pushed.body().get("results").get(0);
        assertThat(res.get("status").asString()).isEqualTo("failed");
        assertThat(res.get("error").asString()).isEqualTo("Cash session not found");
        assertThat(jdbc.sql("SELECT count(*) FROM \"PosCartLineRemoval\" WHERE \"organizationId\" <> ? AND"
                + " \"cashSessionId\" = ?").params(demoOrg, sessionId).query(Long.class).single()).isZero();
    }

    @Test
    @Order(5)
    @DisplayName("each line becomes one sale.line_removed ledger event; a second sweep adds none; no case opens")
    void projection() {
        // Only cases about this test's own cashier, till or shift: the sweep reads the whole DEMO org, so it can open
        // cases for records other test classes wrote meanwhile.
        String casesSql = "SELECT count(*) FROM \"LpCase\" WHERE \"organizationId\" = ? AND (\"subjectUserId\" = ?"
                + " OR \"subjectId\" IN (?, ?, ?))";
        long casesBefore = jdbc.sql(casesSql).params(demoOrg, cashierId, cashierId, registerId, sessionId)
                .query(Long.class).single();
        drainOutboxFully();
        ok(201, "POST", "/loss-prevention/projection/run", null);
        String countSql = "SELECT count(*) FROM \"LpEvent\" WHERE \"organizationId\" = ? AND source = 'erp-pos' AND"
                + " type = 'sale.line_removed' AND \"actorId\" = ?";
        // 3 cleared + 3 changes + 1 offline removal.
        assertThat(jdbc.sql(countSql).params(demoOrg, cashierId).query(Long.class).single()).isEqualTo(7);
        Map<String, Object> e = jdbc.sql("SELECT \"evidenceLevel\", \"sessionId\", payload ->> 'tillId' AS till,"
                + " payload ->> 'action' AS action, payload ->> 'stage' AS stage FROM \"LpEvent\" WHERE"
                + " \"organizationId\" = ? AND type = 'sale.line_removed' AND \"actorId\" = ? AND payload ->>"
                + " 'description' = 'Muffin'").params(demoOrg, cashierId).query().singleRow();
        assertThat(e.get("evidenceLevel")).isEqualTo("item");
        assertThat(e.get("sessionId")).isEqualTo(sessionId);
        assertThat(e.get("till")).isEqualTo(registerId);
        assertThat(e.get("action")).isEqualTo("cleared");
        assertThat(e.get("stage")).isEqualTo("before_send");
        ok(201, "POST", "/loss-prevention/projection/run", null);
        assertThat(jdbc.sql(countSql).params(demoOrg, cashierId).query(Long.class).single()).isEqualTo(7);
        assertThat(jdbc.sql(casesSql).params(demoOrg, cashierId, cashierId, registerId, sessionId).query(Long.class)
                .single()).as("a removal alone opens no case").isEqualTo(casesBefore);
    }
}
