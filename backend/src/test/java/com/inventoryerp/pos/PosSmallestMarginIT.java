package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S113 (docs/spec/pos-retail.md "Selling below the smallest margin"): a till line that earns less than the margin
 * the company set for it needs a manager and a reason, like one below cost. It is judged by what it really brings in:
 * after its quantity price and every discount, without tax.
 */
class PosSmallestMarginIT extends PosPriceListSupport {

    static final String NEEDS_PIN = "Selling below cost or below the smallest margin requires manager approval and PIN";
    static final String PIN = "318604";

    final List<String> floors = new ArrayList<>();
    Who cashier;
    /** Approves prices, and reads the reports without what things cost. */
    Who manager;
    /** A customer whose category has the Government list. */
    String ministry;
    /** Costs 7,000.25 and has to earn 10 %, so 7,778.06 at least. Government: 8,000, and 7,500 from 10 pieces. */
    String wine;
    /** Costs 6,000 and may earn anything; 8,000 in the catalogue. */
    String beer;

    @BeforeAll
    void goods() {
        cashier = user("Peter", null, SELLS);
        List<String> rights = new ArrayList<>(List.of(APPROVES));
        rights.add("pos:reports");
        manager = user("Martha", PIN, rights.toArray(String[]::new));
        ministry = customerOn(government, "Ministry");
        wine = product("Wine", 10000, "7000.25", Map.of());
        rule(government, Map.of("productId", wine, "value", 8000));
        rule(government, Map.of("productId", wine, "value", 7500, "minQuantity", 10));
        beer = product("Beer", 8000, "6000", Map.of());
        margin(Map.of("productId", wine, "minMarginPercent", 10));
    }

    @AfterAll
    void withoutMargins() {
        ask(false, false);
        floors.forEach(f -> as("DELETE", "/sales/margin-floors/" + f, null));
    }

