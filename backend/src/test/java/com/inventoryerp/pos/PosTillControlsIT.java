package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** What a shop can ask a manager for at its tills, and what becomes of a sale the server refused. */
class PosTillControlsIT extends PosTillCurrencyFixtures {

    record Phone(String id, String token) {}

    int seq;

    Phone phone(Till t) {
        JsonNode d = okAs(t.b(), 201, "POST", "/sync/devices/register", Map.of("name", "Till " + sfx(), "platform", "web"));
        return new Phone(d.get("id").asString(), d.get("deviceToken").asString());
    }

    Map<String, Object> op(Till t, String type, Map<String, Object> payload) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("opId", "op-" + UUID.randomUUID());
        op.put("deviceSeq", ++seq);
        op.put("type", type);
        op.put("actorUserId", t.b().ownerId());
        op.put("occurredAt", Instant.now().toString());
        op.put("payload", payload);
        return op;
    }

    JsonNode push(Phone phone, Map<String, Object> op) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", phone.id(), "ops", List.of(op)),
                Map.of("X-Device-Token", phone.token()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    Till shop() {
        Till t = till();
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
        return t;
    }

    void retail(Till t, String key, Object value) {
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("retail", Map.of(key, value)));
    }

    /** Another person of the same company, with the owner's role and a PIN; signed in. */
    Books colleague(Till t, String pin) {
        String role = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT r.id FROM \"Role\" r JOIN"
                + " \"_UserRoles\" ur ON ur.\"A\" = r.id WHERE ur.\"B\" = ? LIMIT 1").param(t.b().ownerId())
                .query(String.class).single());
        String email = "col-" + sfx() + "@" + t.b().code() + ".test";
        String id = createUser(t.b().org(), email, "Mgr@12345", role);
        Books b = new Books(t.b().org(), t.b().code(), login(t.b().code(), email, "Mgr@12345"), id);
        okAs(b, 201, "POST", "/pos/override/pin", Map.of("pin", pin));
        return b;
    }

    void closeShift(Till t) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("sessionId", t.sessionId(), "closingCounted", 0,
                "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 0), Map.of("currency", t.ugx(),
                        "counted", 0))));
        Res r = moneyAs(t.b(), "POST", "/cash-sessions/close", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }

    long audits(Till t, String like) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE"
                + " \"organizationId\" = ? AND \"newValues\"::text LIKE ?").params(t.b().org(), "%" + like + "%")
                .query(Long.class).single());
    }

    String message(Res r) {
        return r.body().get("message").asString();
    }

    @Test
    @DisplayName("an offline sale whose shift was closed is booked once, into the open shift a supervisor chooses")
    void refusedSaleGoesIntoAnOpenShift() {
        Till t = till();
        Phone phone = phone(t);
        Map<String, Object> body = sale(t, List.of(tender("cash", 100000)), null);
        body.put("clientId", "sale-" + UUID.randomUUID());
        body.put("provisionalNumber", "P-" + sfx());
        Map<String, Object> op = op(t, "sale.checkout", body);
        closeShift(t);
        JsonNode refused = push(phone, op);
        assertThat(refused.get("status").asString()).as(refused.toString()).isEqualTo("failed");
        assertThat(refused.get("error").asString()).contains("original register session is not open");
        String letter = okAs(t.b(), 200, "GET", "/sync/dead-letters?status=open", null).get(0).get("id").asString();
        String path = "/sync/dead-letters/" + letter + "/book-into-shift";
        assertThat(as(t.b(), "POST", path, Map.of("note", "Rung up before the close", "cashSessionId", t.sessionId()))
                .status()).as("its own shift is closed").isEqualTo(400);

        // the next shift belongs to another person
        Books next = colleague(t, "7294");
        Res opened = moneyAs(next, "POST", "/cash-sessions/open", Map.of("cashRegisterId", t.registerId(), "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        String shift = opened.body().get("id").asString();
        assertThat(as(t.b(), "POST", path, Map.of("note", " ", "cashSessionId", shift)).status()).isEqualTo(400);
        JsonNode booked = okAs(t.b(), 201, "POST", path, Map.of("note", "The money is in this drawer", "cashSessionId", shift));
        assertThat(booked.get("status").asString()).as(booked.toString()).isEqualTo("retried");

        // the till sends it once more: the same sale, not a second one
        JsonNode again = push(phone, op);
        assertThat(again.get("status").asString()).as(again.toString()).isEqualTo("replayed");
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"CashMovement\" WHERE"
                + " \"cashSessionId\" = ? AND amount = 100000").param(shift).query(Long.class).single())).isEqualTo(1);
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE"
                + " \"organizationId\" = ?").param(t.b().org()).query(Long.class).single())).isEqualTo(1);
        assertThat(audits(t, "book_into_shift")).isEqualTo(1);
        assertThat(as(t.b(), "POST", path, Map.of("note", "Twice", "cashSessionId", shift)).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("what an earlier shift left behind does not hold up the next one; its own refused sale does")
    void onlyTheShiftsOwnRefusalsHoldItUp() {
        Till t = till();
        Phone phone = phone(t);
        Map<String, Object> body = sale(t, List.of(tender("cash", 100000)), null);
        body.put("clientId", "sale-" + UUID.randomUUID());
        Map<String, Object> op = op(t, "sale.checkout", body);
        closeShift(t);
        push(phone, op);

        JsonNode opened = push(phone, op(t, "cash_session.open", Map.of("clientId", "s-" + sfx(), "cashRegisterId",
                t.registerId(), "openingFloat", 0)));
        assertThat(opened.get("status").asString()).as(opened.toString()).isEqualTo("applied");
        String shift = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"CashSession\" WHERE"
                + " \"cashRegisterId\" = ? AND status::text = 'open'").param(t.registerId()).query(String.class).single());
        JsonNode closed = push(phone, op(t, "cash_session.close", Map.of("sessionId", shift, "closingCounted", 0)));
        assertThat(closed.get("status").asString()).as(closed.toString()).isEqualTo("applied");
    }

    @Test
    @DisplayName("a refused sale is given up with a manager's PIN and a reason, and the record says what it was")
    void refusedSaleIsGivenUpOnRecord() {
        Till t = till();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("operationKey", "key-" + sfx(), "reason", "Paid by card instead",
                "managerId", t.b().ownerId(), "pin", "9999", "amount", 2500, "label", "Beer", "sale",
                Map.of("lines", List.of(Map.of("description", "Beer", "quantity", 1)), "overridePin", "4711")));
        assertThat(as(t.b(), "POST", "/pos/override/discard-refused-sale", body).status()).as("wrong PIN").isEqualTo(401);
        assertThat(audits(t, "Paid by card instead")).isZero();
        body.put("pin", PIN);
        body.put("reason", "  ");
        assertThat(as(t.b(), "POST", "/pos/override/discard-refused-sale", body).status()).as("no reason").isEqualTo(400);
        body.put("reason", "Paid by card instead");
        Res ok = as(t.b(), "POST", "/pos/override/discard-refused-sale", body);
        assertThat(ok.status()).as(ok.raw().body()).isBetween(200, 201);
        assertThat(audits(t, "Paid by card instead")).isEqualTo(1);
        String kept = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"oldValues\"::text FROM \"AuditLog\""
                + " WHERE \"organizationId\" = ? AND \"newValues\"::text LIKE '%Paid by card instead%'").param(t.b().org())
                .query(String.class).single());
        assertThat(kept).contains("2500").contains("Beer").doesNotContain("4711");
    }

    @Test
    @DisplayName("with the switch on, items leave a sale and a sale is given up only with a manager's PIN")
    void removalsNeedAManager() {
        Till t = shop();
        String order = order(t, 3);
        assertThat(save(t, order, 2, null).status()).as("the switch is off").isLessThan(300);

        retail(t, "removalsRequireApproval", true);
        assertThat(save(t, order, 5, null).status()).as("more is not asked about").isLessThan(300);
        Res less = save(t, order, 4, null);
        assertThat(less.status()).as(less.raw().body()).isEqualTo(403);
        assertThat(message(less)).contains("manager approval");
        assertThat(save(t, order, 4, "9999").status()).as("wrong PIN").isEqualTo(401);
        Res agreed = save(t, order, 4, PIN);
        assertThat(agreed.status()).as(agreed.raw().body()).isLessThan(300);
        assertThat(audits(t, "items_removed")).isEqualTo(1);

        Res refused = moneyAs(t.b(), "POST", "/pos/orders/" + order + "/cancel", Map.of("reason", "Customer left"));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        assertThat(message(refused)).contains("manager approval");
        Res given = moneyAs(t.b(), "POST", "/pos/orders/" + order + "/cancel", Map.of("reason", "Customer left", "overrideById",
                t.b().ownerId(), "overridePin", PIN));
        assertThat(given.status()).as(given.raw().body()).isLessThan(300);
    }

    String order(Till t, int quantity) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                t.sessionId(), "lines", lines(t, quantity)));
        return okAs(t.b(), 201, "POST", "/pos/orders", body).get("id").asString();
    }

    List<Map<String, Object>> lines(Till t, int quantity) {
        return List.of(Map.of("productId", t.productId(), "description", "Meal", "quantity", quantity, "unitPrice", 100000));
    }

    Res save(Till t, String order, int quantity, String pin) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("lines", lines(t, quantity), "expectedVersion",
                okAs(t.b(), 200, "GET", "/pos/orders/" + order, null).get("version").asInt()));
        if (pin != null) {
            body.put("removalApprovedById", t.b().ownerId());
            body.put("removalPin", pin);
        }
        return as(t.b(), "PUT", "/pos/orders/" + order + "/items", body);
    }

    @Test
    @DisplayName("with the switch on, only a registered till takes a payment; it is not switched on without one")
    void onlyRegisteredTillsSell() {
        Till t = shop();
        assertThat(as(t.b(), "PATCH", "/pos/settings", Map.of("retail", Map.of("registeredTillsOnly", true))).status())
                .as("no till is registered yet").isEqualTo(400);
        Phone phone = phone(t);
        retail(t, "registeredTillsOnly", true);

        assertThat(refused(t, 403, List.of(tender("cash", 100000)), null)).contains("not a registered till");
        assertThat(sold(t, "not-a-token").status()).isEqualTo(403);
        Res known = sold(t, phone.token());
        assertThat(known.status()).as(known.raw().body()).isEqualTo(200);
        Map<String, Object> body = sale(t, List.of(tender("cash", 100000)), null);
        body.put("clientId", "sale-" + UUID.randomUUID());
        assertThat(push(phone, op(t, "sale.checkout", body)).get("status").asString()).isEqualTo("applied");
    }

    Res sold(Till t, String deviceToken) {
        return call("POST", "/pos/checkout", sale(t, List.of(tender("cash", 100000)), null), Map.of("Authorization",
                "Bearer " + t.b().token(), "Idempotency-Key", UUID.randomUUID().toString(), "X-Device-Token", deviceToken));
    }

    @Test
    @DisplayName("with the pair on, whoever takes goods back does not approve that refund; a colleague does")
    void ownRefundNeedsAnotherPerson() {
        Till t = till();
        JsonNode first = checkout(t, List.of(tender("cash", 100000)), null);
        JsonNode second = checkout(t, List.of(tender("cash", 100000)), null);
        JsonNode third = checkout(t, List.of(tender("cash", 100000)), null);
        Books colleague = colleague(t, "7294");
        assertThat(back(t, first, t.b().ownerId(), PIN).status()).as("the pair is off").isEqualTo(200);

        okAs(t.b(), 200, "PUT", "/approval-controls/sod-rules/" + SegregationOfDutiesService.POS_REFUND_APPROVAL,
                Map.of("isActive", true));
        Res own = back(t, second, t.b().ownerId(), PIN);
        assertThat(own.status()).as(own.raw().body()).isEqualTo(403);
        assertThat(message(own)).contains("Another person must approve this refund");
        Res other = back(t, third, colleague.ownerId(), "7294");
        assertThat(other.status()).as(other.raw().body()).isEqualTo(200);
    }

    Res back(Till t, JsonNode sale, String approver, String pin) {
        return moneyAs(t.b(), "POST", "/pos/invoices/" + sale.get("invoiceId").asString() + "/refund", Map.of("reason",
                "Wrong bottle", "overrideById", approver, "overridePin", pin, "cashSessionId", t.sessionId(),
                "stockDisposition", "no_return"));
    }

    @Test
    @DisplayName("a PIN that is easy to guess is refused when it is set")
    void easyPins() {
        Till t = till();
        for (String easy : List.of("1234", "0000", "8765")) {
            Res r = as(t.b(), "POST", "/pos/override/pin", Map.of("pin", easy));
            assertThat(r.status()).as(easy).isEqualTo(400);
            assertThat(message(r)).contains("too easy to guess");
        }
    }

    @Test
    @DisplayName("the list of cash accounts marks the drawer a till keeps in another currency as a drawer")
    void drawersOfOtherCurrenciesAreMarked() {
        Till t = till();
        JsonNode found = null;
        for (JsonNode a : accounts(okAs(t.b(), 200, "GET", "/accounts/cash-flow", null))) {
            if (t.usdDrawer().equals(a.path("id").asString(""))) {
                found = a;
            }
        }
        assertThat(found).as("the drawer is listed").isNotNull();
        assertThat(found.get("restrictions").toString()).contains("drawer");
    }

    private static Iterable<JsonNode> accounts(JsonNode answer) {
        return answer.isArray() ? answer : answer.get("accounts");
    }
}
