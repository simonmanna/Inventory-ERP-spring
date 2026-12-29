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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S113 (docs/spec/pos-retail.md "Price lists"), the prices: what lists a till offers, a sale on the list its
 * cashier chose, a sale put aside and called back, and the list on the invoice. The lists are called "Shelf",
 * "Government" and "Staff" on purpose: nothing in the program knows a list by its name.
 */
class PosPriceListIT extends ApiTestSupport {

    static final String NOT_HERE = "This price list cannot be used at this till. Choose another price list.";

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    final List<String> registers = new ArrayList<>();
    final List<String> lists = new ArrayList<>();
    String previousMode;
    String previousDefault;
    /** The shift the sales are made in. */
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
        previousMode = ok(200, "GET", "/pos/settings", null).path("posMode").asString("cafe");
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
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
        String category = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PartnerCategory\" (id, \"organizationId\", name, \"updatedAt\")"
                + " VALUES (?, ?, ?, now())").params(category, demoOrg, "Builders " + sfx).update();
        ok(200, "POST", "/sales/pricelists/" + contract + "/assign", Map.of("partnerCategoryIds", List.of(category)));
        builder = customer("Builder");
        jdbc.sql("UPDATE \"Partner\" SET \"categoryId\" = ? WHERE id = ?").params(category, builder).update();
        till = openAdminShift("PL-" + sfx, registers);
    }

    @AfterAll
    void restore() {
        lists.forEach(l -> as("DELETE", "/sales/pricelists/" + l, null));
        if (previousDefault != null) {
            ok(200, "PUT", "/sales/pricelists/" + previousDefault, Map.of("isDefault", true));
        }
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", previousMode, "capabilities", Map.of()));
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    String product(String name, int price) {
        return ok(201, "POST", "/products", Map.of("code", "PL-" + UUID.randomUUID().toString().substring(0, 8),
                "name", name + " " + sfx, "productType", "service", "salesPrice", price, "costPrice", 2000)).get("id")
                .asString();
    }

    String customer(String name) {
        return ok(201, "POST", "/partners", Map.of("name", name + " " + sfx, "isCustomer", true)).get("id").asString();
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

    /** An admin call with a key of its own, as every route that takes money or goods wants one. */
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

    String listOfInvoice(String invoiceId) {
        return jdbc.sql("SELECT \"pricelistId\" FROM \"Invoice\" WHERE id = ?").param(invoiceId).query(String.class)
                .optional().orElse(null);
    }

    // ------------------------------------------------------------------------------------------------ what is offered

    @Test
    @DisplayName("a till offers the default list and the ticked ones, not one that is over, in other money or of"
            + " another branch")
    void offeredLists() {
        String branch = ok(201, "POST", "/branches", Map.of("code", "PLB-" + sfx, "name", "Branch " + sfx)).get("id")
                .asString();
        String elsewhere = list("Branch", Map.of("tillSelectable", true, "branchId", branch));
        String own = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(demoOrg)
                .query(String.class).single();
        String foreign = list("Foreign money", Map.of("tillSelectable", true, "currencyCode",
                "USD".equals(own) ? "EUR" : "USD"));
        String made = product("Made", 6000);
        rule(government, Map.of("productId", made, "compute", "cost_plus", "value", 50));

        JsonNode offered = ok(200, "GET", "/pos/catalog/price-lists?cashSessionId=" + till, null);
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        offered.forEach(l -> byId.put(l.get("id").asString(), l));
        assertThat(byId).containsOnlyKeys(shelf, government, staff, contract);
        assertThat(offered.get(0).get("id").asString()).as("the default one first").isEqualTo(shelf);
        assertThat(byId.get(shelf).get("isDefault").asBoolean()).isTrue();
        for (String l : List.of(shelf, government, staff)) {
            assertThat(byId.get(l).get("offered").asBoolean()).isTrue();
        }
        assertThat(byId.get(contract).get("offered").asBoolean()).as("only what Staff takes its percentage from")
                .isFalse();
        assertThat(byId.get(government).get("name").asString()).isEqualTo("Government " + sfx);
        assertThat(byId.get(government).get("items").size()).isEqualTo(3);
        for (JsonNode i : byId.get(government).get("items")) {
            boolean fromCost = "cost_plus".equals(i.get("compute").asString());
            assertThat(i.get("value").isNull()).as("what an item costs is not told to a till").isEqualTo(fromCost);
        }
        assertThat(price(government, null, line(made, 1))).as("cost 2,000 and half of it").isEqualByComparingTo("3000");

        // a till of that branch may use the branch's list
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "PLB-" + sfx, "name", "Branch till",
                "branchId", branch)).get("id").asString();
        registers.add(register);
        String shift = done(keyed("/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0)))
                .get("id").asString();
        List<String> there = new ArrayList<>();
        ok(200, "GET", "/pos/catalog/price-lists?cashSessionId=" + shift, null)
                .forEach(l -> there.add(l.get("id").asString()));
        assertThat(there).contains(elsewhere, shelf, government).doesNotContain(foreign, expired);
        refused(as("POST", "/pos/orders/quote", cart(elsewhere, null, List.of(line(good, 1)))), 400, NOT_HERE);
        refused(as("POST", "/pos/orders/quote", cart(foreign, null, List.of(line(good, 1)))), 400, NOT_HERE);
    }

    @Test
    @DisplayName("the list a customer's sales have by themselves: the customer's own, the category's, else the default")
    void listOfACustomer() {
        String own = customer("Own list");
        ok(200, "POST", "/sales/pricelists/" + staff + "/assign", Map.of("partnerIds", List.of(own)));
        for (Map.Entry<String, String> e : Map.of(own, staff, builder, contract, customer("Passer-by"), shelf)
                .entrySet()) {
            JsonNode l = ok(200, "GET", "/pos/customers/" + e.getKey() + "/price-list", null);
            assertThat(l.get("id").asString()).isEqualTo(e.getValue());
            assertThat(l.get("name").asString()).endsWith(sfx);
        }
    }

    // ------------------------------------------------------------------------------------------------ prices

    @Test
    @DisplayName("without a choice a sale is priced as always; a chosen list brings its prices and quantity prices, and"
            + " what is not on it comes from the default list")
    void chosenListPrices() {
        JsonNode plain = quote(null, null, line(good, 1));
        assertThat(figure(plain, "total")).isEqualByComparingTo("9900");
        assertThat(plain.get("priceList").get("id").asString()).isEqualTo(shelf);
        assertThat(plain.get("priceList").get("chosen").asBoolean()).isFalse();

        JsonNode chosen = quote(government, null, line(good, 1));
        assertThat(figure(chosen, "total")).isEqualByComparingTo("8000");
        assertThat(chosen.get("priceList").get("id").asString()).isEqualTo(government);
        assertThat(chosen.get("priceList").get("name").asString()).isEqualTo("Government " + sfx);
        assertThat(chosen.get("priceList").get("chosen").asBoolean()).isTrue();
        assertThat(chosen.get("priceList").get("automaticId").asString()).isEqualTo(shelf);

        assertThat(price(government, null, line(good, 10))).as("10 pieces at 7,500").isEqualByComparingTo("75000");
        assertThat(price(government, null, line(spare, 1))).as("not on the list: the default one")
                .isEqualByComparingTo("4900");
        assertThat(price(staff, null, line(good, 1))).as("10 % off the contract price").isEqualByComparingTo("6300");
        // a list that is chosen and is the default one anyway changes nothing
        assertThat(price(shelf, null, line(good, 1))).isEqualByComparingTo("9900");
    }

    @Test
    @DisplayName("a chosen list takes the place of the customer's own one; what was agreed with the customer still"
            + " comes first")
    void chosenListAndCustomer() {
        JsonNode own = quote(null, builder, line(good, 1));
        assertThat(figure(own, "total")).as("the list of the customer's category").isEqualByComparingTo("7000");
        assertThat(own.get("priceList").get("id").asString()).isEqualTo(contract);
        JsonNode other = quote(government, builder, line(good, 1));
        assertThat(figure(other, "total")).isEqualByComparingTo("8000");
        assertThat(other.get("priceList").get("automaticId").asString()).isEqualTo(contract);
        assertThat(price(shelf, builder, line(good, 1))).as("the default list for a customer with a list")
                .isEqualByComparingTo("9900");

        String regular = customer("Regular");
        rule(contract, Map.of("productId", good, "partnerId", regular, "value", 6500));
        assertThat(price(null, regular, line(good, 1))).isEqualByComparingTo("6500");
        assertThat(price(government, regular, line(good, 1))).as("a price agreed with this customer")
                .isEqualByComparingTo("6500");
    }

    @Test
    @DisplayName("a list that is not offered, over, unknown or of another company is refused on every way a sale is"
            + " priced")
    void refusedLists() {
        String foreign = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Pricelist\" (id, \"organizationId\", code, name, \"tillSelectable\")"
                + " VALUES (?, ?, ?, ?, true)").params(foreign, otherOrg, "PL-" + sfx, "Theirs").update();
        JsonNode saved = order(null, null, line(good, 1));
        for (String l : List.of(contract, expired, foreign, UUID.randomUUID().toString())) {
            Map<String, Object> cart = cart(l, null, List.of(line(good, 1)));
            refused(as("POST", "/pos/orders/quote", cart), 400, NOT_HERE);
            refused(as("POST", "/pos/orders", with(cart, "guestCount", 1)), 400, NOT_HERE);
            refused(save(saved, line(good, 1), listNamed(l)), 400, NOT_HERE);
            refused(keyed("/pos/checkout", with(cart, "tenders", List.of(Map.of("method", "cash", "amount", 10000)))),
                    400, NOT_HERE);
        }
        JsonNode after = ok(200, "GET", "/pos/orders/" + saved.get("id").asString(), null);
        assertThat(after.get("pricelistId").isNull()).isTrue();
        assertThat(figure(after, "totalAmount")).as("as it was").isEqualByComparingTo("9900");
    }

    @Test
    @DisplayName("a company whose tills use no price lists offers none, refuses a chosen one and sells as before")
    void turnedOff() {
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("pricelists", false)));
        try {
            assertThat(ok(200, "GET", "/pos/catalog/price-lists?cashSessionId=" + till, null).size()).isZero();
            refused(as("POST", "/pos/orders/quote", cart(government, null, List.of(line(good, 1)))), 403,
                    "Price lists are turned off for this till");
            JsonNode plain = quote(null, null, line(good, 1));
            assertThat(figure(plain, "total")).as("the catalogue price").isEqualByComparingTo("10000");
            assertThat(plain.has("priceList")).isFalse();
            assertThat(listOfInvoice(sell(null, null, line(good, 1), 10000))).isNull();
        } finally {
            ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of()));
        }
    }

    // ------------------------------------------------------------------------------------------------ parked sales

    @Test
    @DisplayName("a sale put aside keeps its list: a save that names none leaves it, null goes back to normal prices,"
            + " and a list that is no longer offered has to be changed")
    void savedSaleKeepsItsList() {
        JsonNode order = order(government, null, line(good, 1));
        String id = order.get("id").asString();
        assertThat(order.get("pricelistId").asString()).isEqualTo(government);
        assertThat(figure(order, "totalAmount")).isEqualByComparingTo("8000");
        JsonNode row = null;
        for (JsonNode r : ok(200, "GET", "/pos/orders/open?cashSessionId=" + till, null).get("rows")) {
            row = id.equals(r.get("id").asString()) ? r : row;
        }
        assertThat(row).as("in the list of open sales").isNotNull();
        assertThat(row.get("pricelistName").asString()).isEqualTo("Government " + sfx);
        JsonNode recalled = ok(200, "GET", "/pos/orders/" + id + "/resume", null);
        assertThat(recalled.get("pricelistId").asString()).isEqualTo(government);
        assertThat(recalled.get("pricelistName").asString()).isEqualTo("Government " + sfx);

        // a page from before this change names no list
        assertThat(figure(done(save(order, line(good, 10), Map.of())), "totalAmount")).isEqualByComparingTo("75000");
        assertThat(figure(done(keyed("/pos/orders/" + id + "/items", Map.of("lines", List.of(line(good, 1))))),
                "totalAmount")).as("one more at 8,000").isEqualByComparingTo("83000");

        JsonNode plain = done(save(order, line(good, 1), listNamed(null)));
        assertThat(figure(plain, "totalAmount")).isEqualByComparingTo("9900");
        assertThat(plain.get("pricelistId").isNull()).isTrue();
        JsonNode again = done(save(order, line(good, 1), listNamed(government)));
        assertThat(figure(again, "totalAmount")).isEqualByComparingTo("8000");
        assertThat(again.get("pricelistId").asString()).isEqualTo(government);

        ok(200, "PUT", "/sales/pricelists/" + government, Map.of("tillSelectable", false));
        try {
            refused(save(order, line(good, 1), Map.of()), 400, NOT_HERE);
            assertThat(figure(done(save(order, line(good, 1), listNamed(null))), "totalAmount"))
                    .isEqualByComparingTo("9900");
        } finally {
            ok(200, "PUT", "/sales/pricelists/" + government, Map.of("tillSelectable", true));
        }
    }

    @Test
    @DisplayName("a price somebody typed stays when the list changes, also when it was the list's own price")
    void typedPriceStays() {
        Map<String, Object> typed = with(with(line(good, 1), "overridePrice", 8000), "priceOverrideReason", "Agreed");
        JsonNode order = order(government, null, typed);
        String id = order.get("id").asString();
        JsonNode item = order.get("items").get(0);
        assertThat(item.get("originalUnitPrice").isNull()).as("no other price than the list's").isTrue();
        JsonNode recalled = ok(200, "GET", "/pos/orders/" + id + "/resume", null).get("lines").get(0);
        assertThat(figure(recalled, "overridePrice")).as("still a typed price").isEqualByComparingTo("8000");
        assertThat(recalled.get("priceOverrideReason").asString()).isEqualTo("Agreed");

        JsonNode plain = done(save(order, typed, listNamed(null)));
        assertThat(figure(plain, "totalAmount")).as("typed, not the default list's 9,900").isEqualByComparingTo("8000");
        assertThat(figure(plain.get("items").get(0), "originalUnitPrice")).isEqualByComparingTo("9900");
    }

    @Test
    @DisplayName("items do not move between sales on different lists: they keep their prices")
    void itemsStayOnTheirList() {
        String special = order(government, null, line(good, 1)).get("id").asString();
        String plain = order(null, null, line(good, 1)).get("id").asString();
        String agreed = order(null, builder, line(good, 1)).get("id").asString();
        for (String source : List.of(special, agreed)) {
            refused(as("POST", "/pos/orders/" + plain + "/merge", Map.of("sourceOrderId", source)), 409,
                    "priced with different price lists");
        }
        String second = order(government, null, line(good, 1)).get("id").asString();
        assertThat(figure(ok(201, "POST", "/pos/orders/" + special + "/merge", Map.of("sourceOrderId", second)),
                "totalAmount")).isEqualByComparingTo("16000");
    }

    // ------------------------------------------------------------------------------------------------ the invoice

    @Test
    @DisplayName("the invoice names the list the sale was priced with, chosen or not")
    void invoiceNamesItsList() {
        assertThat(listOfInvoice(sell(null, null, line(good, 1), 9900))).isEqualTo(shelf);
        assertThat(listOfInvoice(sell(null, builder, line(good, 1), 7000))).isEqualTo(contract);
        assertThat(listOfInvoice(sell(government, null, line(good, 1), 8000))).isEqualTo(government);
        // and for a sale that was put aside first
        JsonNode order = order(government, null, line(good, 1));
        JsonNode paid = done(keyed("/pos/orders/" + order.get("id").asString() + "/settle", Map.of("cashSessionId",
                till, "expectedTotal", 8000, "tenders", List.of(Map.of("method", "cash", "amount", 8000)))));
        assertThat(listOfInvoice(paid.get("invoiceId").asString())).isEqualTo(government);
    }
}
