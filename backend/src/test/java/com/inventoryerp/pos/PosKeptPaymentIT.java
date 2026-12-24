package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.KeptPayment;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 rule 12 at the web till: a payment that got no answer waits on the device and is sent again over the same
 * route ({@link KeptPayment}). The change is given and the customer has gone, so it is booked at what the till showed,
 * whatever has changed since. The same request from a cashier who still has the customer at the till is refused.
 */
class PosKeptPaymentIT extends PosTillCurrencyRoundingFixtures {

    /** The device's second attempt at {@code body}, which it recorded at {@code soldAt}. */
    Res again(Till t, String route, Map<String, Object> body, Instant soldAt) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + t.b().token());
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        h.put(KeptPayment.RECORDED_AT_HEADER, soldAt.toString());
        return call("POST", route, body, h);
    }

    JsonNode booked(Till t, String route, Map<String, Object> body, Instant soldAt) {
        Map<String, Object> sent = new LinkedHashMap<>(body);
        sent.put("occurredAt", soldAt.toString());
        Res r = again(t, route, sent, soldAt);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    void refusedNow(Till t, String route, Map<String, Object> body, int status, String why) {
        Res r = moneyAs(t.b(), "POST", route, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").asString()).contains(why);
        assertThat(r.body().get("safeToRetry").asBoolean()).as("nothing of it was kept").isTrue();
    }

    /** The rate a payment was booked at, and whether it is listed for review. */
    void at(Till t, JsonNode sale, String rate, boolean listed) {
        String id = paymentIn(t, sale, t.usd());
        Map<String, Object> p = payment(t, id);
        assertThat(dec(p.get("tenderRate"))).isEqualByComparingTo(rate);
        assertThat(Boolean.TRUE.equals(p.get("tenderRateReview"))).as("listed for review").isEqualTo(listed);
        balanced(journal(t, id));
        List<String> rows = new ArrayList<>();
        oldRates(t).forEach(o -> rows.add(o.get("paymentId").asString()));
        assertThat(rows.contains(id)).as("on the report").isEqualTo(listed);
    }

    /** The payments the report lists as taken at a rate that was no longer in force. */
    JsonNode oldRates(Till t) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        return okAs(t.b(), 200, "GET", "/pos/reports/currency-takings?fromDate=" + today.minusDays(1) + "&toDate="
                + today.plusDays(1), null).get("oldRates");
    }

    @Test
    @DisplayName("the rate changed while the till had no connection: the sale is booked at the rate of its till, once")
    void theRateOfTheTillHolds() {
        Till t = till();
        Map<String, Object> body = sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        Instant soldAt = Instant.now();
        tillRate(t.b(), t.usd(), "4700", "4800");
        refusedNow(t, "/pos/checkout", body, 409, "rate has changed");

        // sold before the change: it was the rate in force then, so there is nothing to look at
        JsonNode before = booked(t, "/pos/checkout", body, soldAt);
        at(t, before, "4500", false);
        // sold after it by a till that did not know: booked as well, and listed for the manager
        JsonNode after = booked(t, "/pos/checkout", body, Instant.now());
        at(t, after, "4500", true);
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("40");
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("change that was given is given: the drawers may hold less by now, the currency may be off")
    void whatTheTillGaveIsGiven() {
        Till t = till();
        // 200,000 for 100,000: 21 dollars and 3,400 back, and no dollars in the drawer
        Map<String, Object> dollars = sale(t, List.of(tender(t, null, 100000, 200000)),
                List.of(leg(t, t.usd(), 21), leg(t, t.base(), 3400)));
        refusedNow(t, "/pos/checkout", dollars, 400, "drawer holds only 0");
        booked(t, "/pos/checkout", dollars, Instant.now());
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("-21");
        // 100 dollars for 100,000: 350,000 back, more than the drawer has
        Map<String, Object> own = sale(t, List.of(tender(t, t.usd(), 100000, 100)), null);
        refusedNow(t, "/pos/checkout", own, 400, "does not hold enough");
        at(t, booked(t, "/pos/checkout", own, Instant.now()), "4500", false);
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("79");

        Map<String, Object> off = sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        okAs(t.b(), 200, "PUT", "/pos/till-currencies/" + t.usd(), Map.of("isActive", false));
        refusedNow(t, "/pos/checkout", off, 400, "is not one of the company's till currencies");
        booked(t, "/pos/checkout", off, Instant.now());
        assertThat(held(t, t.usdDrawer())[0]).isEqualByComparingTo("99");
        reconciles(t);
    }

    @Test
    @DisplayName("a saved order, a split bill and a credit bill keep the rate of the till in the same way")
    void everyRouteOfTheTill() {
        Till t = till();
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
        List<Map<String, Object>> meal = List.of(Map.of("productId", t.productId(), "description", "Meal", "quantity",
                1, "unitPrice", 100000));
        String order = okAs(t.b(), 201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", t.sessionId(), "lines", meal)).get("id").asString();
        List<String> tables = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            int number = 800_000 + (int) (Math.random() * 100_000);
            String table = okAs(t.b(), 201, "POST", "/pos/tables", Map.of("name", "K " + number, "number", number))
                    .get("id").asString();
            okAs(t.b(), 201, "POST", "/pos/tabs/" + table + "/save", Map.of("cashSessionId", t.sessionId(), "lines",
                    meal, "newRound", true));
            tables.add(table);
        }
        JsonNode parts = okAs(t.b(), 201, "POST", "/pos/tabs/" + tables.get(1) + "/split/equal", Map.of("count", 2))
                .get("bills");
        okAs(t.b(), 200, "PUT", "/credit-control/customers/" + t.customerId() + "/policy",
                Map.of("creditLimit", 1000000, "reason", "Buys on account"));
        Map<String, Object> credit = sale(t, List.of(), null);
        credit.remove("tenders");
        credit.put("settleMode", "credit");
        Res sold = moneyAs(t.b(), "POST", "/pos/checkout", credit);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);

        Map<String, Object> whole = paid(t, tender(t, t.usd(), 90000, 20), tender("cash", 10000));
        Map<String, Object> half = paid(t, tender(t, t.usd(), 45000, 10), tender("cash", 5000));
        Instant soldAt = Instant.now();
        tillRate(t.b(), t.usd(), "4700", "4800");
        Map<String, Map<String, Object>> routes = new LinkedHashMap<>();
        routes.put("/pos/orders/" + order + "/settle", whole);
        routes.put("/pos/tabs/" + tables.get(0) + "/settle", whole);
        routes.put("/pos/split-bills/" + parts.get(0).get("id").asString() + "/settle", half);
        routes.put("/pos/split-bills/" + parts.get(1).get("id").asString() + "/settle", half);
        routes.put("/pos/invoices/" + sold.body().get("invoiceId").asString() + "/payments", whole);
        routes.forEach((route, body) -> {
            refusedNow(t, route, body, 409, "rate has changed");
            booked(t, route, body, soldAt);
        });
        assertThat(held(t, t.usdDrawer())[0]).as("20 + 20 + 10 + 10 + 20").isEqualByComparingTo("80");
        assertThat(held(t, t.usdDrawer())[1]).as("all at 4,500").isEqualByComparingTo("360000");
        assertThat(oldRates(t)).isEmpty();
        everythingTies(t);
        closes(t);
    }

    @Test
    @DisplayName("a till whose clock is behind takes the rate in force now; it was refused after its bill was written")
    void aClockThatIsBehind() {
        Till t = till();
        Map<String, Object> body = sale(t, List.of(tender(t, t.usd(), 90000, 20), tender("cash", 10000)), null);
        Instant slow = Instant.now().minusSeconds(3600);
        body.put("occurredAt", slow.toString());
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        at(t, r.body(), "4500", false);
        at(t, booked(t, "/pos/checkout", body, slow), "4500", false); // its answer was lost
        BigDecimal open = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT coalesce("
                + "sum(\"amountResidual\"), 0) FROM \"Invoice\" WHERE \"organizationId\" = ?").param(t.b().org())
                .query(BigDecimal.class).single());
        assertThat(open).as("no bill is left open").isEqualByComparingTo("0");
        everythingTies(t);
    }

    Map<String, Object> paid(Till t, Map<String, Object> dollars, Map<String, Object> own) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", t.sessionId());
        body.put("tenders", List.of(dollars, own));
        return body;
    }
}
