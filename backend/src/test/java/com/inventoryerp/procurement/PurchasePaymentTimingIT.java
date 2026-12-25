package com.inventoryerp.procurement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * When a purchase is paid and how are two things (docs/spec/procurement.md, "Payment timing and method"): receiving
 * goods never pays the supplier, also on an order that is paid on receipt ({@code cash}); a payment is recorded when it
 * is made, on either kind of order, with its method and the account the money left. Runs in DEMO; every assertion is
 * scoped to the suppliers, orders and accounts the test created.
 */
class PurchasePaymentTimingIT extends AccountingFixtures {

    String warehouse;
    /** Receives goods; holds no till and may not pay. */
    String storekeeper;
    /** Pays suppliers; may not receive. */
    String payer;

    @BeforeAll
    void fixtures() {
        warehouse = ok(201, "POST", "/inventory/locations", Map.of("code", "PPT-" + sfx(), "name", "Payment timing "
                + sfx(), "type", "warehouse")).get("id").asString();
        storekeeper = tokenHolding(Permissions.PROCUREMENT__PURCHASE_ORDER__READ,
                Permissions.PROCUREMENT__PURCHASE_ORDER__RECEIVE);
        payer = tokenHolding(Permissions.PROCUREMENT__PURCHASE_ORDER__READ,
                Permissions.PROCUREMENT__PURCHASE_ORDER__PAY);
    }

    // ------------------------------------------------------------------ helpers

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** One order of one stock item. */
    private record Order(String id, String supplier, String product) {}

