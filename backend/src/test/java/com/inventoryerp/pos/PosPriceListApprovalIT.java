package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S113 (docs/spec/pos-retail.md "Price lists"), who may sell on which list: a list the customer does not have
 * anyway needs a manager on every way a sale is paid, whatever the till's screen does. The approval stays with a parked
 * sale for exactly what the manager approved, and says who gave it and who sold.
 */
class PosPriceListApprovalIT extends PosPriceListSupport {

    static final String NEEDS_PIN = "This price list requires manager approval and PIN";
    static final String MOVED = "The price has changed. Review the refreshed quote before taking payment.";
    static final String PIN = "617283";
    static final String DISCOUNTER_PIN = "905416";

    Who cashier;
    Who colleague;
    /** Approves prices and discounts. */
    Who manager;
    /** Approves discounts, not prices. */
    Who discounter;
    /** A customer whose category has the Government list. */
    String ministry;
    /** A customer without a list. */
    String regular;

    @BeforeAll
    void people() {
        cashier = user("Peter", null, SELLS);
        colleague = user("Joyce", null, SELLS);
        manager = user("Martha", PIN, APPROVES);
        discounter = user("Dora", DISCOUNTER_PIN, "pos:read", "pos:override", "pos:discount");
        ministry = customerOn(government, "Ministry");
        regular = customer("Regular");
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** A sale the cashier puts aside. */
    JsonNode parked(String list, String customer, Map<String, Object> line) {
        return parked(cashier, list, customer, line);
    }

    /** One piece on the Government list for a customer who does not have it, approved with the manager's PIN. */
    JsonNode approved(String customer) {
        JsonNode order = parked(government, customer, line(good, 1));
        done(by(cashier, approvalOf(order), asked(order, "price_list")));
        return order;
    }

    /** What the till sends once the manager typed their PIN. */
    Map<String, Object> asked(JsonNode order, String... kinds) {
        return new LinkedHashMap<>(Map.of("managerId", manager.id(), "pin", PIN, "kinds", List.of(kinds),
                "expectedVersion", order.get("version").asInt()));
    }

    /** The approval the till shows when the sale is called back, or null. */
    JsonNode shown(JsonNode order) {
        Res r = call("GET", "/pos/orders/" + order.get("id").asString() + "/resume", null, colleague.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().has("saleApproval")).as(r.raw().body()).isTrue();
        return r.body().get("saleApproval").isNull() ? null : r.body().get("saleApproval");
    }

    /** The approvals kept with an order, the first one first. */
    List<Map<String, Object>> approvals(String orderId) {
        return jdbc.sql("SELECT \"approvedById\", \"cashierId\", \"pricelistId\", \"partnerId\", \"approvedAt\","
                + " source, array_to_string(kinds, ',') AS kinds FROM \"PosSaleApproval\" WHERE \"orderId\" = ?"
                + " ORDER BY \"createdAt\", id").param(orderId).query().listOfRows();
    }

    long ordersOfTheShift() {
        return jdbc.sql("SELECT count(*) FROM \"Order\" WHERE \"cashSessionId\" = ?").param(till).query(Long.class)
                .single();
    }

    // ------------------------------------------------------------------------------------------------ who needs a PIN

    @Test
    @DisplayName("no PIN: a list the customer has anyway, chosen by hand or not, and the default list for anybody")
    void noPin() {
        assertThat(quote(government, ministry, line(good, 1)).get("priceList").get("needsApproval").asBoolean())
                .isFalse();
        for (Map<String, Object> sale : List.of(sale(government, ministry, 8000), sale(null, ministry, 8000),
                sale(shelf, ministry, 9900), sale(shelf, regular, 9900), sale(shelf, null, 9900))) {
            JsonNode sold = done(by(cashier, "/pos/checkout", sale));
            assertThat(approvals(sold.get("orderId").asString())).as("nothing to approve").isEmpty();
        }
    }

    @Test
    @DisplayName("a PIN: any other customer and the walk-in one. Refused without it, with a wrong one and with one of"
            + " somebody who may not change prices, and nothing is written; then the record says who, to whom, on what"
            + " list and who approved it")
    void pinForEverybodyElse() {
        for (String customer : Arrays.asList(regular, null)) {
            assertThat(quote(government, customer, line(good, 1)).get("priceList").get("needsApproval").asBoolean())
                    .isTrue();
            Map<String, Object> sale = sale(government, customer, 8000);
            long before = ordersOfTheShift();
            refused(by(cashier, "/pos/checkout", sale), 403, NEEDS_PIN);
            refused(by(cashier, "/pos/checkout", with(sale, "overrideById", manager.id())), 400,
                    "manager approval is required");
            refused(by(cashier, "/pos/checkout", approvedBy(sale, manager, "000000")), 401, "Invalid override PIN");
            refused(by(cashier, "/pos/checkout", approvedBy(sale, discounter, DISCOUNTER_PIN)), 401,
                    "does not hold pos:price_override");
            assertThat(ordersOfTheShift()).as("a refusal leaves nothing behind").isEqualTo(before);

            JsonNode sold = done(by(cashier, "/pos/checkout", approvedBy(sale, manager, PIN)));
            List<Map<String, Object>> kept = approvals(sold.get("orderId").asString());
            assertThat(kept).hasSize(1);
            assertThat(kept.getFirst().get("approvedById")).isEqualTo(manager.id());
            assertThat(kept.getFirst().get("cashierId")).isEqualTo(cashier.id());
            assertThat(kept.getFirst().get("partnerId")).isEqualTo(customer);
            assertThat(kept.getFirst().get("pricelistId")).isEqualTo(government);
            assertThat(kept.getFirst().get("kinds")).isEqualTo("price_list");
            assertThat(kept.getFirst().get("source")).isEqualTo("server_checked");
        }
    }

    @Test
    @DisplayName("a manager signed in at the till is not asked, and is the one who approved it")
    void managerAtTheTill() {
        JsonNode sold = done(by(manager, "/pos/checkout", sale(government, null, 8000)));
        List<Map<String, Object>> kept = approvals(sold.get("orderId").asString());
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("approvedById")).isEqualTo(manager.id());
        assertThat(kept.getFirst().get("cashierId")).isEqualTo(manager.id());
    }

