package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import tools.jackson.databind.JsonNode;

/**
 * A retail till with price lists (ADR-S113), for the suites about them. The lists are called "Shelf", "Government" and
 * "Staff" on purpose: nothing in the program knows a list by its name.
 */
abstract class PosPriceListSupport extends ApiTestSupport {

    static final String NOT_HERE = "This price list cannot be used at this till. Choose another price list.";
    static final String[] SELLS = {"cash_session:read", "pos:access", "pos:checkout", "pos:read"};
    static final String[] APPROVES = {"cash_session:read", "pos:access", "pos:checkout", "pos:read", "pos:override",
            "pos:price_override", "pos:discount", "pos:void"};

    /** Somebody who works at the till. */
    record Who(String id, String token) {}

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    final List<String> registers = new ArrayList<>();
    final List<String> lists = new ArrayList<>();
    String previousMode;
    boolean previousDrawer;
    String previousDefault;
    /** The shift the sales are made in, by everybody of the test. */
    String till;
    /** 10,000 in the catalogue. */
    String good;
    /** 5,000 in the catalogue; on the default list and on no other. */
    String spare;
    /** The default list: 9,900 and 4,900. */
    String shelf;
    /** Offered: 8,000, and 7,500 from 10 pieces. */
    String government;
    /** Offered: 10 % off the contract price. */
    String staff;
    /** Not offered, the list of a customer category: 7,000. */
    String contract;
    /** Offered, but over since 2020. */
    String expired;
    /** A customer of the category with the contract list. */
    String builder;

    @BeforeAll
    void fixtures() {
        JsonNode settings = ok(200, "GET", "/pos/settings", null);
        previousMode = settings.path("posMode").asString("cafe");
        previousDrawer = settings.path("sharedDrawer").asBoolean(false);
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail", "sharedDrawer", true));
        for (JsonNode l : ok(200, "GET", "/sales/pricelists", null)) {
            if (l.path("isDefault").asBoolean(false) && l.path("branchId").asString("").isEmpty()) {
                previousDefault = l.get("id").asString();
            }
        }
        good = product("Good", 10000);
        spare = product("Spare", 5000);
        shelf = list("Shelf", Map.of("isDefault", true));
        rule(shelf, Map.of("productId", good, "value", 9900));
        rule(shelf, Map.of("productId", spare, "value", 4900));
        government = list("Government", Map.of("tillSelectable", true));
        rule(government, Map.of("productId", good, "value", 8000));
        rule(government, Map.of("productId", good, "value", 7500, "minQuantity", 10));
        contract = list("Contract", Map.of());
        rule(contract, Map.of("productId", good, "value", 7000));
        staff = list("Staff", Map.of("tillSelectable", true, "basePricelistId", contract));
        rule(staff, Map.of("productId", good, "compute", "discount", "value", 10));
        expired = list("Last year", Map.of("tillSelectable", true, "validTo", "2020-12-31"));
        rule(expired, Map.of("productId", good, "value", 1000));
        builder = customerOn(contract, "Builder");
        till = openAdminShift("PL-" + sfx, registers);
    }