    private Order order(String paymentType, int qty, int price) {
        String supplier = demoPartner("PPT supplier", true);
        String product = demoProduct("PPT item " + sfx(), true, 0, 0);
        JsonNode po = ok(201, "POST", "/procurement/purchase-orders", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "paymentType", paymentType, "lines", List.of(Map.of("productId", product, "description",
                        "Cement", "quantity", qty, "unitPrice", price))));
        assertThat(po.get("paymentStatus").asString()).as("nothing is paid at the start").isEqualTo("not_paid");
        return new Order(po.get("id").asString(), supplier, product);
    }

    private Res keyed(String token, String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    private JsonNode receive(Order o, int qty) {
        Res r = keyed(storekeeper, "POST", "/procurement/purchase-orders/" + o.id() + "/receive", Map.of("warehouseId",
                warehouse, "lines", List.of(Map.of("productId", o.product(), "description", "Cement", "quantity", qty))));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    private Res pay(Order o, Object... fields) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i += 2) {
            body.put((String) fields[i], fields[i + 1]);
        }
        return keyed(payer, "POST", "/procurement/purchase-orders/" + o.id() + "/pay", body);
    }

    private JsonNode paid(Order o, Object... fields) {
        Res r = pay(o, fields);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    private static String message(Res r) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        JsonNode m = r.body().get("message");
        return m.isArray() ? m.get(0).asString() : m.asString();
    }

    private JsonNode detail(Order o) {
        return ok(200, "GET", "/procurement/purchase-orders/" + o.id(), null);
    }

    /** What the AP ledger owes the supplier. */
    private BigDecimal owed(Order o) {
        return jdbc.sql("SELECT coalesce(sum(\"baseCredit\" - \"baseDebit\"), 0) FROM \"JournalLine\" WHERE"
                + " \"organizationId\" = ? AND \"partnerId\" = ? AND \"accountId\" = ?").params(demoOrg, o.supplier(),
                        mapped(demoOrg, "accounts_payable")).query(BigDecimal.class).single();
    }

    /** What left the account (credit − debit). */
    private BigDecimal left(String accountId) {
        return jdbc.sql("SELECT coalesce(sum(\"baseCredit\" - \"baseDebit\"), 0) FROM \"JournalLine\" WHERE"
                + " \"organizationId\" = ? AND \"accountId\" = ?").params(demoOrg, accountId).query(BigDecimal.class)
                .single();
    }

    private String wallet(String name) {
        String code = "MM" + sfx().toUpperCase();
        return ok(201, "POST", "/accounts/cash-flow", Map.of("code", code, "name", name + " " + code, "accountType",
                "mobile_money")).get("id").asString();
    }

    private String accountName(String id) {
        return jdbc.sql("SELECT name FROM \"Account\" WHERE id = ?").param(id).query(String.class).single();
    }

    private boolean listedToPay(Order o) {
        return row(o, "&toPay=true") != null;
    }

    /** The order in the list of orders, or null when the filter leaves it out. */
    private JsonNode row(Order o, String filter) {
        for (JsonNode po : ok(200, "GET", "/procurement/purchase-orders?pageSize=200&partnerId=" + o.supplier()
                + filter, null).get("data")) {
            if (o.id().equals(po.get("id").asString())) {
                return po;
            }
        }
        return null;
    }

    /** A posted supplier bill for the goods of an order; it does not name the order. */
    private String billed(Order o, int qty, int price) {
        String bill = ok(200, "POST", "/vendor-bills", Map.of("partnerId", o.supplier(), "issueDate",
                demoToday().toString(), "lines", List.of(Map.of("productId", o.product(), "description", "Cement",
                        "quantity", qty, "unitPrice", price)))).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + bill + "/post", Map.of("override3WM", true, "overrideApproval", true));
        return bill;
    }

    private void payBill(Order o, String bill, int amount) {
        demoMoney("POST", "/supplier-payments", Map.of("partnerId", o.supplier(), "paymentDate", demoToday().toString(),
                "amount", amount, "paymentMethod", "cheque", "allocations", List.of(Map.of("documentId", bill, "amount",
                        amount))));
    }

    /**
     * What the list shows for an order: where its payment stands, and "+ Pay" with the Pay button. The filter, the tab
     * To pay and the order's own figures must say the same.
     */
    private String shown(Order o) {
        JsonNode row = row(o, "");
        String state = row.get("paymentState").asString();
        boolean toPay = row.get("toPay").asBoolean();
        for (String s : List.of("not_paid", "partial", "paid", "on_bill")) {
            assertThat(row(o, "&paymentState=" + s) != null).as("filter " + s + " on " + state)
                    .isEqualTo(s.equals(state));
        }
        assertThat(listedToPay(o)).as("tab To pay").isEqualTo(toPay);
        JsonNode figures = ok(200, "GET", "/procurement/purchase-orders/" + o.id() + "/payable", null);
        assertThat(figures.get("canPay").asBoolean()).as("Pay on the order page").isEqualTo(toPay);
        return state + (toPay ? " + Pay" : "");
    }

    private static List<String> texts(JsonNode rows, String field) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.get(field).asString()));
        return out;
    }

    // ------------------------------------------------------------------ receiving

    @Test
    @DisplayName("receiving an order that is paid on receipt needs no till and records no payment: the supplier is owed"
            + " and the order waits under To pay")
    void receivingDoesNotPay() {
        Order o = order("cash", 5, 40);
        assertThat(listedToPay(o)).as("nothing received yet").isFalse();

        assertThat(receive(o, 5).get("status").asString()).isEqualTo("received");

        JsonNode po = detail(o);
        assertThat(po.get("paymentType").asString()).isEqualTo("cash");
        assertThat(po.get("paymentStatus").asString()).isEqualTo("not_paid");
        assertThat(po.get("totalPaid").asString()).isEqualTo("0");
        assertThat(po.get("payments")).isEmpty();
        assertThat(owed(o)).isEqualByComparingTo("200");
        assertThat(listedToPay(o)).isTrue();
        JsonNode payable = ok(200, "GET", "/procurement/purchase-orders/" + o.id() + "/payable", null);
        assertThat(payable.get("canPay").asBoolean()).isTrue();
        assertThat(payable.get("payableNow").asString()).isEqualTo("200");

        // the payment is a right of its own
        assertThat(keyed(storekeeper, "POST", "/procurement/purchase-orders/" + o.id() + "/pay", Map.of("method",
                "cash")).status()).isEqualTo(403);
        assertThat(call("GET", "/procurement/purchase-orders/payment-accounts", null, storekeeper).status())
                .isEqualTo(403);
    }

    @Test
    @DisplayName("a goods receipt posted from its draft does not pay either, and is reversed while nothing is paid")
    void postedDraftDoesNotPay() {
        Order o = order("cash", 3, 100);
        String grn = ok(201, "POST", "/procurement/goods-receipts", Map.of("purchaseOrderId", o.id(), "partnerId",
                o.supplier(), "warehouseId", warehouse, "lines", List.of(Map.of("productId", o.product(), "description",
                        "Cement", "quantity", 3)))).get("id").asString();
        demoMoney("PATCH", "/procurement/goods-receipts/" + grn + "/post", null);
        assertThat(detail(o).get("payments")).isEmpty();
        assertThat(owed(o)).isEqualByComparingTo("300");

        demoMoney("PATCH", "/procurement/goods-receipts/" + grn + "/reverse", Map.of("reason", "Wrong delivery"));
        assertThat(owed(o)).isEqualByComparingTo("0");
        JsonNode po = detail(o);
        assertThat(po.get("status").asString()).isEqualTo("active");
        assertThat(po.get("paymentStatus").asString()).isEqualTo("not_paid");
        assertThat(listedToPay(o)).isFalse();
    }

    // ------------------------------------------------------------------ paying

    @Test
    @DisplayName("mobile money leaves the wallet it names; the payment keeps its method and account")
    void mobileMoney() {
        String mtn = wallet("MTN wallet");
        String airtel = wallet("Airtel wallet");
        Order o = order("cash", 2, 150);
        receive(o, 2);

        String bank = freshBankAccount();
        assertThat(message(pay(o, "method", "mobile_money", "accountId", bank))).isEqualTo("Account "
                + accountName(bank) + " is not a mobile money account");
        assertThat(message(pay(o, "method", "card"))).isEqualTo(
                "method must be one of the following values: cash, bank, mobile_money, cheque");
        assertThat(owed(o)).as("a refused payment leaves nothing behind").isEqualByComparingTo("300");
        assertThat(detail(o).get("payments")).isEmpty();

        JsonNode payment = paid(o, "method", "mobile_money", "accountId", mtn, "reference", "MM-778812");
        assertThat(payment.get("method").asString()).isEqualTo("mobile_money");
        assertThat(payment.get("accountId").asString()).isEqualTo(mtn);
        assertThat(left(mtn)).isEqualByComparingTo("300");
        assertThat(left(airtel)).isEqualByComparingTo("0");
        assertThat(owed(o)).isEqualByComparingTo("0");

        JsonNode po = detail(o);
        assertThat(po.get("paymentStatus").asString()).isEqualTo("paid");
        assertThat(po.get("payments")).hasSize(1);
        assertThat(po.get("payments").get(0).get("method").asString()).isEqualTo("mobile_money");
        assertThat(po.get("payments").get(0).get("accountName").asString()).isEqualTo(accountName(mtn));
        assertThat(listedToPay(o)).isFalse();
        assertThat(message(pay(o, "method", "mobile_money", "accountId", mtn))).isEqualTo(
                "This purchase order is already fully paid");
    }

    @Test
    @DisplayName("an order to be paid later takes the same methods, in parts: cheque from a named bank, then a transfer")
    void chequeThenTransfer() {
        String bank = freshBankAccount();
        Order o = order("credit", 4, 100);
        receive(o, 4);

        // a cheque needs no verified supplier account; a transfer does (purchase readiness H7)
        paid(o, "amount", 150, "method", "cheque", "accountId", bank, "reference", "000451");
        assertThat(left(bank)).isEqualByComparingTo("150");
        assertThat(detail(o).get("paymentStatus").asString()).isEqualTo("partial");
        assertThat(listedToPay(o)).as("part of it is still to pay").isTrue();

        assertThat(message(pay(o, "method", "bank", "accountId", bank))).startsWith(
                "A bank transfer to a supplier must name one of the supplier's verified bank accounts");
        BigDecimal defaultBank = left(mapped(demoOrg, "default_bank"));
        paid(o, "method", "bank", "supplierBankAccountId", verifiedSupplierBankAccount(o.supplier()));
        assertThat(left(mapped(demoOrg, "default_bank")).subtract(defaultBank)).as("no account named: the mapped one")
                .isEqualByComparingTo("250");
        assertThat(left(bank)).isEqualByComparingTo("150");

        JsonNode po = detail(o);
        assertThat(po.get("paymentStatus").asString()).isEqualTo("paid");
        assertThat(texts(po.get("payments"), "method")).containsExactly("cheque", "bank");
        assertThat(po.get("payments").get(1).get("accountId").asString()).isEqualTo(mapped(demoOrg, "default_bank"));
        assertThat(owed(o)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("an order delivered in parts is paid delivery by delivery and comes back under To pay with the next")
    void partialDeliveries() {
        String mtn = wallet("MTN wallet");
        Order o = order("cash", 10, 10);
        assertThat(message(pay(o, "method", "mobile_money", "accountId", mtn))).startsWith(
                "Nothing has been received on this purchase order yet");

        assertThat(receive(o, 4).get("status").asString()).isEqualTo("partially_received");
        assertThat(message(pay(o, "amount", 41, "method", "mobile_money", "accountId", mtn))).isEqualTo(
                "Payment of 41 exceeds remaining balance of 40");
        paid(o, "method", "mobile_money", "accountId", mtn);
        assertThat(detail(o).get("paymentStatus").asString()).isEqualTo("partial");
        assertThat(listedToPay(o)).as("what was delivered is paid").isFalse();

        receive(o, 6);
        assertThat(listedToPay(o)).isTrue();
        paid(o, "method", "mobile_money", "accountId", mtn);
        assertThat(detail(o).get("paymentStatus").asString()).isEqualTo("paid");
        assertThat(left(mtn)).isEqualByComparingTo("100");
        assertThat(owed(o)).isEqualByComparingTo("0");
        assertThat(listedToPay(o)).isFalse();
    }

    @Test
    @DisplayName("the supplier's invoice for an order paid on receipt is born paid: invoice and payment are linked")
    void invoiceOfAPaidOrder() {
        Order o = order("cash", 2, 75);
        receive(o, 2);
        paid(o, "method", "mobile_money", "accountId", wallet("MTN wallet"));

        String bill = ok(200, "POST", "/vendor-bills", Map.of("partnerId", o.supplier(), "issueDate",
                demoToday().toString(), "lines", List.of(Map.of("productId", o.product(), "description", "Cement",
                        "quantity", 2, "unitPrice", 75)))).get("id").asString();
        JsonNode posted = ok(200, "POST", "/vendor-bills/" + bill + "/post", Map.of("override3WM", true,
                "overrideApproval", true));
        assertThat(new BigDecimal(posted.get("amountResidual").asString())).isEqualByComparingTo("0");
        assertThat(posted.get("paymentStatus").asString()).isEqualTo("paid");
        assertThat(owed(o)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("the order shows the bill that took its goods over, also a bill that does not name the order")
    void orderShowsItsBill() {
        Order o = order("cash", 2, 80);
        receive(o, 2);
        String bill = ok(200, "POST", "/vendor-bills", Map.of("partnerId", o.supplier(), "issueDate",
                demoToday().toString(), "lines", List.of(Map.of("productId", o.product(), "description", "Cement",
                        "quantity", 2, "unitPrice", 80)))).get("id").asString();
        assertThat(bills(o)).as("a draft that names no order").isEmpty();

        ok(200, "POST", "/vendor-bills/" + bill + "/post", Map.of("override3WM", true, "overrideApproval", true));
        assertThat(bills(o)).hasSize(1);
        assertThat(bills(o).get(0).get("id").asString()).isEqualTo(bill);
        assertThat(new BigDecimal(bills(o).get(0).get("amountResidual").asString())).isEqualByComparingTo("160");
        assertThat(message(pay(o, "method", "mobile_money", "accountId", wallet("MTN wallet")))).contains(
                "pay the supplier bill instead");

        ok(200, "POST", "/vendor-bills/" + bill + "/cancel", Map.of("reason", "Raised in error"));
        assertThat(bills(o)).as("a voided bill gives the goods back to the order").isEmpty();
    }

    @Test
    @DisplayName("a service is paid on the supplier bill: the order says so, and what stays payable on the order is the goods")
    void servicesArePaidOnTheBill() {
        String supplier = demoPartner("PPT supplier", true);
        String goods = demoProduct("PPT item " + sfx(), true, 0, 0);
        String haulage = demoProduct("PPT haulage " + sfx(), false, 0, 0);
        jdbc.sql("UPDATE \"Product\" SET \"productType\" = 'service' WHERE id = ?").param(haulage).update();

        String serviceOnly = mixedOrder(supplier, Map.of(haulage, 50));
        JsonNode figures = ok(200, "GET", "/procurement/purchase-orders/" + serviceOnly + "/payable", null);
        assertThat(new BigDecimal(figures.get("billOnly").asString())).isEqualByComparingTo("50");
        assertThat(new BigDecimal(figures.get("received").asString())).isEqualByComparingTo("0");
        assertThat(figures.get("canPay").asBoolean()).isFalse();
        String refusal = "Services and items not kept in stock are paid on the supplier bill";
        assertThat(figures.get("message").asString()).startsWith(refusal);
        Order o = new Order(serviceOnly, supplier, haulage);
        assertThat(message(pay(o, "method", "mobile_money", "accountId", wallet("MTN wallet")))).startsWith(refusal);

        String both = mixedOrder(supplier, Map.of(goods, 70, haulage, 50));
        JsonNode mixed = ok(200, "GET", "/procurement/purchase-orders/" + both + "/payable", null);
        assertThat(new BigDecimal(mixed.get("payableNow").asString())).isEqualByComparingTo("70");
        assertThat(new BigDecimal(mixed.get("billOnly").asString())).isEqualByComparingTo("50");
        assertThat(mixed.get("canPay").asBoolean()).isTrue();
    }

    // ------------------------------------------------------------------ the list of orders

    @Test
    @DisplayName("the list: an order a supplier bill took over is on the bill and offers no payment, and is paid once"
            + " the bill is; the recorded payment status stays as it is")
    void listFollowsTheBill() {
        Order o = order("credit", 4, 100);
        assertThat(shown(o)).isEqualTo("not_paid");
        receive(o, 4);
        assertThat(shown(o)).isEqualTo("not_paid + Pay");

        String bill = billed(o, 4, 100);
        assertThat(shown(o)).isEqualTo("on_bill");
        payBill(o, bill, 150);
        assertThat(shown(o)).as("part of the bill is paid").isEqualTo("on_bill");
        payBill(o, bill, 250);
        assertThat(shown(o)).isEqualTo("paid");
        assertThat(detail(o).get("paymentStatus").asString()).isEqualTo("not_paid");
        assertThat(row(o, "&paymentStatus=not_paid")).as("the filter on the recorded status is unchanged").isNotNull();
    }

    @Test
    @DisplayName("the list: what no bill took over stays payable on the order, and a voided bill gives its part back")
    void listKeepsTheUnbilledRest() {
        Order o = order("cash", 4, 100);
        receive(o, 4);
        billed(o, 1, 100);
        assertThat(shown(o)).as("three of four are not billed").isEqualTo("not_paid + Pay");
        paid(o, "amount", 100, "method", "mobile_money", "accountId", wallet("MTN wallet"));
        assertThat(shown(o)).isEqualTo("partial + Pay");

        String rest = billed(o, 3, 100);
        assertThat(shown(o)).as("the bills took over what was paid too").isEqualTo("on_bill");
        ok(200, "POST", "/vendor-bills/" + rest + "/cancel", Map.of("reason", "Raised in error"));
        assertThat(shown(o)).isEqualTo("partial + Pay");
    }

    @Test
    @DisplayName("the list: a partly delivered order is not settled by the bill of its first delivery; a short-closed"
            + " one is paid when its delivery is")
    void listOfPartDeliveries() {
        Order o = order("cash", 4, 100);
        receive(o, 2);
        assertThat(shown(o)).isEqualTo("not_paid + Pay");
        billed(o, 2, 100);
        assertThat(shown(o)).as("the rest is still to come").isEqualTo("not_paid");
        receive(o, 2);
        assertThat(shown(o)).isEqualTo("not_paid + Pay");

        Order closed = order("credit", 4, 100);
        receive(closed, 2);
        paid(closed, "method", "mobile_money", "accountId", wallet("MTN wallet"));
        assertThat(shown(closed)).isEqualTo("partial");
        demoMoney("POST", "/procurement/purchase-orders/" + closed.id() + "/short-close", Map.of("reason", "Sold out"));
        assertThat(shown(closed)).isEqualTo("paid");
    }

    @Test
    @DisplayName("the list: received services are on the supplier bill, also when the goods of the order are paid")
    void listOfServices() {
        String supplier = demoPartner("PPT supplier", true);
        String goods = demoProduct("PPT item " + sfx(), true, 0, 0);
        String haulage = demoProduct("PPT haulage " + sfx(), false, 0, 0);
        assertThat(shown(new Order(mixedOrder(supplier, Map.of(haulage, 50)), supplier, haulage))).isEqualTo("on_bill");

        Order both = new Order(mixedOrder(supplier, Map.of(goods, 70, haulage, 50)), supplier, goods);
        assertThat(shown(both)).isEqualTo("not_paid + Pay");
        paid(both, "method", "mobile_money", "accountId", wallet("MTN wallet"));
        assertThat(shown(both)).isEqualTo("on_bill");
    }

    /** A cash order of one unit of each product at its price, received in full. */
    private String mixedOrder(String supplier, Map<String, Integer> prices) {
        String id = ok(201, "POST", "/procurement/purchase-orders", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "paymentType", "cash", "lines", prices.entrySet().stream().map(e -> Map.of("productId",
                        e.getKey(), "description", "Line", "quantity", 1, "unitPrice", e.getValue())).toList()))
                .get("id").asString();
        Res r = keyed(storekeeper, "POST", "/procurement/purchase-orders/" + id + "/receive", Map.of("warehouseId",
                warehouse, "lines", prices.keySet().stream().map(p -> Map.of("productId", p, "description", "Line",
                        "quantity", 1)).toList()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return id;
    }

    private JsonNode bills(Order o) {
        return ok(200, "GET", "/procurement/purchase-orders/" + o.id() + "/lifecycle", null).get("bills");
    }

    @Test
    @DisplayName("a suspended supplier is not paid for an order that is paid on receipt either")
    void suspendedSupplier() {
        Order o = order("cash", 1, 90);
        receive(o, 1);
        ok(200, "PUT", "/procurement/suppliers/" + o.supplier() + "/profile", Map.of("riskClass", "low"));
        ok(200, "POST", "/procurement/suppliers/" + o.supplier() + "/profile/suspend", Map.of("reason", "Quality"));
        assertThat(message(pay(o, "method", "mobile_money", "accountId", wallet("MTN wallet")))).contains(
                "is suspended (Quality)");
        assertThat(owed(o)).isEqualByComparingTo("90");
    }

    @Test
    @DisplayName("the database holds the payments of every order to its total, whatever its payment type")
    void neverMoreThanTheOrder() {
        for (String type : List.of("cash", "credit")) {
            Order o = order(type, 1, 60);
            assertThatThrownBy(() -> jdbc.sql("INSERT INTO \"PurchasePayment\" (id, \"organizationId\","
                    + " \"purchaseOrderId\", amount, \"paidAt\", \"updatedAt\") VALUES (?, ?, ?, 61, now(), now())")
                    .params(UUID.randomUUID().toString(), demoOrg, o.id()).update()).as(type)
                    .hasMessageContaining("exceeds purchase order total");
        }
    }

    @Test
    @DisplayName("the Pay screen offers bank accounts and wallets the payment accepts, the mapped bank marked; no drawer")
    void paymentAccounts() {
        String mtn = wallet("MTN wallet");
        String bank = freshBankAccount();
        Res r = call("GET", "/procurement/purchase-orders/payment-accounts", null, payer);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        r.body().forEach(a -> byId.put(a.get("id").asString(), a));
        assertThat(byId.get(mtn).get("accountType").asString()).isEqualTo("mobile_money");
        assertThat(byId.get(bank).get("accountType").asString()).isEqualTo("bank");
        assertThat(byId.get(bank).get("isDefault").asBoolean()).isFalse();
        assertThat(byId.get(mapped(demoOrg, "default_bank")).get("isDefault").asBoolean()).isTrue();
        assertThat(byId).doesNotContainKey(mapped(demoOrg, "default_cash"));
        assertThat(texts(r.body(), "accountType")).containsOnly("bank", "mobile_money");
    }
}