    @Test
    @DisplayName("one approval of a payment covers the list, a changed price and a discount on it; one given for"
            + " something else covers none of them")
    void oneApprovalForThePayment() {
        Map<String, Object> body = cart(government, null, List.of(typed(line(good, 1), 7000)));
        body.putAll(Map.of("transactionDiscountPercent", 20, "discountReason", "Bulk", "tenders", cash(5600),
                "overrideById", manager.id()));
        String other = UUID.randomUUID().toString();
        refused(by(cashier, other, "/pos/checkout", with(body, "approvalToken", grant(other, body, "void"))), 400,
                "authorises void, not price_list");
        String key = UUID.randomUUID().toString();
        JsonNode sold = done(by(cashier, key, "/pos/checkout", with(body, "approvalToken", grant(key, body,
                "price_list"))));
        assertThat(approvals(sold.get("orderId").asString())).hasSize(1);
        Map<String, Object> bill = jdbc.sql("SELECT i.\"discountApprovedBy\", l.\"priceOverrideBy\" FROM \"Invoice\" i"
                + " JOIN \"OrderItem\" l ON l.\"orderId\" = ? WHERE i.id = ?").params(sold.get("orderId").asString(),
                sold.get("invoiceId").asString()).query().singleRow();
        assertThat(bill.get("discountApprovedBy")).isEqualTo(manager.id());
        assertThat(bill.get("priceOverrideBy")).isEqualTo(manager.id());
    }