    @AfterAll
    void restore() {
        lists.forEach(l -> as("DELETE", "/sales/pricelists/" + l, null));
        if (previousDefault != null) {
            ok(200, "PUT", "/sales/pricelists/" + previousDefault, Map.of("isDefault", true));
        }
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", previousMode, "sharedDrawer", previousDrawer,
                "capabilities", Map.of()));
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    String product(String name, int price) {
        return product(name, price, "2000", Map.of());
    }

    String product(String name, int price, String cost, Map<String, Object> more) {
        Map<String, Object> body = new LinkedHashMap<>(more);
        body.putAll(Map.of("code", "PL-" + UUID.randomUUID().toString().substring(0, 8), "name", name + " " + sfx,
                "productType", "service", "salesPrice", price, "costPrice", new BigDecimal(cost)));
        return ok(201, "POST", "/products", body).get("id").asString();
    }

    String customer(String name) {
        return ok(201, "POST", "/partners", Map.of("name", name + " " + sfx, "isCustomer", true)).get("id").asString();
    }

    /** A customer in a new category that has this list. */
    String customerOn(String list, String name) {
        String category = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PartnerCategory\" (id, \"organizationId\", name, \"updatedAt\")"
                + " VALUES (?, ?, ?, now())").params(category, demoOrg, name + "s " + sfx).update();
        ok(200, "POST", "/sales/pricelists/" + list + "/assign", Map.of("partnerCategoryIds", List.of(category)));
        String id = customer(name);
        jdbc.sql("UPDATE \"Partner\" SET \"categoryId\" = ? WHERE id = ?").params(category, id).update();
        return id;
    }

    String list(String name, Map<String, Object> more) {
        Map<String, Object> body = new LinkedHashMap<>(more);
        body.put("code", "PL-" + UUID.randomUUID().toString().substring(0, 8));
        body.put("name", name + " " + sfx);
        String id = ok(201, "POST", "/sales/pricelists", body).get("id").asString();
        lists.add(id);
        return id;
    }

    /** A fixed price for one product, unless {@code more} says otherwise. */
    void rule(String list, Map<String, Object> more) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("scope", "product", "compute", "fixed"));
        body.putAll(more);
        ok(201, "POST", "/sales/pricelists/" + list + "/items", body);
    }

    static Map<String, Object> line(String product, int quantity) {
        return new LinkedHashMap<>(Map.of("productId", product, "description", "Item", "quantity", quantity,
                "unitPrice", 10000));
    }

    /** What is sold in the shift of this test; {@code list} and {@code customer} null = none named. */
    Map<String, Object> cart(String list, String customer, List<Map<String, Object>> lines) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", till);
        body.put("lines", lines);
        if (list != null) {
            body.put("pricelistId", list);
        }
        if (customer != null) {
            body.put("partnerId", customer);
        }
        return body;
    }

    static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>(body);
        out.put(key, value);
        return out;
    }

    static BigDecimal figure(JsonNode node, String name) {
        return new BigDecimal(node.path(name).asString("0"));
    }

    JsonNode quote(String list, String customer, Map<String, Object> line) {
        return ok(201, "POST", "/pos/orders/quote", cart(list, customer, List.of(line)));
    }

    BigDecimal price(String list, String customer, Map<String, Object> line) {
        return figure(quote(list, customer, line), "total");
    }

    JsonNode order(String list, String customer, Map<String, Object> line) {
        return ok(201, "POST", "/pos/orders", with(with(cart(list, customer, List.of(line)), "orderType", "takeaway"),
                "guestCount", 1));
    }

    /** Save the lines of an order again; {@code change} holds what else the request names (a null value included). */
    Res save(JsonNode order, Map<String, Object> line, Map<String, Object> change) {
        Map<String, Object> body = new LinkedHashMap<>(change);
        body.put("lines", List.of(line));
        String id = order.get("id").asString();
        body.put("expectedVersion", ok(200, "GET", "/pos/orders/" + id, null).get("version").asInt());
        return as("PUT", "/pos/orders/" + id + "/items", body);
    }

    static Map<String, Object> listNamed(String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pricelistId", id);
        return m;
    }

    /** A new person with these rights, and with a PIN when one is given. */
    Who user(String name, String pin, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, name + "-" + role, permissions).update();
        String email = name.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";
        String id = createUser(demoOrg, email, "PriceList@12345", role);
        jdbc.sql("UPDATE \"User\" SET \"firstName\" = ?, \"lastName\" = ? WHERE id = ?").params(name, sfx, id).update();
        if (pin != null) {
            jdbc.sql("UPDATE \"User\" SET \"pinHash\" = ? WHERE id = ?").params(passwords.hash(pin), id).update();
        }
        return new Who(id, login("DEMO", email, "PriceList@12345"));
    }

    /** A call of this person with a key of its own, as every route that takes money or goods wants one. */
    Res by(Who who, String path, Object body) {
        return by(who, UUID.randomUUID().toString(), path, body);
    }

    Res by(Who who, String key, String path, Object body) {
        return call("POST", path, body, Map.of("Authorization", "Bearer " + who.token(), "Idempotency-Key", key));
    }

    static List<Map<String, Object>> cash(int amount) {
        return List.of(Map.of("method", "cash", "amount", amount));
    }

    /** One piece of the good at the counter, paid in cash. */
    Map<String, Object> sale(String list, String customer, int amount) {
        return with(with(cart(list, customer, List.of(line(good, 1))), "tenders", cash(amount)), "expectedTotal",
                amount);
    }

    /** The payment of a saved sale. */
    Map<String, Object> pay(int amount) {
        return Map.of("cashSessionId", till, "expectedTotal", amount, "tenders", cash(amount));
    }

    static Map<String, Object> approvedBy(Map<String, Object> body, Who who, String pin) {
        return with(with(body, "overrideById", who.id()), "overridePin", pin);
    }

    static Map<String, Object> typed(Map<String, Object> line, int price) {
        return with(with(line, "overridePrice", price), "priceOverrideReason", "Agreed");
    }

    /** A sale this person puts aside. */
    JsonNode parked(Who who, String list, String customer, Map<String, Object> line) {
        return done(by(who, "/pos/orders", with(with(cart(list, customer, List.of(line)), "orderType", "takeaway"),
                "guestCount", 1)));
    }

    /** A free table. */
    String table() {
        int n = 800_000 + (int) (Math.random() * 90_000);
        return ok(201, "POST", "/pos/tables", Map.of("name", "List " + n, "number", n)).get("id").asString();
    }

    /** An open table with this line, on a list when one is named; the order as it is saved. */
    JsonNode tab(String list, Map<String, Object> line) {
        JsonNode tab = ok(201, "POST", "/pos/tabs/" + table() + "/save", Map.of("cashSessionId", till, "lines",
                List.of(line(good, 2)), "newRound", true));
        return done(save(tab, line, listNamed(list)));
    }

    /** The route that keeps an approval with a sale. */
    static String approvalOf(JsonNode order) {
        return "/pos/orders/" + order.get("id").asString() + "/approval";
    }

    static String settle(JsonNode order) {
        return "/pos/orders/" + order.get("id").asString() + "/settle";
    }

    /** The same for the admin. */
    Res keyed(String path, Object body) {
        return sendKeyed(UUID.randomUUID().toString(), "POST", path, body);
    }

    static JsonNode done(Res r) {
        assertThat(r.status()).as(r.raw().body()).isLessThan(300);
        return r.body();
    }

    static void refused(Res r, int status, String message) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.raw().body()).contains(message);
    }

    /** Pay for one line in cash; the id of the invoice. */
    String sell(String list, String customer, Map<String, Object> line, int amount) {
        Map<String, Object> body = with(cart(list, customer, List.of(line)), "tenders",
                List.of(Map.of("method", "cash", "amount", amount)));
        return done(keyed("/pos/checkout", with(body, "expectedTotal", amount))).get("invoiceId").asString();
    }

    /** The shift of one more till, one that belongs to this branch. */
    String shiftIn(String branch) {
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "PLB-" + UUID.randomUUID().toString()
                .substring(0, 8), "name", "Branch till", "branchId", branch)).get("id").asString();
        registers.add(register);
        return done(keyed("/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0))).get("id")
                .asString();
    }

    /** A till that can sell without a connection. */
    JsonNode device(String platform) {
        return ok(201, "POST", "/sync/devices/register", Map.of("name", "List till " + UUID.randomUUID(), "platform",
                platform));
    }

    /** Sends a sale that this person made at {@code device} while it had no connection; the id of its invoice. */
    String sentLater(JsonNode device, Who who, Map<String, Object> sale) {
        String provisional = "PL-" + UUID.randomUUID().toString().substring(0, 12);
        Map<String, Object> payload = new LinkedHashMap<>(sale);
        payload.putAll(Map.of("clientId", "sale-" + UUID.randomUUID(), "provisionalNumber", provisional));
        Map<String, Object> op = Map.of("opId", payload.get("clientId"), "deviceSeq", 1, "type", "sale.checkout",
                "actorUserId", who.id(), "occurredAt", java.time.Instant.now().minusSeconds(300).toString(), "payload",
                payload);
        Res r = call("POST", "/sync/push", Map.of("deviceId", device.get("id").asString(), "ops", List.of(op)),
                Map.of("X-Device-Token", device.get("deviceToken").asString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        assertThat(r.body().get("results").get(0).get("status").asString()).as(r.raw().body()).isEqualTo("applied");
        return jdbc.sql("SELECT id FROM \"Invoice\" WHERE \"organizationId\" = ? AND \"provisionalNumber\" = ?")
                .params(demoOrg, provisional).query(String.class).single();
    }

    String listOfInvoice(String invoiceId) {
        return jdbc.sql("SELECT \"pricelistId\" FROM \"Invoice\" WHERE id = ?").param(invoiceId).query(String.class)
                .optional().orElse(null);
    }
}
