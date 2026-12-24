package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A sale the server refuses books nothing, and the answer says so ({@code safeToRetry}): the till lets go of its cart at
 * once. A table or a saved order is locked before it is settled, in a transaction that writes nothing. That lock counted
 * as something booked, so the answer to a refusal after it did not say so: the till went on waiting for a payment that was
 * never made, its cart stayed locked, and the sale sent again under its key was told "needs recovery" for good.
 */
class PosRefusedSaleIT extends PosTillCurrencyRoundingFixtures {

    Res keyed(Till t, String route, Map<String, Object> body, String key) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + t.b().token());
        h.put("Idempotency-Key", key);
        return call("POST", route, body, h);
    }

    /** Refused, nothing booked, said so; and a till that did not get the answer gets the same one when it asks again. */
    void refused(Till t, String route, Map<String, Object> body, String why) {
        List<Long> before = booked(t);
        String key = UUID.randomUUID().toString();
        Res r = keyed(t, route, body, key);
        assertThat(r.status()).as(r.raw().body()).isBetween(400, 499);
        assertThat(r.body().get("message").asString()).contains(why);
        assertThat(r.body().path("safeToRetry").asBoolean(false)).as(route + " says that nothing was booked: "
                + r.raw().body()).isTrue();
        Res again = keyed(t, route, body, key);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(r.status());
        assertThat(again.body()).isEqualTo(r.body());
        assertThat(booked(t)).as("bills and payments").isEqualTo(before);
    }

    List<Long> booked(Till t) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> List.of(
                jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"organizationId\" = ?").param(t.b().org())
                        .query(Long.class).single(),
                jdbc.sql("SELECT count(*) FROM \"Payment\" WHERE \"organizationId\" = ?").param(t.b().org())
                        .query(Long.class).single()));
    }

    void sold(Till t, String route, Map<String, Object> body) {
        Res r = keyed(t, route, body, UUID.randomUUID().toString());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }

    static List<Map<String, Object>> meals(Till t, int quantity) {
        return List.of(Map.of("productId", t.productId(), "description", "Meal", "quantity", quantity, "unitPrice",
                100000));
    }

    /** What the till sends for the bill it shows: its amount, and the version of the order it was read from. */
    static Map<String, Object> seen(Map<String, Object> payment, int version) {
        Map<String, Object> out = new LinkedHashMap<>(payment);
        out.put("expectedVersion", version);
        return out;
    }

    @Test
    @DisplayName("a table that another till changed, or has paid, is refused and the till is free again")
    void aTableAnotherTillTook() {
        Till t = till();
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        int number = 700_000 + (int) (Math.random() * 100_000);
        String table = okAs(t.b(), 201, "POST", "/pos/tables", Map.of("name", "R " + number, "number", number))
                .get("id").asString();
        String settle = "/pos/tabs/" + table + "/settle";
        int version = okAs(t.b(), 201, "POST", "/pos/tabs/" + table + "/save", Map.of("cashSessionId", t.sessionId(),
                "lines", meals(t, 1), "newRound", true)).get("version").asInt();
        Map<String, Object> dollars = paid(t, tender(t, t.usd(), 90000, 20), tender("cash", 10000));

        // a colleague adds a second meal while the payment window is open
        Res added = moneyAs(t.b(), "POST", "/pos/tabs/" + table + "/items", Map.of("lines", meals(t, 1)));
        assertThat(added.status()).as(added.raw().body()).isBetween(200, 201);
        refused(t, settle, seen(dollars, version), "The saved order changed");
        refused(t, settle, dollars, "does not match");

        int now = okAs(t.b(), 200, "GET", "/pos/tabs/" + table, null).get("version").asInt();
        Map<String, Object> both = seen(paid(t, tender("cash", 200000)), now);
        sold(t, settle, both);
        refused(t, settle, both, "No open tab to settle on this table");
        closes(t);
    }

    @Test
    @DisplayName("two tills charge one table at the same moment: the one that writes the bill is paid, the other is free")
    void twoTillsAtOneTable() {
        Till t = till();
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        int number = 800_000 + (int) (Math.random() * 100_000);
        String table = okAs(t.b(), 201, "POST", "/pos/tables", Map.of("name", "R " + number, "number", number))
                .get("id").asString();
        JsonNode tab = okAs(t.b(), 201, "POST", "/pos/tabs/" + table + "/save", Map.of("cashSessionId", t.sessionId(),
                "lines", meals(t, 1), "newRound", true));
        Map<String, Object> dollars = seen(paid(t, tender(t, t.usd(), 90000, 20), tender("cash", 10000)),
                tab.get("version").asInt());
        List<Long> before = booked(t);
        List<String> keys = List.of(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        // both have read the order as it is, and wait for the same row to write its bill
        List<CompletableFuture<Res>> both = inTenant(t.b().org(), t.b().ownerId(), () -> {
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? FOR UPDATE").param(tab.get("id").asString()).query()
                    .singleRow();
            List<CompletableFuture<Res>> sent = keys.stream().map(key -> CompletableFuture.supplyAsync(
                    () -> keyed(t, "/pos/tabs/" + table + "/settle", dollars, key))).toList();
            long until = System.nanoTime() + 20_000_000_000L;
            while (jdbc.sql("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted").query(Long.class).single() < 2) {
                assertThat(System.nanoTime()).as("both settles reach the order").isLessThan(until);
                Thread.onSpinWait();
            }
            return sent;
        });
        List<Res> answers = both.stream().map(CompletableFuture::join).toList();
        assertThat(answers).extracting(Res::status).as(answers.toString()).containsExactlyInAnyOrder(200, 400);
        int late = answers.get(0).status() == 400 ? 0 : 1;
        assertThat(answers.get(late).body().get("message").asString()).contains("already billed");
        assertThat(answers.get(late).body().path("safeToRetry").asBoolean(false)).isTrue();
        assertThat(keyed(t, "/pos/tabs/" + table + "/settle", dollars, keys.get(late)).body())
                .isEqualTo(answers.get(late).body());
        assertThat(booked(t)).as("bills and payments").isEqualTo(List.of(before.get(0) + 1, before.get(1) + 2));
        closes(t);
    }

    @Test
    @DisplayName("a saved order that was changed, paid or cancelled elsewhere is refused and the till is free again")
    void aSavedOrderAnotherTillTook() {
        Till t = till();
        JsonNode order = order(t);
        String settle = "/pos/orders/" + order.get("id").asString() + "/settle";
        Map<String, Object> dollars = paid(t, tender(t, t.usd(), 90000, 20), tender("cash", 10000));
        refused(t, settle, seen(dollars, order.get("version").asInt() + 1), "The saved order changed");
        sold(t, settle, dollars);
        refused(t, settle, dollars, "already billed");

        // the till sold the same cart once more, naming the order it stands for
        Map<String, Object> cart = sale(t, List.of(tender("cash", 100000)), null);
        cart.put("replacesOrderId", order.get("id").asString());
        refused(t, "/pos/checkout", cart, "already billed as");

        String gone = order(t).get("id").asString();
        Res cancelled = moneyAs(t.b(), "POST", "/pos/orders/" + gone + "/cancel", Map.of("reason", "The guest left"));
        assertThat(cancelled.status()).as(cancelled.raw().body()).isBetween(200, 201);
        refused(t, "/pos/orders/" + gone + "/settle", dollars, "Order is cancelled");
        closes(t);
    }

    @Test
    @DisplayName("a customer who may not buy on account is refused and the till is free again")
    void aCustomerWithoutCredit() {
        Till t = till();
        Map<String, Object> onAccount = new LinkedHashMap<>(Map.of("cashSessionId", t.sessionId(), "settleMode",
                "credit", "partnerId", t.customerId()));
        refused(t, "/pos/orders/" + order(t).get("id").asString() + "/settle", onAccount, "no credit limit");
        Map<String, Object> cart = sale(t, List.of(), null);
        cart.remove("tenders");
        cart.put("settleMode", "credit");
        refused(t, "/pos/checkout", cart, "no credit limit");
    }

    private JsonNode order(Till t) {
        return okAs(t.b(), 201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", t.sessionId(), "lines", meals(t, 1)));
    }
}