    /** The manager's approval of one payment, for {@code kind} ({@code POST /pos/operation-approval}). */
    String grant(String key, Map<String, Object> payload, String kind) {
        Res r = call("POST", "/pos/operation-approval", Map.of("managerId", manager.id(), "pin", PIN, "operationKey",
                key, "endpoint", "/pos/checkout", "payload", payload, "overrideKind", kind), cashier.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("approvalToken").asString();
    }

    // ------------------------------------------------------------------------------------------------ parked sales

    @Test
    @DisplayName("an approved sale is put aside with its approval: a colleague calls it back and is paid without a"
            + " second PIN")
    void parkedSaleKeepsItsApproval() {
        JsonNode order = parked(government, regular, line(good, 1));
        String id = order.get("id").asString();
        assertThat(shown(order)).isNull();
        JsonNode kept = done(by(cashier, approvalOf(order), asked(order, "price_list")));
        assertThat(kept.get("managerId").asString()).isEqualTo(manager.id());
        assertThat(kept.get("managerName").asString()).isEqualTo("Martha " + sfx);
        done(by(cashier, approvalOf(order), asked(order, "price_list")));
        assertThat(approvals(id)).as("asked twice, kept once").hasSize(1);

        assertThat(shown(order).get("kinds").toString()).isEqualTo("[\"price_list\"]");
        JsonNode paid = done(by(colleague, settle(order), pay(8000)));
        assertThat(listOfInvoice(paid.get("invoiceId").asString())).isEqualTo(government);
        assertThat(approvals(id)).as("no second one").hasSize(1);
        assertThat(approvals(id).getFirst().get("cashierId")).as("who asked for it").isEqualTo(cashier.id());
    }

    record Change(String what, Map<String, Object> line, Map<String, Object> request, int total) {}

    @Test
    @DisplayName("an approval is for exactly the sale the manager saw: another quantity, price, customer, list or"
            + " discount asks again, and the sale as it was does not")
    void changedSaleAsksAgain() {
        String other = customer("Other");
        for (Change c : List.of(new Change("one more", line(good, 2), Map.of(), 16000),
                new Change("a price somebody typed", typed(line(good, 1), 7900), Map.of(), 7900),
                new Change("another customer", line(good, 1), Map.of("partnerId", other), 8000),
                new Change("another list", line(good, 1), listNamed(staff), 6300),
                new Change("a discount", line(good, 1), Map.of("transactionDiscountPercent", 5, "discountReason",
                        "Bulk"), 7600))) {
            JsonNode order = approved(regular);
            assertThat(shown(order)).as(c.what()).isNotNull();
            done(save(order, c.line(), c.request()));
            assertThat(shown(order)).as(c.what()).isNull();
            refused(by(cashier, settle(order), pay(c.total())), 403, NEEDS_PIN);
            // as the manager approved it
            done(save(order, line(good, 1), Map.of("partnerId", regular, "pricelistId", government,
                    "transactionDiscountPercent", 0)));
            assertThat(shown(order)).as(c.what()).isNotNull();
            done(by(cashier, settle(order), pay(8000)));
        }
        // a discount that only the payment names
        JsonNode order = approved(regular);
        refused(by(cashier, settle(order), with(with(pay(7600), "transactionDiscountPercent", 5), "discountReason",
                "Bulk")), 403, NEEDS_PIN);
    }

    @Test
    @DisplayName("a kept approval ends when its manager leaves or may not approve prices any more")
    void managerMustStillBeAllowed() {
        Who left = user("Grace", "482915", APPROVES);
        JsonNode order = parked(government, regular, line(good, 1));
        done(by(cashier, approvalOf(order), with(with(asked(order, "price_list"), "managerId", left.id()), "pin",
                "482915")));
        assertThat(shown(order).get("managerId").asString()).isEqualTo(left.id());
        jdbc.sql("UPDATE \"User\" SET \"isActive\" = false WHERE id = ?").param(left.id()).update();
        assertThat(shown(order)).isNull();
        refused(by(cashier, settle(order), pay(8000)), 403, NEEDS_PIN);
        jdbc.sql("UPDATE \"User\" SET \"isActive\" = true WHERE id = ?").param(left.id()).update();
        assertThat(shown(order)).isNotNull();
        jdbc.sql("UPDATE \"Role\" SET permissions = array_remove(permissions, 'pos:price_override') WHERE id IN"
                + " (SELECT \"A\" FROM \"_UserRoles\" WHERE \"B\" = ?)").param(left.id()).update();
        assertThat(shown(order)).isNull();
        refused(by(cashier, settle(order), pay(8000)), 403, NEEDS_PIN);
    }

    @Test
    @DisplayName("keeping an approval: only with a manager's PIN or by a manager signed in, only for the sale as it is"
            + " saved, and only for a sale on a chosen list")
    void approvalRoute() {
        JsonNode order = parked(government, null, line(good, 1));
        String path = approvalOf(order);
        Map<String, Object> asked = asked(order, "price_list");
        Map<String, Object> own = new LinkedHashMap<>(asked);
        own.remove("managerId");
        own.remove("pin");
        refused(by(cashier, path, own), 403, "This sale requires manager approval and PIN");
        refused(by(cashier, path, with(own, "managerId", manager.id())), 400, "PIN is required");
        refused(by(cashier, path, with(asked, "pin", "000000")), 401, "Invalid override PIN");
        refused(by(cashier, path, with(with(asked, "managerId", discounter.id()), "pin", DISCOUNTER_PIN)), 401,
                "does not hold pos:price_override");
        refused(by(manager, path, with(own, "expectedVersion", order.get("version").asInt() - 1)), 409,
                "modified by someone else");
        refused(by(manager, path, with(own, "kinds", List.of())), 400, "what is approved");
        refused(by(manager, path, with(own, "kinds", List.of("void"))), 400, "must be one of the following values");
        refused(by(manager, path, with(own, "kinds", List.of("below_cost"))), 400, "A reason for selling below cost");
        refused(call("POST", path, own, otherToken), 404, "Order not found");
        assertThat(approvals(order.get("id").asString())).isEmpty();

        assertThat(done(by(manager, path, own)).get("managerId").asString()).isEqualTo(manager.id());
        done(by(cashier, settle(order), pay(8000)));

        JsonNode plain = parked(null, null, line(good, 1));
        refused(by(manager, approvalOf(plain), with(own, "expectedVersion", plain.get("version").asInt())), 400,
                "Only a sale with a chosen price list");
    }

    @Test
    @DisplayName("a parked sale paid through the checkout, after the connection broke, brings its approval along: for"
            + " exactly that sale, once, with the time it was given")
    void approvalOfTheReplacedOrder() {
        JsonNode order = approved(regular);
        String id = order.get("id").asString();
        Map<String, Object> sale = with(sale(government, regular, 8000), "replacesOrderId", id);
        refused(by(cashier, "/pos/checkout", with(with(with(sale, "lines", List.of(line(good, 2))), "tenders",
                cash(16000)), "expectedTotal", 16000)), 403, NEEDS_PIN);

        JsonNode sold = done(by(cashier, "/pos/checkout", sale));
        assertThat(sold.get("orderId").asString()).isNotEqualTo(id);
        List<Map<String, Object>> kept = approvals(sold.get("orderId").asString());
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("approvedById")).isEqualTo(manager.id());
        assertThat(kept.getFirst().get("approvedAt")).isEqualTo(approvals(id).getFirst().get("approvedAt"));

        refused(by(cashier, "/pos/checkout", sale), 403, NEEDS_PIN);
    }

