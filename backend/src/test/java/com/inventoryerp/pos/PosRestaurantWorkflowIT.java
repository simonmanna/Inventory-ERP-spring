package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS remediation W4 (ADR-S098): restaurant workflow on the shared core. Each POS mode resolves to a capability profile
 * (tables, courses, KDS, auto-fire on save, hold/recall, split by seat, blind close …) that an organisation can override;
 * code reads capabilities, never mode names (C4). Restaurant mode holds the kitchen until a course is sent; cafe mode
 * keeps today's auto-send (C5). A table tab keeps each line's course across auto-saves.
 */
class PosRestaurantWorkflowIT extends ApiTestSupport {

    String sfx;
    String registerId;
    String sessionId;
    final List<String> orders = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "RW-" + sfx, "name", "Rest till " + sfx))
                .get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterEach
    void backToCafe() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe", "capabilities", Map.of()));
    }

    @AfterAll
    void cleanup() {
        for (String id : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status NOT IN ('closed', 'cancelled')")
                    .param(id).update();
        }
        forceCloseSessions(List.of(registerId));
    }

    /** A menu item pinned to its own station (so cafe mode auto-sends it on save). */
    String routedProduct() {
        String code = "rw" + UUID.randomUUID().toString().substring(0, 6);
        ok(201, "POST", "/pos/kitchen-stations", Map.of("name", "RW " + code, "code", code));
        return ok(201, "POST", "/pos/menu/items", Map.of("name", "RW dish " + code, "basePrice", 1000,
                "isInventoryTracked", false, "stationCode", code)).get("id").asString();
    }

    Map<String, Object> line(String productId, Integer course) {
        Map<String, Object> l = new LinkedHashMap<>(Map.of("menuItemId", productId, "description", "Dish", "quantity", 1,
                "unitPrice", 1000));
        if (course != null) {
            l.put("course", course);
        }
        return l;
    }

    String order(List<Map<String, Object>> lines) {
        String id = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", lines)).get("id").asString();
        orders.add(id);
        return id;
    }

    JsonNode money(String path, Object body) {
        Res r = call("POST", path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    long tickets(String orderId) {
        return jdbc.sql("SELECT count(*) FROM \"KitchenTicket\" WHERE \"orderId\" = ? AND status::text <> 'cancelled'")
                .param(orderId).query(Long.class).single();
    }

    List<Integer> firedCourses(String orderId) {
        return jdbc.sql("SELECT DISTINCT (x->>'course')::int FROM \"KitchenTicket\" kt, jsonb_array_elements(kt.items) x"
                + " WHERE kt.\"orderId\" = ? AND x->>'course' IS NOT NULL ORDER BY 1").param(orderId).query(Integer.class)
                .list();
    }

    @Test
    @DisplayName("each mode resolves to a capability profile; an organisation can override single capabilities")
    void capabilityProfiles() {
        JsonNode cafe = ok(200, "GET", "/pos/settings", null).get("capabilities");
        assertThat(cafe).as("capabilities on GET /pos/settings").isNotNull();
        assertThat(cafe.get("tables").asBoolean()).isTrue();
        assertThat(cafe.get("courses").asBoolean()).isFalse();
        assertThat(cafe.get("autoFireOnSave").asBoolean()).as("cafe keeps today's auto-send (C5)").isTrue();
        assertThat(cafe.get("holdRecall").asBoolean()).isTrue();

        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        JsonNode rest = ok(200, "GET", "/pos/settings", null);
        assertThat(rest.get("posMode").asString()).isEqualTo("restaurant");
        assertThat(rest.get("capabilities").get("courses").asBoolean()).isTrue();
        assertThat(rest.get("capabilities").get("autoFireOnSave").asBoolean()).isFalse();
        assertThat(rest.get("capabilities").get("splitBySeat").asBoolean()).isTrue();

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("autoFireOnSave", true)));
        assertThat(ok(200, "GET", "/pos/settings", null).get("capabilities").get("autoFireOnSave").asBoolean())
                .as("org override wins over the mode default").isTrue();

        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "takeaway", "capabilities", Map.of()));
        JsonNode take = ok(200, "GET", "/pos/settings", null).get("capabilities");
        assertThat(take.get("tables").asBoolean()).isFalse();
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "bar"));
        assertThat(ok(200, "GET", "/pos/settings", null).get("capabilities").get("tables").asBoolean()).isTrue();

        Res bad = call("PATCH", "/pos/settings", Map.of("posMode", "nightclub"), adminToken);
        assertThat(bad.status()).isEqualTo(400);
        Res badCap = call("PATCH", "/pos/settings", Map.of("capabilities", Map.of("teleport", true)), adminToken);
        assertThat(badCap.status()).as("unknown capability refused").isEqualTo(400);
    }

    @Test
    @DisplayName("cafe mode: saving an order still auto-sends station-routed lines (unchanged)")
    void cafeAutoSends() {
        String p = routedProduct();
        String id = order(List.of(line(p, null)));
        assertThat(tickets(id)).isEqualTo(1);
    }

    @Test
    @DisplayName("restaurant mode: saving holds the kitchen; 'send course 1' sends course 1 only, then course 2")
    void restaurantHoldsAndFiresByCourse() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        String p = routedProduct();
        String id = order(List.of(line(p, 1), line(p, 2)));
        assertThat(tickets(id)).as("nothing sent on save").isZero();

        ok(201, "POST", "/pos/orders/" + id + "/fire-kitchen", Map.of("course", 1));
        assertThat(firedCourses(id)).containsExactly(1);
        assertThat(jdbc.sql("SELECT course, \"kotPrintedQty\"::float8 FROM \"OrderItem\" WHERE \"orderId\" = ? ORDER BY course")
                .param(id).query((rs, n) -> rs.getInt(1) + ":" + rs.getDouble(2)).list())
                .as("the paper KOT for course 1 does not claim course 2").containsExactly("1:1.0", "2:0.0");
        ok(201, "POST", "/pos/orders/" + id + "/fire-kitchen", Map.of("course", 2));
        assertThat(firedCourses(id)).containsExactly(1, 2);
    }

    @Test
    @DisplayName("auto-fire with courses on: only the first course (and lines without a course) go on save")
    void autoFireSendsFirstCourseOnly() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant", "capabilities", Map.of("autoFireOnSave", true)));
        String p = routedProduct();
        String id = order(List.of(line(p, 1), line(p, 2)));
        assertThat(firedCourses(id)).containsExactly(1);
    }

    @Test
    @DisplayName("#111: 'Send items' sends only lines without a course; held courses stay held")
    void uncoursedOnlyKeepsCoursesHeld() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        String p = routedProduct();
        String id = order(List.of(line(p, null), line(p, 2)));
        assertThat(tickets(id)).isZero();
        ok(201, "POST", "/pos/orders/" + id + "/fire-kitchen", Map.of("uncoursedOnly", true));
        assertThat(tickets(id)).as("the uncoursed drink went").isEqualTo(1);
        assertThat(firedCourses(id)).as("course 2 still held").isEmpty();
        ok(201, "POST", "/pos/orders/" + id + "/fire-kitchen", Map.of("course", 2));
        assertThat(firedCourses(id)).containsExactly(2);
    }

    @Test
    @DisplayName("#111: auto-fire with courses sends the order's first course even when it is not numbered 1")
    void autoFireSendsLowestCourse() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant", "capabilities", Map.of("autoFireOnSave", true)));
        String p = routedProduct();
        String id = order(List.of(line(p, 2), line(p, 3)));
        assertThat(firedCourses(id)).as("course 2 is this order's first course").containsExactly(2);
    }

    @Test
    @DisplayName("a voided sale leaves the kitchen screen, a refunded one was cooked and stays; a dish that took nothing"
            + " out of stock goes back to stock without a movement")
    void voidStopsTheKitchen() {
        String untracked = routedProduct();
        // Tracked, but of an ingredient nobody counts: the sale issues nothing either
        String water = ok(201, "POST", "/products", Map.of("code", "RW-W-" + sfx, "name", "Tap water " + sfx,
                "productType", "service", "salesPrice", 0)).get("id").asString();
        String uncounted = routedProduct();
        ok(200, "PATCH", "/pos/menu/items/" + uncounted, Map.of("isInventoryTracked", true, "ingredients",
                List.of(Map.of("productId", water, "quantity", 1))));
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class)
                .single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", "4826"));
        for (boolean voided : List.of(true, false)) {
            String dish = voided ? uncounted : untracked;
            JsonNode sale = money("/pos/checkout", Map.of("cashSessionId", sessionId, "lines",
                    List.of(line(dish, null)), "tenders", List.of(Map.of("method", "cash", "amount", 1000))));
            String orderId = sale.get("orderId").asString();
            assertThat(tickets(orderId)).isEqualTo(1);
            String invoiceId = sale.get("invoiceId").asString();
            money(voided ? "/pos/sales/" + invoiceId + "/void" : "/pos/invoices/" + invoiceId + "/refund",
                    Map.of("reason", "Wrong dish", "overrideById", adminId, "overridePin", "4826", "stockDisposition",
                            "restock", "cashSessionId", sessionId));
            assertThat(jdbc.sql("SELECT status::text FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                    .query(String.class).single()).isEqualTo("refunded");
            assertThat(tickets(orderId)).as(voided ? "voided" : "refunded").isEqualTo(voided ? 0 : 1);
            assertThat(jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"referenceId\" IN (SELECT id FROM"
                    + " \"PosRefund\" WHERE \"invoiceId\" = ?)").param(invoiceId).query(Long.class).single()).isZero();
        }
    }

    @Test
    @DisplayName("a table tab keeps each line's course across auto-saves")
    void tabKeepsCourse() {
        String tableId = ok(201, "POST", "/pos/tables", Map.of("name", "RW " + sfx, "number",
                (int) (Math.random() * 90000) + 10000)).get("id").asString();
        String p = routedProduct();
        Map<String, Object> l = new LinkedHashMap<>(line(p, 2));
        JsonNode tab = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId, "lines",
                List.of(l), "newRound", true));
        orders.add(tab.get("id").asString());
        Integer course = jdbc.sql("SELECT course FROM \"OrderItem\" WHERE \"orderId\" = ?").param(tab.get("id")
                .asString()).query(Integer.class).single();
        assertThat(course).isEqualTo(2);
        JsonNode view = ok(200, "GET", "/pos/tabs/" + tableId, null);
        assertThat(view.get("lines").get(0).get("course").asInt()).isEqualTo(2);
    }
}
