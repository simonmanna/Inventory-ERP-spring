package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/** Who may make which entry from a till or phone (docs/spec/sync.md, "Entries from a device: who may"). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncEntryRightsIT extends ApiTestSupport {

    String deviceId;
    String token;
    String admin;
    String nobody;
    int seq;

    /** One kind of row: how it is sent, its table, and the rights that are enough to add, change and delete it. */
    record Kind(String type, String table, Map<String, Object> fields, List<String> add, List<String> change,
            List<String> delete) {}

    @BeforeAll
    void setUp() {
        JsonNode d = ok(201, "POST", "/sync/devices/register", Map.of("name", "Entry phone " + id().substring(0, 6),
                "platform", "android"));
        deviceId = d.get("id").asString();
        token = d.get("deviceToken").asString();
        admin = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        // What every cashier, cook or buyer may see; no right to enter any of these.
        nobody = person("pos:read", "product:read", "partner:read", "tax:read", "tables:view", "cash_register:read",
                "inventory:read", "expense:read");
    }

    static String id() {
        return UUID.randomUUID().toString();
    }

    String person(String... rights) {
        String role = id();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES (?,"
                + " ?, ?, false, ?, now())").params(role, demoOrg, "Entry-" + role, rights).update();
        return createUser(demoOrg, "entry-" + id() + "@demo.test", "Some@12345", role);
    }

    JsonNode push(String actor, String type, Map<String, Object> payload) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(Map.of("opId", id(), "deviceSeq",
                ++seq, "type", type, "actorUserId", actor, "occurredAt", Instant.now().toString(), "payload", payload))),
                Map.of("X-Device-Token", token, "X-Sync-Protocol", "2.0"));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    static boolean refused(JsonNode r) {
        return "failed".equals(r.get("status").asString()) && r.get("httpStatus").asInt() == 403
                && "PERMISSION_DENIED".equals(r.get("code").asString());
    }

    static boolean applied(JsonNode r) {
        return "applied".equals(r.get("status").asString());
    }

    String name(Kind k, String id) {
        return jdbc.sql("SELECT name FROM \"" + k.table() + "\" WHERE id = ?").param(id).query(String.class).optional()
                .orElse(null);
    }

    static Map<String, Object> row(Kind k, String id, String name) {
        Map<String, Object> p = new LinkedHashMap<>(k.fields());
        p.put("id", id);
        p.put("name", name);
        if (k.type().equals("posTable")) {
            p.put("number", 100_000 + new java.util.Random().nextInt(800_000));
        }
        return p;
    }

    List<Kind> kinds() {
        String category = id();
        assertThat(applied(push(admin, "menuCategory.upsert", Map.of("id", category, "name", "Cat " + category)))).isTrue();
        List<String> product = List.of("product:create", "product:update");
        return List.of(
                new Kind("customer", "Partner", Map.of(), List.of("partner:create", "pos:checkout"),
                        List.of("partner:update"), List.of("partner:delete")),
                new Kind("menuCategory", "MenuCategory", Map.of(), List.of("menu_categories.create", "product:create",
                        "product:update"), List.of("menu_categories.edit", "product:update"),
                        List.of("menu_categories.delete", "product:delete")),
                new Kind("menuItem", "MenuItem", Map.of("categoryId", category, "basePrice", 5), List.of("menu.create",
                        "product:create", "product:update"), List.of("menu.edit", "product:update"),
                        List.of("menu.delete", "product:delete")),
                new Kind("modifierGroup", "ModifierGroup", Map.of(), product, List.of("product:update"),
                        List.of("product:delete")),
                new Kind("accompanimentGroup", "AccompanimentGroup", Map.of(), product, List.of("product:update"),
                        List.of("product:delete")),
                new Kind("tax", "Tax", Map.of("rate", 5), List.of("tax:create", "tax:update"), List.of("tax:update"),
                        List.of("tax:delete")),
                new Kind("productCategory", "ProductCategory", Map.of(), List.of("product_category:create",
                        "product:create", "product:update"), List.of("product_category:update", "product:update"),
                        List.of("product_category:delete", "product:delete")),
                new Kind("posTable", "PosTable", Map.of("seats", 4), List.of("tables:create", "tables:edit"),
                        List.of("tables:edit"), List.of("tables:delete")),
                new Kind("cashRegister", "CashRegister", Map.of(), List.of("cash_register:create",
                        "cash_register:update"), List.of("cash_register:update"), List.of("cash_register:delete")));
    }

    @Test
    @DisplayName("without the right nothing can be added, changed or deleted")
    void refusedWithout() {
        List<String> open = new ArrayList<>();
        for (Kind k : kinds()) {
            String id = id();
            if (!refused(push(nobody, k.type() + ".upsert", row(k, id, "New")))) {
                open.add(k.type() + " add");
            }
            String there = id();
            assertThat(applied(push(admin, k.type() + ".upsert", row(k, there, "Before " + there)))).as(k.type()).isTrue();
            if (!refused(push(nobody, k.type() + ".upsert", row(k, there, "After")))
                    || !("Before " + there).equals(name(k, there))) {
                open.add(k.type() + " change");
            }
            if (!refused(push(nobody, k.type() + ".delete", Map.of("id", there)))) {
                open.add(k.type() + " delete");
            }
        }
        assertThat(open).as("taken from a person without the right").isEmpty();
    }

    @Test
    @DisplayName("each named right is enough for its own entry, and the right to add is not one to change")
    void eachRightIsEnough() {
        for (Kind k : kinds()) {
            for (String right : k.add()) {
                String id = id();
                JsonNode r = push(person(right), k.type() + ".upsert", row(k, id, "New " + id));
                assertThat(applied(r)).as(k.type() + " added with " + right + ": " + r).isTrue();
                assertThat(name(k, id)).isEqualTo("New " + id);
                if (!k.change().contains(right)) {
                    assertThat(refused(push(person(right), k.type() + ".upsert", row(k, id, "Other")))).as(k.type()
                            + " changed with " + right).isTrue();
                }
            }
            String id = id();
            assertThat(applied(push(admin, k.type() + ".upsert", row(k, id, "New " + id)))).as(k.type()).isTrue();
            for (String right : k.change()) {
                JsonNode r = push(person(right), k.type() + ".upsert", row(k, id, right + " " + id));
                assertThat(applied(r)).as(k.type() + " changed with " + right + ": " + r).isTrue();
                assertThat(name(k, id)).isEqualTo(right + " " + id);
            }
            for (String right : k.delete()) {
                String gone = id();
                assertThat(applied(push(admin, k.type() + ".upsert", row(k, gone, "Gone " + gone)))).as(k.type()).isTrue();
                JsonNode r = push(person(right), k.type() + ".delete", Map.of("id", gone));
                assertThat(applied(r)).as(k.type() + " deleted with " + right + ": " + r).isTrue();
            }
        }
    }

    @Test
    @DisplayName("reservations, stock and expenses need their right; with it the entry itself is looked at")
    void otherEntries() {
        Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
        Instant start = Instant.now().plusSeconds(86_400);
        entries.put("reservation.create", Map.of("tableId", id(), "customerName", "Ola", "startAt", start.toString(),
                "endAt", start.plusSeconds(3600).toString(), "partySize", 2));
        entries.put("reservation.seat", Map.of("reservationId", id()));
        entries.put("reservation.cancel", Map.of("reservationId", id()));
        entries.put("reservation.noShow", Map.of("reservationId", id()));
        List<Map<String, Object>> items = List.of(Map.of("productId", id(), "quantity", 1));
        entries.put("stock.in", Map.of("locationId", id(), "items", items));
        entries.put("stock.out", Map.of("locationId", id(), "items", items));
        entries.put("stock.count", Map.of("locationId", id(), "lines", items));
        entries.put("expense.create", Map.of("title", "Ice", "amount", 25, "expenseDate", LocalDate.now().toString(),
                "paymentType", "CREDIT", "categoryId", id()));
        String allowed = person("tables:reserve", "inventory_doc:create", "inventory_count:count", "expense:create");
        List<String> open = new ArrayList<>();
        List<String> shut = new ArrayList<>();
        entries.forEach((type, payload) -> {
            JsonNode without = push(nobody, type, payload);
            if (!without.toString().contains("Missing required permission(s)")) {
                open.add(type);
            }
            if (push(allowed, type, payload).toString().contains("Missing required permission(s)")) {
                shut.add(type);
            }
        });
        assertThat(open).as("looked at although the person has no right").isEmpty();
        assertThat(shut).as("refused although the person has the right").isEmpty();
    }

    @Test
    @DisplayName("a cashier adds a customer at the till but does not change or delete one")
    void cashierAddsCustomer() {
        String cashier = person("pos:checkout", "pos:credit", "partner:read");
        String id = id();
        assertThat(applied(push(cashier, "customer.upsert", Map.of("id", id, "name", "Till customer")))).isTrue();
        assertThat(refused(push(cashier, "customer.upsert", Map.of("clientId", id, "name", "Other")))).isTrue();
        assertThat(refused(push(cashier, "customer.delete", Map.of("id", id)))).isTrue();
        assertThat(jdbc.sql("SELECT name FROM \"Partner\" WHERE id = ? AND \"deletedAt\" IS NULL").param(id)
                .query(String.class).single()).isEqualTo("Till customer");
    }
}