    @Test
    @DisplayName("one approval pays for one sale, also when the order it was given for stays open because its items"
            + " went to the kitchen: the same sale again needs another one, and so does that order")
    void oneApprovalOneSale() {
        JsonNode order = approved(regular);
        String id = order.get("id").asString();
        done(by(cashier, "/pos/orders/" + id + "/fire-kitchen", Map.of()));
        Map<String, Object> sale = with(sale(government, regular, 8000), "replacesOrderId", id);
        done(by(cashier, "/pos/checkout", sale));
        JsonNode open = ok(200, "GET", "/pos/orders/" + id, null);
        assertThat(open.get("status").asString()).isNotIn("cancelled", "closed");
        assertThat(shown(order)).as("used up").isNull();
        refused(by(cashier, "/pos/checkout", sale), 403, NEEDS_PIN);
        refused(by(cashier, settle(order), pay(8000)), 403, NEEDS_PIN);

        done(by(cashier, approvalOf(order), asked(open, "price_list")));
        assertThat(shown(order)).as("one more, for one more sale").isNotNull();
        done(by(cashier, settle(order), pay(8000)));
        refused(by(cashier, "/pos/checkout", sale), 400, "already billed");
    }

    @Test
    @DisplayName("so does an approval of a discount on the default list, which needs no approval itself")
    void oneApprovalOneDiscount() {
        Map<String, Object> half = Map.of("transactionDiscountPercent", 50, "discountReason", "Damaged");
        JsonNode order = done(save(parked(shelf, null, line(good, 2)), line(good, 2), half));
        String id = order.get("id").asString();
        done(by(cashier, approvalOf(order), asked(order, "discount")));
        done(by(cashier, "/pos/orders/" + id + "/fire-kitchen", Map.of()));
        Map<String, Object> sale = with(with(sale(shelf, null, 9900), "lines", List.of(line(good, 2))),
                "replacesOrderId", id);
        sale.putAll(half);
        String first = done(by(cashier, "/pos/checkout", sale)).get("orderId").asString();
        assertThat(approvals(first)).hasSize(1);
        assertThat(approvals(first).getFirst().get("kinds")).isEqualTo("discount");
        refused(by(cashier, "/pos/checkout", sale), 403, "This discount requires manager approval and PIN");
    }