    void ask(boolean belowCost, boolean belowMargin) {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("belowCostRequiresApproval", belowCost,
                "minimumMarginRequiresApproval", belowMargin)));
    }

    void margin(Map<String, Object> floor) {
        floors.add(ok(201, "POST", "/sales/margin-floors", floor).get("id").asString());
    }

    /** The numbers of the lines the quote names, "" for none. */
    static String named(JsonNode quote, String lines) {
        return quote.get("authority").has(lines) ? quote.get("authority").get(lines).toString() : "";
    }

    /** What the quote of one line says about the smallest margin. */
    String under(String customer, Map<String, Object> line) {
        JsonNode q = quote(null, customer, line);
        assertThat(q.get("authority").has("belowCostLines")).as(q.toString()).isFalse();
        return named(q, "belowMarginLines");
    }

    Map<String, Object> sale(String customer, Map<String, Object> line, int amount) {
        return with(with(cart(null, customer, List.of(line)), "tenders", cash(amount)), "expectedTotal", amount);
    }

    Map<String, Object> approvedWith(Map<String, Object> body, String reason) {
        return with(approvedBy(body, manager, PIN), "belowCostReason", reason);
    }

    /** What is kept with an invoice about its low prices, or null. */
    JsonNode recordOf(JsonNode sold) {
        String json = jdbc.sql("SELECT \"newValues\"::text FROM \"AuditLog\" WHERE \"organizationId\" = ?"
                + " AND entity = 'Invoice' AND \"entityId\" = ?"
                + " AND \"newValues\"->>'kind' IN ('below_cost_sale', 'below_margin_sale')")
                .params(demoOrg, sold.get("invoiceId").asString()).query(String.class).optional().orElse(null);
        return json == null ? null : mapper.readTree(json);
    }

    @Test
    @DisplayName("a company that does not switch it on sells below its margins as before: nothing is asked and nothing"
            + " recorded")
    void offByDefault() {
        ask(false, false);
        assertThat(ok(200, "GET", "/pos/settings", null).get("retail").get("minimumMarginRequiresApproval").asBoolean())
                .isFalse();
        assertThat(under(ministry, line(wine, 10))).isEmpty();
        assertThat(recordOf(done(by(cashier, "/pos/checkout", sale(ministry, line(wine, 10), 75000))))).isNull();
        ask(true, false);
        assertThat(under(ministry, line(wine, 10))).as("above its cost").isEmpty();
    }

    @Test
    @DisplayName("a sale under the margin needs a manager and a reason, also for a wholesale customer; the record says"
            + " what margin it is under, and the till never hears what the goods cost")
    void needsManagerAndReason() {
        ask(false, true);
        assertThat(under(ministry, line(wine, 1))).as("8,000 leaves 12 %").isEmpty();
        assertThat(under(ministry, line(wine, 10))).as("7,500 leaves 6 %").isEqualTo("[0]");
        assertThat(quote(null, ministry, line(wine, 10)).toString()).doesNotContain("7000.25", "minMargin", "cost\"");

        Map<String, Object> sale = sale(ministry, line(wine, 10), 75000);
        refused(by(cashier, "/pos/checkout", sale), 403, NEEDS_PIN + ": Item");
        refused(by(cashier, "/pos/checkout", approvedBy(sale, manager, PIN)), 400,
                "A reason for selling below cost or below the smallest margin is required: Item");
        refused(by(manager, "/pos/checkout", sale), 403, NEEDS_PIN); // whoever is at the till
        JsonNode rec = recordOf(done(by(cashier, "/pos/checkout", approvedWith(sale, "Big order"))));
        assertThat(rec.get("kind").asString()).isEqualTo("below_margin_sale");
        assertThat(rec.get("reason").asString()).isEqualTo("Big order");
        assertThat(rec.get("approvedById").asString()).isEqualTo(manager.id());
        assertThat(rec.get("net").asString()).isEqualTo("75000");
        assertThat(rec.get("cost").asString()).isEqualTo("70002.5");
        assertThat(rec.get("loss").asString()).as("it earned something").isEqualTo("0");
        assertThat(rec.get("lines")).hasSize(1);
        assertThat(rec.get("lines").get(0).get("minMarginPercent").asString()).isEqualTo("10");
        assertThat(rec.get("lines").get(0).has("loss")).isFalse();
    }

    @Test
    @DisplayName("what counts is what the line really brings in: a price somebody typed, its own discount, its share of"
            + " the sale's discount, and no tax")
    void byWhatItBringsIn() {
        ask(false, true);
        assertThat(under(null, typed(line(wine, 1), 7800))).isEmpty();
        assertThat(under(null, typed(line(wine, 1), 7700))).isEqualTo("[0]");
        Map<String, Object> cheaper = with(line(wine, 1), "discountReason", "Bulk");
        assertThat(under(ministry, with(cheaper, "discountPercent", 2))).as("7,840").isEmpty();
        assertThat(under(ministry, with(cheaper, "discountPercent", 3))).as("7,760").isEqualTo("[0]");
        for (int percent : List.of(2, 3)) {
            Map<String, Object> cart = cart(null, ministry, List.of(line(wine, 1)));
            cart.putAll(Map.of("transactionDiscountPercent", percent, "discountReason", "Bulk"));
            assertThat(named(ok(201, "POST", "/pos/orders/quote", cart), "belowMarginLines")).as(percent + " %")
                    .isEqualTo(percent == 2 ? "" : "[0]");
        }

        // prices with the tax in them
        String vat = ok(201, "POST", "/taxes", Map.of("name", "Margin VAT " + sfx, "code", "PLM" + sfx, "rate", 18,
                "type", "vat", "vatCategory", "standard", "isInclusive", true)).get("id").asString();
        String gin = product("Gin", 9440, "7000.25", Map.of("taxId", vat));
        margin(Map.of("productId", gin, "minMarginPercent", 10));
        assertThat(under(null, line(gin, 1))).as("8,000 without its tax").isEmpty();
        assertThat(under(null, typed(line(gin, 1), 9100))).as("7,712 without its tax").isEqualTo("[0]");
    }

    @Test
    @DisplayName("exactly the margin is enough, and so is a difference that is only rounding")
    void exactlyTheMargin() {
        ask(false, true);
        String whisky = product("Whisky", 10000, "9000", Map.of());
        margin(Map.of("productId", whisky, "minMarginPercent", 10));
        // sold at its catalogue price, which is the lowest one that leaves 10 %
        assertThat(under(null, typed(line(whisky, 1), 10000))).isEmpty();
        assertThat(under(null, typed(line(whisky, 1), 9995))).isEmpty();
        assertThat(under(null, typed(line(whisky, 1), 9980))).isEqualTo("[0]");
    }

    @Test
    @DisplayName("both rules together: a line below cost is called that, one that only earns too little is not, and"
            + " only the first one loses money; the margin alone also asks for a line below cost")
    void withTheRuleBelowCost() {
        ask(true, true);
        List<Map<String, Object>> lines = List.of(typed(line(wine, 1), 6000), typed(line(wine, 1), 7500),
                line(wine, 1), typed(line(beer, 1), 5000));
        JsonNode q = ok(201, "POST", "/pos/orders/quote", cart(null, null, lines));
        assertThat(named(q, "belowCostLines")).isEqualTo("[0,3]");
        assertThat(named(q, "belowMarginLines")).isEqualTo("[1]");
        Map<String, Object> body = cart(null, null, lines);
        body.put("tenders", cash(28500));
        refused(by(cashier, "/pos/checkout", approvedBy(body, manager, PIN)), 400,
                "A reason for selling below cost or below the smallest margin is required");
        JsonNode rec = recordOf(done(by(cashier, "/pos/checkout", approvedWith(body, "Clearance"))));
        assertThat(rec.get("kind").asString()).isEqualTo("below_cost_sale");
        assertThat(rec.get("lines")).hasSize(3);
        assertThat(rec.get("loss").asString()).as("1,000.25 and 1,000").isEqualTo("2000.25");

        ask(false, true);
        q = ok(201, "POST", "/pos/orders/quote", cart(null, null, lines));
        assertThat(named(q, "belowCostLines")).as("no margin was set for the other one").isEqualTo("[0]");
        assertThat(named(q, "belowMarginLines")).isEqualTo("[1]");
    }

    @Test
    @DisplayName("the margin is the one of the product, else the one for the customer's category; one that is over does"
            + " not count, nor one of another branch")
    void whichMargin() {
        ask(false, true);
        String branch = jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? ORDER BY code LIMIT 1")
                .param(demoOrg).query(String.class).single();
        margin(Map.of("productId", beer, "minMarginPercent", 90, "validTo", "2020-12-31"));
        margin(Map.of("productId", beer, "minMarginPercent", 90, "branchId", branch));
        assertThat(under(null, line(beer, 1))).isEmpty();
        assertThat(under(builder, line(beer, 1))).as("8,000 leaves 25 %").isEmpty();
        String category = jdbc.sql("SELECT \"categoryId\" FROM \"Partner\" WHERE id = ?").param(builder)
                .query(String.class).single();
        margin(Map.of("partnerCategoryId", category, "minMarginPercent", 28));
        assertThat(under(builder, line(beer, 1))).isEqualTo("[0]");
        assertThat(under(null, line(beer, 1))).as("somebody else").isEmpty();
        assertThat(under(builder, typed(line(wine, 1), 7800))).as("the product's own 10 %").isEmpty();
        JsonNode there = ok(201, "POST", "/pos/orders/quote", with(cart(null, null, List.of(line(beer, 1))),
                "cashSessionId", shiftIn(branch)));
        assertThat(named(there, "belowMarginLines")).as("at a till of that branch").isEqualTo("[0]");
    }

    @Test
    @DisplayName("a dish made of a product is not that product: only a margin for everything somebody buys counts")
    void dish() {
        ask(false, true);
        String glass = ok(201, "POST", "/pos/menu/items", Map.of("name", "Glass " + sfx, "basePrice", 7500,
                "isInventoryTracked", true, "ingredients", List.of(Map.of("productId", wine, "quantity", 1))))
                .get("id").asString();
        Map<String, Object> dish = with(line(wine, 1), "menuItemId", glass);
        assertThat(under(null, dish)).as("7,500 leaves 6 %, and the wine has to leave 10 %").isEmpty();
        String cook = customerOn(contract, "Cook");
        margin(Map.of("partnerCategoryId", jdbc.sql("SELECT \"categoryId\" FROM \"Partner\" WHERE id = ?").param(cook)
                .query(String.class).single(), "minMarginPercent", 8));
        assertThat(under(cook, dish)).isEqualTo("[0]");
    }

    @Test
    @DisplayName("a parked sale on a chosen list: refused when it is paid, unless the manager approved the list and the"
            + " margin together with a reason, which is kept with it")
    void parkedSale() {
        ask(false, true);
        JsonNode order = parked(cashier, government, null, line(wine, 10));
        Map<String, Object> approval = new LinkedHashMap<>(Map.of("managerId", manager.id(), "pin", PIN, "kinds",
                List.of("price_list"), "expectedVersion", order.get("version").asInt()));
        done(by(cashier, approvalOf(order), approval));
        refused(by(cashier, settle(order), pay(75000)), 403, NEEDS_PIN);
        approval.put("kinds", List.of("price_list", "below_cost"));
        refused(by(cashier, approvalOf(order), approval), 400, "A reason for selling below cost or below the smallest");
        approval.put("reason", "Big order");
        done(by(cashier, approvalOf(order), approval));
        JsonNode rec = recordOf(done(by(cashier, settle(order), pay(75000))));
        assertThat(rec.get("approvedById").asString()).isEqualTo(manager.id());
        assertThat(rec.get("reason").asString()).isEqualTo("Big order");
    }

    @Test
    @DisplayName("a sale made without a connection is kept, and is in the report as not approved; what goods cost, and"
            + " so the margin, only for who may see it")
    void keptAndReported() {
        ask(false, true);
        String invoice = sentLater(device("web"), cashier, with(sale(ministry, line(wine, 10), 75000), "amountTendered",
                75000));
        String path = "/pos/reports/below-cost-sales?fromDate=" + demoSalesFrom() + "&toDate=" + demoToday()
                + "&cashierId=" + cashier.id();
        JsonNode row = rowOf(invoice, ok(200, "GET", path, null));
        assertThat(row.get("belowMargin").asBoolean()).isTrue();
        assertThat(row.get("minMarginPercent").asInt()).isEqualTo(10);
        assertThat(row.get("cost").asString()).isEqualTo("70002.50");
        assertThat(row.get("loss").isNull()).isTrue();
        assertThat(row.get("approved").asBoolean()).isFalse();
        assertThat(row.get("problem").asString()).isEqualTo("no manager approval");

        Res forManager = call("GET", path, null, manager.token());
        assertThat(forManager.status()).as(forManager.raw().body()).isEqualTo(200);
        row = rowOf(invoice, forManager.body());
        assertThat(row.get("belowMargin").asBoolean()).isTrue();
        assertThat(row.get("minMarginPercent").isNull()).isTrue();
        assertThat(row.get("cost").isNull()).isTrue();
    }

    static JsonNode rowOf(String invoiceId, JsonNode rows) {
        for (JsonNode r : rows) {
            if (invoiceId.equals(r.get("invoiceId").asString())) {
                return r;
            }
        }
        throw new AssertionError("no row of this sale in " + rows);
    }
}
