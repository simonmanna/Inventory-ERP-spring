package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S113 (docs/spec/pos-retail.md "Price lists"), the prices: what lists a till offers, a sale on the list its
 * cashier chose, a sale put aside and called back, and the list on the invoice. Who may choose which list is in
 * {@link PosPriceListApprovalIT}.
 */
class PosPriceListIT extends PosPriceListSupport {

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
        List<String> there = new ArrayList<>();
        ok(200, "GET", "/pos/catalog/price-lists?cashSessionId=" + shiftIn(branch), null)
                .forEach(l -> there.add(l.get("id").asString()));
        assertThat(there).contains(elsewhere, shelf, government).doesNotContain(foreign, expired);
        refused(as("POST", "/pos/orders/quote", cart(elsewhere, null, List.of(line(good, 1)))), 400, NOT_HERE);
        refused(as("POST", "/pos/orders/quote", cart(foreign, null, List.of(line(good, 1)))), 400, NOT_HERE);
    }

    @Test
    @DisplayName("the list a customer's sales have by themselves: the customer's own, the category's, else the default;"
            + " and those that need no manager for them")
    void listOfACustomer() {
        String own = customer("Own list");
        ok(200, "POST", "/sales/pricelists/" + staff + "/assign", Map.of("partnerIds", List.of(own)));
        for (Map.Entry<String, String> e : Map.of(own, staff, builder, contract, customer("Passer-by"), shelf)
                .entrySet()) {
            JsonNode l = ok(200, "GET", "/pos/customers/" + e.getKey() + "/price-list", null);
            assertThat(l.get("id").asString()).isEqualTo(e.getValue());
            assertThat(l.get("name").asString()).endsWith(sfx);
            assertThat(texts(l.get("ids"))).isEqualTo(e.getValue().equals(shelf) ? List.of(shelf)
                    : List.of(e.getValue(), shelf));
        }
    }

    static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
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

        // also when the tills do not use price lists any more
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("pricelists", false)));
        try {
            refused(as("POST", "/pos/orders/" + plain + "/merge", Map.of("sourceOrderId", special)), 409,
                    "priced with different price lists");
        } finally {
            ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of()));
        }
    }

    @Test
    @DisplayName("items with a price made for one customer do not move to another one, on the same list either; to the"
            + " same customer, or at the price of everybody, they do")
    void pricesOfOneCustomerStayWithThem() {
        String friend = customer("Friend");
        rule(shelf, Map.of("productId", spare, "value", 3000, "partnerId", friend));
        JsonNode theirs = order(null, friend, line(spare, 1));
        assertThat(figure(theirs, "totalAmount")).as("made for them").isEqualByComparingTo("3000");
        String plain = order(null, null, line(good, 1)).get("id").asString();
        String same = order(null, friend, line(good, 1)).get("id").asString();
        Map<String, Object> theirItems = Map.of("sourceOrderId", theirs.get("id").asString());
        refused(as("POST", "/pos/orders/" + plain + "/merge", theirItems), 409, "prices of another customer");
        // nor when the list was chosen for them by hand; an order with a chosen list is checked when it is paid
        String chosen = order(shelf, friend, line(spare, 1)).get("id").asString();
        refused(as("POST", "/pos/orders/" + plain + "/merge", Map.of("sourceOrderId", chosen)), 409,
                "prices of another customer");
        JsonNode byHand = order(shelf, null, line(good, 1));
        assertThat(figure(ok(201, "POST", "/pos/orders/" + byHand.get("id").asString() + "/merge",
                Map.of("sourceOrderId", chosen)), "totalAmount")).isEqualByComparingTo("12900");
        refused(keyed(settle(byHand), pay(12900)), 400, "The price has changed");
        assertThat(figure(ok(201, "POST", "/pos/orders/" + same + "/merge", theirItems), "totalAmount"))
                .isEqualByComparingTo("12900");
        assertThat(figure(ok(201, "POST", "/pos/orders/" + same + "/merge", Map.of("sourceOrderId", plain)),
                "totalAmount")).isEqualByComparingTo("22800");

        // from table to table
        JsonNode from = done(save(tab(null, line(spare, 2)), line(spare, 2), Map.of("partnerId", friend)));
        String to = tab(null, line(good, 2)).get("tableId").asString();
        refused(as("POST", "/pos/tables/" + from.get("tableId").asString() + "/transfer-items/" + to, Map.of("items",
                List.of(Map.of("lineId", from.get("items").get(0).get("id").asString(), "quantity", 1)))), 409,
                "prices of another customer");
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

    @Test
    @DisplayName("what is kept of the prices of a sale says that a chosen list made them, not somebody who typed them")
    void pricesOfTheListAreKept() {
        String kept = "SELECT s.\"manualPrice\" FROM \"PriceSnapshot\" s JOIN \"Order\" o ON o.id = s.\"documentId\""
                + " WHERE s.\"documentType\" = 'order' AND o.\"invoiceId\" = ?";
        assertThat(jdbc.sql(kept).param(sell(government, builder, line(good, 1), 8000)).query(Boolean.class).single())
                .isFalse();
        assertThat(jdbc.sql(kept).param(sell(government, builder, typed(line(good, 1), 7900), 7900))
                .query(Boolean.class).single()).isTrue();
    }
}