    @Test
    @DisplayName("so does an approval of a changed price: a bill that is refused leaves no order that counts as"
            + " approved, and the bill that is made says who approved it")
    void oneApprovalOnePrice() {
        Map<String, Object> cheap = typed(line(good, 1), 5000);
        JsonNode order = parked(shelf, null, cheap);
        String id = order.get("id").asString();
        String bill = "/pos/orders/" + id + "/invoice";
        done(by(cashier, approvalOf(order), asked(order, "price_change")));
        done(by(cashier, "/pos/orders/" + id + "/fire-kitchen", Map.of()));
        refused(by(cashier, bill, Map.of("cashSessionId", till, "expectedTotal", 4000)), 400, MOVED);
        assertThat(priceApprovedBy(id)).as("nothing was billed").isNull();

        Map<String, Object> sale = with(with(sale(shelf, null, 5000), "lines", List.of(cheap)), "replacesOrderId", id);
        String sold = done(by(cashier, "/pos/checkout", sale)).get("orderId").asString();
        assertThat(priceApprovedBy(sold)).isEqualTo(manager.id());
        refused(by(cashier, bill, Map.of("cashSessionId", till)), 403,
                "This price change requires manager approval and PIN");
        done(by(cashier, bill, approvedBy(Map.of("cashSessionId", till), manager, PIN)));
        assertThat(priceApprovedBy(id)).isEqualTo(manager.id());
    }

    /** Who approved the changed price of an order with one line, or null. */
    String priceApprovedBy(String orderId) {
        return jdbc.sql("SELECT \"priceOverrideBy\" FROM \"OrderItem\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).optional().orElse(null);
    }

    // ------------------------------------------------------------------------------------------------ at the payment

    @Test
    @DisplayName("the list and its prices are checked again when a parked sale is paid; a sale without a chosen list is"
            + " paid as it was saved, as always")
    void checkedAgainAtThePayment() {
        String moving = product("Moving", 10000);
        rule(government, Map.of("productId", moving, "value", 8000));
        JsonNode order = parked(government, ministry, line(moving, 1));
        JsonNode plain = parked(null, null, line(moving, 1));
        setPrice(moving, 8200);
        String invoice = "/pos/orders/" + order.get("id").asString() + "/invoice";
        refused(by(cashier, settle(order), pay(8000)), 400, MOVED);
        refused(by(cashier, invoice, Map.of("cashSessionId", till)), 400, MOVED);
        setPrice(moving, 8000);
        ok(200, "PUT", "/sales/pricelists/" + government, Map.of("tillSelectable", false));
        try {
            refused(by(cashier, settle(order), pay(8000)), 400, NOT_HERE);
            refused(by(cashier, invoice, Map.of("cashSessionId", till)), 400, NOT_HERE);
        } finally {
            ok(200, "PUT", "/sales/pricelists/" + government, Map.of("tillSelectable", true));
        }
        done(by(cashier, settle(order), pay(8000)));

        ok(200, "PATCH", "/products/" + moving, Map.of("salesPrice", 11000));
        done(by(cashier, settle(plain), pay(10000)));
    }

    /** Another price for this product, which has one rule on the list. */
    void setPrice(String product, int price) {
        String rule = jdbc.sql("SELECT id FROM \"PricelistItem\" WHERE \"pricelistId\" = ? AND \"productId\" = ?")
                .params(government, product).query(String.class).single();
        ok(200, "PUT", "/sales/pricelists/" + government + "/items/" + rule, Map.of("value", price));
    }

    @Test
    @DisplayName("a customer named only at the payment does not take over the prices of the one the sale was saved for,"
            + " nor their list")
    void customerNamedAtThePayment() {
        JsonNode theirs = parked(null, ministry, line(good, 1));
        assertThat(figure(theirs, "totalAmount")).isEqualByComparingTo("8000");
        refused(by(cashier, settle(theirs), with(pay(8000), "partnerId", regular)), 400, MOVED);
        assertThat(ok(200, "GET", "/pos/orders/" + theirs.get("id").asString(), null).get("partnerId").asString())
                .as("still theirs").isEqualTo(ministry);
        done(by(cashier, settle(theirs), pay(8000)));

        JsonNode chosen = parked(government, ministry, line(good, 1));
        refused(by(cashier, settle(chosen), with(pay(8000), "partnerId", regular)), 403, NEEDS_PIN);
        done(by(cashier, settle(chosen), pay(8000)));

        // somebody typed the very price of the list: no way around it, nor around a list whose price went up since
        JsonNode same = parked(null, ministry, typed(line(good, 1), 8000));
        refused(by(cashier, settle(same), with(pay(8000), "partnerId", regular)), 400, MOVED);
        done(by(cashier, settle(same), pay(8000)));
        String rising = product("Rising", 10000);
        rule(government, Map.of("productId", rising, "value", 8000));
        JsonNode before = parked(government, ministry, typed(line(rising, 1), 8000));
        setPrice(rising, 8200);
        refused(by(cashier, settle(before), pay(8000)), 400, MOVED);

        // somebody who gives their name when they pay: as saved, which is no less than their own price
        JsonNode plain = parked(null, null, line(good, 1));
        JsonNode paid = done(by(cashier, settle(plain), with(pay(9900), "partnerId", ministry)));
        assertThat(listOfInvoice(paid.get("invoiceId").asString())).as("the list of these prices").isEqualTo(shelf);
    }

    @Test
    @DisplayName("the plain bill of an order and the back office's bill need the approval too")
    void everyBill() {
        JsonNode order = parked(government, null, line(good, 1));
        String id = order.get("id").asString();
        Map<String, Object> bill = Map.of("cashSessionId", till);
        refused(by(cashier, "/pos/orders/" + id + "/invoice", bill), 403, NEEDS_PIN);
        done(by(cashier, "/pos/orders/" + id + "/invoice", approvedBy(bill, manager, PIN)));
        assertThat(approvals(id)).hasSize(1);

        String second = parked(government, null, line(good, 1)).get("id").asString();
        Who clerk = user("Clara", null, "orders:read", "orders:update", "orders:invoice");
        refused(by(clerk, "/orders/" + second + "/invoice", Map.of()), 403, NEEDS_PIN);
        String billOf = "SELECT \"invoiceId\" FROM \"Order\" WHERE id = ?";
        assertThat(jdbc.sql(billOf).param(second).query(String.class).optional()).isEmpty();
        // approved at the till, billed in the back office: the reports find it on its list
        JsonNode third = approved(regular);
        done(by(clerk, "/orders/" + third.get("id").asString() + "/invoice", Map.of()));
        String billed = jdbc.sql(billOf).param(third.get("id").asString()).query(String.class).single();
        assertThat(listOfInvoice(billed)).isEqualTo(government);
    }

    @Test
    @DisplayName("each split bill of a table on a chosen list needs the approval; a price somebody typed stays one on"
            + " the split bills and on the table it is moved to, and needs its own")
    void splitBills() {
        JsonNode onTheList = tab(government, line(good, 2));
        String bill = firstBill(onTheList);
        Map<String, Object> pay = Map.of("cashSessionId", till, "tenders", cash(8000));
        refused(by(cashier, bill, pay), 403, NEEDS_PIN);
        JsonNode paid = done(by(cashier, bill, approvedBy(pay, manager, PIN)));
        assertThat(listOfInvoice(paid.get("invoiceId").asString())).isEqualTo(government);

        String typed = firstBill(tab(null, typed(line(good, 2), 7000)));
        pay = Map.of("cashSessionId", till, "tenders", cash(7000));
        refused(by(cashier, typed, pay), 403, "This price change requires manager approval and PIN");
        done(by(cashier, typed, approvedBy(pay, manager, PIN)));

        JsonNode shared = tab(null, typed(line(good, 2), 7000));
        String from = shared.get("tableId").asString();
        String to = table();
        ok(201, "POST", "/pos/tables/" + from + "/transfer-items/" + to, Map.of("items",
                List.of(Map.of("lineId", shared.get("items").get(0).get("id").asString(), "quantity", 1))));
        for (String table : List.of(from, to)) {
            assertThat(jdbc.sql("SELECT count(*) FROM \"OrderItem\" l JOIN \"Order\" o ON o.id = l.\"orderId\" WHERE"
                    + " o.\"tableId\" = ? AND l.quantity = 1 AND l.\"originalUnitPrice\" = 9900"
                    + " AND l.\"unitPrice\" = 7000 AND l.\"priceOverrideReason\" = 'Agreed'").param(table)
                    .query(Long.class).single()).isEqualTo(1);
        }
    }

    /** Divides the table of an order in two; the route that takes the payment of the first half. */
    String firstBill(JsonNode order) {
        JsonNode state = ok(201, "POST", "/pos/tabs/" + order.get("tableId").asString() + "/split/equal",
                Map.of("count", 2));
        return "/pos/split-bills/" + state.get("bills").get(0).get("id").asString() + "/settle";
    }

    @Test
    @DisplayName("what a till without a connection writes into a sale about approvals is no approval: the sale is kept,"
            + " and nobody approved it")
    void notesOfATillAreNoApproval() {
        Map<String, Object> sale = sale(government, regular, 8000);
        sale.putAll(Map.of("amountTendered", 8000, "_priceListBy", manager.id(), "_priceOverrideBy", manager.id(),
                "_keptApproval", Map.of("approvedById", manager.id(), "kinds", List.of("price_list"))));
        String invoice = sentLater(device("android"), cashier, sale);
        assertThat(listOfInvoice(invoice)).isEqualTo(government);
        assertThat(approvals(jdbc.sql("SELECT id FROM \"Order\" WHERE \"invoiceId\" = ?").param(invoice)
                .query(String.class).single())).isEmpty();
    }
}
