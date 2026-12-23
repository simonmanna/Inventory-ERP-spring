package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.BusinessZone;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * Direct sales (V852, docs/spec/sales-direct.md): one call registers the sale — confirm, invoice + post, receipts,
 * delivery — through the sales order's own services, and the direct-sale settings decide approvals and credit.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DirectSaleIT extends SaleTestBase {

    private static final String PATH = "/sales/direct-sales";

    @AfterEach
    void defaults() {
        ok(200, "PUT", "/sales/settings", Map.of("directSaleApproval", "wait", "directSaleCreditLimit", "wait",
                "directSaleDeliverLater", true, "orderApprovalAmount", 0, "cashBypassesCredit", true));
    }

    private final Map<String, String> modes = new LinkedHashMap<>();

    /** A cash and a mobile-money payment mode of this class (DEMO may hold none). */
    @BeforeAll
    void paymentModes() {
        for (String kind : List.of("cash", "mobile_money")) {
            String[] acc = new String[1];
            inTenant(() -> acc[0] = accounts.ensureByCode("10" + rnd(), "DS " + kind + " " + sfx, kind, null));
            Res created = as("POST", "/accounts/pos-payment-methods", Map.of("code", "DS" + rnd(), "label", "DS "
                    + kind + " " + sfx, "kind", kind, "accountId", acc[0]));
            assertThat(created.status()).as(created.raw().body()).isEqualTo(201);
            modes.put(kind, created.body().get("id").asString());
        }
    }

    private String mode(String kind) {
        return modes.get(kind);
    }

    private Map<String, Object> body(String customer, String paymentMode, int qty, List<Map<String, Object>> tenders) {
        Map<String, Object> b = orderBody(branch, customer, goods, qty);
        b.put("locationId", location);
        b.put("paymentMode", paymentMode);
        if (tenders != null) {
            b.put("tenders", tenders);
        }
        return b;
    }

    private static Map<String, Object> tender(String modeId, int amount) {
        return Map.of("paymentModeId", modeId, "amount", amount);
    }

    private Res register(Map<String, Object> b) {
        return call("POST", PATH, b, key(adminToken));
    }

    private JsonNode registered(Map<String, Object> b) {
        Res r = register(b);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body();
    }

    private Map<String, Object> invoice(String id) {
        return jdbc.sql("SELECT status::text AS status, \"paymentStatus\"::text AS \"paymentStatus\", \"amountResidual\","
                + " \"dueDate\"::date AS due, \"paymentMode\" FROM \"Document\" WHERE id = ?").param(id).query().singleRow();
    }

    private BigDecimal onHand(String product) {
        return jdbc.sql("SELECT COALESCE(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ? AND"
                + " \"locationId\" = ?").params(product, location).query(BigDecimal.class).single();
    }

    @Test
    @DisplayName("cash sale with split tenders: confirmed, delivered, invoiced, posted and paid in one call; change"
            + " comes out of the cash")
    void cashSplitTenders() {
        BigDecimal before = onHand(goods);
        String c = customer();
        // 2 × 100 + VAT 18 % = 236; 100 mobile money + 200 cash → 64 change
        JsonNode s = registered(body(c, "cash", 2, List.of(tender(mode("mobile_money"), 100),
                tender(mode("cash"), 200))));
        assertThat(s.get("number").asString()).startsWith("DS-");
        assertThat(s.get("saleType").asString()).isEqualTo("direct");
        assertThat(s.get("directSale").get("stage").asString()).isEqualTo("done");
        assertThat(s.get("directSale").get("change").decimalValue()).isEqualByComparingTo("64");
        BigDecimal received = BigDecimal.ZERO;
        for (JsonNode r : s.get("directSale").get("receipts")) {
            received = received.add(r.get("amount").decimalValue());
        }
        assertThat(received).isEqualByComparingTo("236");
        Map<String, Object> inv = invoice(s.get("directSale").get("invoiceId").asString());
        assertThat(inv.get("status")).isEqualTo("paid");
        assertThat((BigDecimal) inv.get("amountResidual")).isEqualByComparingTo("0");
        assertThat(inv.get("paymentMode")).isEqualTo("cash");
        JsonNode sale = sale(s.get("id").asString());
        assertThat(sale.get("status").asString()).isEqualTo("done");
        assertThat(sale.get("deliveryStatus").asString()).isEqualTo("full");
        assertThat(onHand(goods)).isEqualByComparingTo(before.subtract(new BigDecimal("2")));
        // the report center and the reporting views call it a direct sale (not "Direct invoice")
        String day = "from=" + LocalDate.now().minusDays(1) + "&to=" + LocalDate.now().plusDays(1);
        JsonNode reg = ok(200, "GET", "/sales/report-center/run/invoice-register?" + day + "&partnerId=" + c, null).get("rows");
        assertThat(reg.size()).isEqualTo(1);
        assertThat(reg.get(0).get("channel").asString()).isEqualTo("direct_sale");
        List<String> viewChannels = new java.util.ArrayList<>();
        inTenant(() -> viewChannels.addAll(jdbc.sql("SELECT DISTINCT channel FROM reporting.sales_register WHERE \"partnerId\" = ?")
                .param(c).query(String.class).list()));
        assertThat(viewChannels).containsExactly("direct_sale");
        // the books: nothing owed, the receivable sub-ledger ties to the control account
        assertThat(ledger.balance("accounts_receivable", c)).isEqualByComparingTo("0");
        ledger.receivableTiesOut(c);
    }

    @Test
    @DisplayName("a cash sale not paid in full, or with change from a non-cash tender, keeps nothing")
    void cashTendersChecked() {
        String c = customer();
        Res short1 = register(body(c, "cash", 2, List.of(tender(mode("cash"), 100))));
        assertThat(short1.status()).isEqualTo(400);
        assertThat(message(short1)).isEqualTo("A cash sale is paid in full: 100.00 of 236.00 tendered");
        Res over = register(body(c, "cash", 2, List.of(tender(mode("mobile_money"), 300))));
        assertThat(over.status()).isEqualTo(400);
        assertThat(message(over)).startsWith("Only cash can be given back as change");
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE \"partnerId\" = ?", c)).isZero();
    }

    @Test
    @DisplayName("credit sale: invoice posted unpaid with the payment term's due date; an optional part payment")
    void creditSale() {
        String term = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PaymentTerm\" (id, \"organizationId\", code, name, method, \"netDays\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, 'net_days', 30, now())").params(term, demoOrg, "DS30-" + sfx, "30 Days DS " + sfx)
                .update();
        String c = customer();
        Map<String, Object> b = body(c, "credit", 1, List.of(tender(mode("cash"), 50)));
        b.put("paymentTermId", term);
        JsonNode s = registered(b);
        assertThat(s.get("directSale").get("stage").asString()).isEqualTo("done");
        Map<String, Object> inv = invoice(s.get("directSale").get("invoiceId").asString());
        assertThat(inv.get("status")).isEqualTo("posted");
        assertThat((BigDecimal) inv.get("amountResidual")).isEqualByComparingTo("68");
        assertThat(inv.get("due").toString()).isEqualTo(LocalDate.now(BusinessZone.get()).plusDays(30).toString());
        assertThat(ledger.balance("accounts_receivable", c)).isEqualByComparingTo("68");
        ledger.receivableTiesOut(c);
        Res over = register(body(customer(), "credit", 1, List.of(tender(mode("cash"), 200))));
        assertThat(message(over)).isEqualTo("A credit sale cannot be paid more than its total (118.00)");
    }

    @Test
    @DisplayName("deliver later: invoiced and paid now, goods stay in stock until a normal delivery")
    void deliverLater() {
        BigDecimal before = onHand(goods);
        Map<String, Object> b = body(customer(), "cash", 1, List.of(tender(mode("cash"), 118)));
        b.put("deliverLater", true);
        JsonNode s = registered(b);
        assertThat(s.get("directSale").get("stage").asString()).isEqualTo("to_deliver");
        assertThat(sale(s.get("id").asString()).get("deliveryStatus").asString()).isEqualTo("none");
        assertThat(onHand(goods)).isEqualByComparingTo(before);
        ok(200, "PUT", "/sales/settings", Map.of("directSaleDeliverLater", false));
        Res off = register(b);
        assertThat(message(off)).isEqualTo("Deliver later is switched off for direct sales");
    }

    @Test
    @DisplayName("approval settings: refuse keeps nothing, wait saves it awaiting approval, skip registers it")
    void approvalSettings() {
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 100, "directSaleApproval", "refuse"));
        String c = customer();
        Res refused = register(body(c, "cash", 1, List.of(tender(mode("cash"), 118))));
        assertThat(refused.status()).isEqualTo(400);
        assertThat(message(refused)).startsWith("This sale needs approval and cannot be registered: Total exceeds");
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE \"partnerId\" = ?", c)).isZero();

        ok(200, "PUT", "/sales/settings", Map.of("directSaleApproval", "wait"));
        JsonNode waiting = registered(body(c, "cash", 1, List.of(tender(mode("cash"), 118))));
        assertThat(waiting.get("directSale").get("stage").asString()).isEqualTo("awaiting_approval");
        assertThat(count("SELECT count(*) FROM \"SalesInvoiceLink\" WHERE \"orderId\" = ?", waiting.get("id").asString()))
                .isZero();

        ok(200, "PUT", "/sales/settings", Map.of("directSaleApproval", "skip"));
        JsonNode skipped = registered(body(c, "cash", 1, List.of(tender(mode("cash"), 118))));
        assertThat(skipped.get("directSale").get("stage").asString()).isEqualTo("done");
    }

    @Test
    @DisplayName("an approved cash sale is completed with its tenders; a second completion is refused")
    void completeAfterApproval() {
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 100, "directSaleApproval", "wait",
                "allowSelfApproval", true));
        JsonNode waiting = registered(body(customer(), "cash", 1, List.of(tender(mode("cash"), 118))));
        String id = waiting.get("id").asString();
        Res approved = call("POST", "/sales/orders/" + id + "/approve", Map.of(), key(adminToken));
        assertThat(approved.status()).as(approved.raw().body()).isEqualTo(200);
        assertThat(sale(id).get("status").asString()).isEqualTo("confirmed");
        JsonNode done = money(PATH + "/" + id + "/complete", Map.of("tenders", List.of(tender(mode("cash"), 118))));
        assertThat(done.get("directSale").get("stage").asString()).isEqualTo("done");
        Res again = call("POST", PATH + "/" + id + "/complete", Map.of("tenders", List.of(tender(mode("cash"), 118))),
                key(adminToken));
        assertThat(again.status()).isEqualTo(400);
        assertThat(message(again)).contains("cannot be completed");
        ok(200, "PUT", "/sales/settings", Map.of("allowSelfApproval", false));
    }

    private BigDecimal quotedTotal;

    /** A quotation of 1 × 100, approved within policy and converted into a direct sale at the quoted total. */
    private JsonNode quotedSale(String customer) {
        JsonNode quote = ok(201, "POST", "/sales/quotations", Map.of("partnerId", customer, "branchId", branch, "lines",
                List.of(Map.of("productId", goods, "quantity", 1, "unitPrice", 100))));
        String qid = quote.get("id").asString();
        quotedTotal = quote.get("total").decimalValue();
        ok(200, "POST", "/sales/quotations/" + qid + "/submit", null);
        return ok(200, "POST", "/sales/quotations/" + qid + "/convert", Map.of("target", "direct_sale", "locationId",
                location));
    }

    @Test
    @DisplayName("a quotation converts into a draft direct sale, completed with its payment and delivery details")
    void fromQuotation() {
        BigDecimal before = onHand(goods);
        String receiver = "Okello James " + UUID.randomUUID(); // counted below; unique on a reused database
        JsonNode converted = quotedSale(customer());
        assertThat(converted.get("status").asString()).isEqualTo("converted");
        assertThat(converted.get("convertedType").asString()).isEqualTo("sales_order");
        assertThat(converted.get("converted").get("type").asString()).isEqualTo("direct_sale");
        String id = converted.get("converted").get("id").asString();
        JsonNode draft = sale(id);
        assertThat(draft.get("saleType").asString()).isEqualTo("direct");
        assertThat(draft.get("number").asString()).startsWith("DS-");
        assertThat(draft.get("status").asString()).isEqualTo("draft");
        assertThat(draft.get("paymentMode").asString()).isEqualTo("cash");
        assertThat(draft.get("total").decimalValue()).isEqualByComparingTo(quotedTotal);
        assertThat(draft.get("lines").get(0).get("priceSource").asString()).isEqualTo("quotation");
        // a short payment keeps the draft as it was
        Res refused = call("POST", PATH + "/" + id + "/complete", Map.of("tenders", List.of(tender(mode("cash"), 10)),
                "handover", Map.of("receivedBy", "Nobody")), key(adminToken));
        assertThat(refused.status()).isEqualTo(400);
        assertThat(message(refused)).isEqualTo("A cash sale is paid in full: 10.00 of "
                + quotedTotal.setScale(2) + " tendered");
        assertThat(sale(id).get("status").asString()).isEqualTo("draft");

        JsonNode done = money(PATH + "/" + id + "/complete", Map.of("tenders", List.of(tender(mode("cash"),
                quotedTotal.intValueExact() + 2)), "handover", Map.of("method", "pickup", "receivedBy", receiver)));
        assertThat(done.get("directSale").get("stage").asString()).isEqualTo("done");
        assertThat(done.get("directSale").get("change").decimalValue()).isEqualByComparingTo("2");
        assertThat(invoice(done.get("directSale").get("invoiceId").asString()).get("status")).isEqualTo("paid");
        assertThat(onHand(goods)).isEqualByComparingTo(before.subtract(BigDecimal.ONE));
        assertThat(count("SELECT count(*) FROM \"FleetProofOfDelivery\" WHERE \"receiverName\" = ?", receiver))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a converted sale that needs approval is sent for approval when it is completed")
    void fromQuotationNeedsApproval() {
        String id = quotedSale(customer()).get("converted").get("id").asString();
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 50, "directSaleApproval", "refuse"));
        Map<String, Object> pay = Map.of("tenders", List.of(tender(mode("cash"), 118)));
        Res refused = call("POST", PATH + "/" + id + "/complete", pay, key(adminToken));
        assertThat(message(refused)).startsWith("This sale needs approval and cannot be registered");
        ok(200, "PUT", "/sales/settings", Map.of("directSaleApproval", "wait"));
        assertThat(money(PATH + "/" + id + "/complete", pay).get("directSale").get("stage").asString())
                .isEqualTo("awaiting_approval");
        assertThat(message(call("POST", PATH + "/" + id + "/complete", pay, key(adminToken))))
                .isEqualTo("This sale is waiting for approval");
    }

    @Test
    @DisplayName("deliver later keeps the delivery details given with the sale as its delivery plan")
    void deliveryDetails() {
        Map<String, Object> b = body(customer(), "cash", 1, List.of(tender(mode("cash"), 118)));
        b.put("deliverLater", true);
        b.put("handover", Map.of("method", "delivery", "address", "Plot 12, Industrial Area", "contactName", "Sarah",
                "contactPhone", "0700000000", "scheduledDate", "2030-01-15", "status", "delivered"));
        JsonNode s = registered(b);
        assertThat(s.get("directSale").get("stage").asString()).isEqualTo("to_deliver");
        JsonNode plan = ok(200, "GET", "/sales/orders/" + s.get("id").asString() + "/handover", null);
        assertThat(plan.get("method").asString()).isEqualTo("delivery");
        assertThat(plan.get("address").asString()).isEqualTo("Plot 12, Industrial Area");
        assertThat(plan.get("scheduledDate").asString()).isEqualTo("2030-01-15");
        assertThat(plan.get("status").asString()).isEqualTo("pending"); // never claimed by the form
        assertThat(sale(s.get("id").asString()).get("deliveryMethod").asString()).isEqualTo("delivery");
        b.put("handover", Map.of("method", "drone"));
        assertThat(message(register(b))).startsWith("method must be one of");
    }

    @Test
    @DisplayName("credit limit settings: refuse keeps nothing, allow registers the sale without a hold")
    void creditLimitSettings() {
        String c = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"creditLimit\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, true, 50, now())").params(c, demoOrg, "DSC-" + sfx, "Tight credit "
                        + sfx).update();
        ok(200, "PUT", "/sales/settings", Map.of("directSaleCreditLimit", "refuse"));
        Res refused = register(body(c, "credit", 1, null));
        assertThat(refused.status()).isEqualTo(400);
        assertThat(message(refused)).startsWith("This sale exceeds the customer's credit");
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE \"partnerId\" = ?", c)).isZero();

        ok(200, "PUT", "/sales/settings", Map.of("directSaleCreditLimit", "allow"));
        JsonNode allowed = registered(body(c, "credit", 1, null));
        assertThat(allowed.get("directSale").get("stage").asString()).isEqualTo("done");
        assertThat(sale(allowed.get("id").asString()).get("onHold").asBoolean()).isFalse();
    }

    /** A customer with a credit limit. */
    private String limited(int limit) {
        String c = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"creditLimit\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, now())").params(c, demoOrg, "DSL-" + rnd(), "Limited "
                        + c.substring(0, 8), limit).update();
        return c;
    }

    /** A cashier: not the administrator, who then may decide the credit request. */
    private String cashier() {
        return user("ds-cashier-" + rnd(), branch, "sales:order:read", "sales:order:write", "sales:order:confirm",
                "sales:invoice:create", "payment:create");
    }

    private JsonNode registeredBy(String token, Map<String, Object> b) {
        Res r = call("POST", PATH, b, key(token));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body();
    }

    private String creditRequestOf(String saleId) {
        JsonNode rows = ok(200, "GET", "/sales/credit-requests?status=pending&orderId=" + saleId, null);
        assertThat(rows.size()).isEqualTo(1);
        return rows.get(0).get("id").asString();
    }

    @Test
    @DisplayName("a part payment given before an approval is kept with the sale and received when it is approved")
    void partPaymentSurvivesApproval() {
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 100));
        String c = customer();
        JsonNode waiting = registeredBy(cashier(), body(c, "credit", 1, List.of(tender(mode("cash"), 50))));
        String id = waiting.get("id").asString();
        assertThat(waiting.get("directSale").get("stage").asString()).isEqualTo("awaiting_approval");
        JsonNode kept = sale(id).get("plannedTenders").get("tenders");
        assertThat(kept.size()).isEqualTo(1);
        assertThat(new BigDecimal(kept.get(0).get("amount").asString())).isEqualByComparingTo("50");
        // nothing is received before the approval
        assertThat(count("SELECT count(*) FROM \"Payment\" WHERE \"partnerId\" = ?", c)).isZero();
        Res approved = call("POST", "/sales/orders/" + id + "/approve", Map.of(), key(adminToken));
        assertThat(approved.status()).as(approved.raw().body()).isEqualTo(200);
        JsonNode done = sale(id);
        assertThat(done.get("status").asString()).isEqualTo("done");
        assertThat(done.get("paymentStatus").asString()).isEqualTo("partially_paid");
        assertThat(done.get("plannedTenders").isNull()).isTrue();
        assertThat(count("SELECT count(*) FROM \"Payment\" WHERE \"partnerId\" = ?", c)).isEqualTo(1);
        assertThat(ledger.balance("accounts_receivable", c)).isEqualByComparingTo("68");
        ledger.receivableTiesOut(c);
    }

    @Test
    @DisplayName("a cash sale approved later is completed with the payment kept, or with another one")
    void keptCashPayment() {
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 100));
        String c = customer();
        String id = registeredBy(cashier(), body(c, "cash", 1, List.of(tender(mode("mobile_money"), 100),
                tender(mode("cash"), 20)))).get("id").asString();
        money("/sales/orders/" + id + "/approve", Map.of());
        assertThat(sale(id).get("status").asString()).isEqualTo("confirmed"); // a cash sale waits for the cashier
        JsonNode done = money(PATH + "/" + id + "/complete", Map.of());
        assertThat(done.get("directSale").get("stage").asString()).isEqualTo("done");
        assertThat(done.get("directSale").get("receipts").size()).isEqualTo(2);
        assertThat(done.get("directSale").get("change").decimalValue()).isEqualByComparingTo("2");
        assertThat(ledger.balance("accounts_receivable", c)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("the credit limit counts what stays on credit; a sale over it shows its credit request and keeps its"
            + " part payment")
    void creditLimitCountsPartPayment() {
        // 118 with 70 paid leaves 48, within the limit of 50
        JsonNode within = registered(body(limited(50), "credit", 1, List.of(tender(mode("cash"), 70))));
        assertThat(within.get("directSale").get("stage").asString()).isEqualTo("done");
        // 60 paid leaves 58: over it
        String c = limited(50);
        JsonNode over = registeredBy(cashier(), body(c, "credit", 1, List.of(tender(mode("cash"), 60))));
        String id = over.get("id").asString();
        assertThat(over.get("directSale").get("stage").asString()).isEqualTo("awaiting_credit_approval");
        JsonNode draft = sale(id);
        assertThat(draft.get("creditRequest").get("status").asString()).isEqualTo("pending");
        assertThat(draft.get("creditRequest").get("amount").decimalValue()).isEqualByComparingTo("58");
        JsonNode listed = ok(200, "GET", "/sales/orders?saleType=direct&partnerId=" + c, null).get("data").get(0);
        assertThat(listed.get("creditRequestPending").asBoolean()).isTrue();
        ok(200, "POST", "/sales/credit-requests/" + creditRequestOf(id) + "/approve", Map.of("comment", "ok"));
        JsonNode done = sale(id);
        assertThat(done.get("status").asString()).isEqualTo("done");
        assertThat(done.get("creditRequestPending").asBoolean()).isFalse();
        assertThat(ledger.balance("accounts_receivable", c)).isEqualByComparingTo("58");
        ledger.receivableTiesOut(c);
    }

    @Test
    @DisplayName("a rejected credit request shows on the draft; paying more then completes the sale, paying less than"
            + " its credit was checked with is refused")
    void creditRejectedThenPaid() {
        String c = limited(50);
        String id = registeredBy(cashier(), body(c, "credit", 1, List.of(tender(mode("cash"), 60)))).get("id").asString();
        ok(200, "POST", "/sales/credit-requests/" + creditRequestOf(id) + "/reject", Map.of("comment", "Too exposed"));
        JsonNode rejected = sale(id).get("creditRequest");
        assertThat(rejected.get("status").asString()).isEqualTo("rejected");
        assertThat(rejected.get("decisionComment").asString()).isEqualTo("Too exposed");
        JsonNode done = money(PATH + "/" + id + "/complete", Map.of("tenders", List.of(tender(mode("cash"), 70))));
        assertThat(done.get("directSale").get("stage").asString()).isEqualTo("done");

        // confirmed on the credit its kept payment leaves: dropping that payment asks for more credit
        String d = limited(50);
        String other = registeredBy(cashier(), body(d, "credit", 1, List.of(tender(mode("cash"), 60)))).get("id").asString();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = 58 WHERE id = ?").param(d).update();
        money("/sales/orders/" + other + "/confirm", Map.of());
        assertThat(sale(other).get("status").asString()).isEqualTo("confirmed");
        Res less = call("POST", PATH + "/" + other + "/complete", Map.of("tenders", List.of()), key(adminToken));
        assertThat(less.status()).isEqualTo(400);
        assertThat(message(less)).startsWith("This sale exceeds the customer's credit");
        assertThat(money(PATH + "/" + other + "/complete", Map.of()).get("directSale").get("stage").asString())
                .isEqualTo("done");
        assertThat(ledger.balance("accounts_receivable", d)).isEqualByComparingTo("58");
    }

    private JsonNode outcome(Map<String, Object> b) {
        return ok(200, "POST", PATH + "/preview", b).get("directSale");
    }

    @Test
    @DisplayName("preview says whether confirming completes the sale, needs an approval or is refused, and keeps nothing")
    void previewOutcome() {
        String c = limited(50);
        assertThat(outcome(body(c, "cash", 1, List.of())).get("outcome").asString()).isEqualTo("complete");
        JsonNode over = outcome(body(c, "credit", 1, List.of(tender(mode("cash"), 60))));
        assertThat(over.get("outcome").asString()).isEqualTo("credit_approval");
        assertThat(over.get("reasons").get(0).asString()).isEqualTo("Customer credit limit would be exceeded");
        assertThat(outcome(body(c, "credit", 1, List.of(tender(mode("cash"), 70)))).get("outcome").asString())
                .isEqualTo("complete");
        ok(200, "PUT", "/sales/settings", Map.of("directSaleCreditLimit", "refuse"));
        assertThat(outcome(body(c, "credit", 1, null)).get("outcome").asString()).isEqualTo("refused");
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 100));
        JsonNode approval = outcome(body(c, "cash", 1, null));
        assertThat(approval.get("outcome").asString()).isEqualTo("approval");
        assertThat(approval.get("reasons").get(0).asString()).startsWith("Total exceeds");
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE \"partnerId\" = ?", c)).isZero();
        assertThat(count("SELECT count(*) FROM \"CreditDecision\" WHERE \"partnerId\" = ?", c)).isZero();

        // a saved draft, as it is
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 50));
        String id = quotedSale(customer()).get("converted").get("id").asString();
        JsonNode saved = ok(200, "POST", PATH + "/preview", Map.of("orderId", id));
        assertThat(saved.get("id").asString()).isEqualTo(id);
        assertThat(saved.get("directSale").get("outcome").asString()).isEqualTo("approval");
        assertThat(sale(id).get("status").asString()).isEqualTo("draft");
    }

    @Test
    @DisplayName("walk-in customer buys for cash only")
    void walkInCashOnly() {
        String walkIn = ok(200, "POST", "/sales/orders/walk-in-customer", Map.of()).get("id").asString();
        Res r = register(body(walkIn, "credit", 1, null));
        assertThat(r.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("replaying the idempotency key returns the same sale; lists split direct sales from orders")
    void idempotentAndListed() {
        Map<String, String> h = key(adminToken);
        Map<String, Object> b = body(customer(), "cash", 1, List.of(tender(mode("cash"), 118)));
        Res first = call("POST", PATH, b, h);
        Res second = call("POST", PATH, b, h);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        assertThat(second.body().get("id").asString()).isEqualTo(first.body().get("id").asString());
        String id = first.body().get("id").asString();
        List<String> direct = new ArrayList<>();
        ok(200, "GET", "/sales/orders?saleType=direct&pageSize=200", null).get("data")
                .forEach(o -> direct.add(o.get("id").asString()));
        List<String> orders = new ArrayList<>();
        ok(200, "GET", "/sales/orders?saleType=order&pageSize=200", null).get("data")
                .forEach(o -> orders.add(o.get("id").asString()));
        assertThat(direct).contains(id);
        assertThat(orders).doesNotContain(id);
        assertThat(call("POST", PATH, b, (String) null).status()).isEqualTo(401);
        Map<String, Object> asOrder = new LinkedHashMap<>(b);
        asOrder.remove("tenders");
        asOrder.put("saleType", "direct");
        Res viaOrders = as("POST", "/sales/orders", asOrder);
        assertThat(viaOrders.status()).isEqualTo(400);
        assertThat(message(viaOrders)).isEqualTo("Register a direct sale through /sales/direct-sales");
    }

    @Test
    @DisplayName("authorization matrix of the direct-sale routes")
    void authorizationMatrix() {
        assertThat(assertAuthorizationMatrix(com.inventoryerp.sales.web.DirectSaleController.class)).isEqualTo(3);
    }

    @Test
    @DisplayName("preview prices the sale without keeping anything; registering needs confirm and invoice rights,"
            + " tenders need payment rights")
    void previewAndPermissions() {
        String c = customer();
        JsonNode p = ok(200, "POST", PATH + "/preview", body(c, "cash", 2, List.of(tender(mode("cash"), 236))));
        assertThat(p.get("total").decimalValue()).isEqualByComparingTo("236");
        assertThat(count("SELECT count(*) FROM \"SalesOrder\" WHERE \"partnerId\" = ?", c)).isZero();

        String writer = user("ds-writer", branch, "sales:order:read", "sales:order:write");
        Res r = call("POST", PATH, body(c, "cash", 1, List.of(tender(mode("cash"), 118))), key(writer));
        assertThat(r.status()).isEqualTo(403);
        String noPay = user("ds-nopay", branch, "sales:order:read", "sales:order:write", "sales:order:confirm",
                "sales:invoice:create");
        Map<String, Object> b = new LinkedHashMap<>(body(c, "cash", 1, List.of(tender(mode("cash"), 118))));
        Res denied = call("POST", PATH, b, key(noPay));
        assertThat(denied.status()).isEqualTo(403);
        assertThat(message(denied)).isEqualTo("Taking payment for a sale needs the payment:create permission");
    }

    // ------------------------------------------------------------------ INV-prod A2 / A3

    private BigDecimal onHandAt(String product, String loc) {
        return jdbc.sql("SELECT COALESCE(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ? AND"
                + " \"locationId\" = ?").params(product, loc).query(BigDecimal.class).single();
    }

    private static Map<String, Object> lineFrom(String product, int qty, String tax, String loc) {
        return Map.of("productId", product, "quantity", qty, "unitPrice", 100, "taxId", tax, "sourceLocationId", loc);
    }

    @Test
    @DisplayName("INV-prod A2: each line leaves the warehouse chosen on it, not the sale's warehouse")
    void linesLeaveTheirOwnWarehouse() {
        String store = location("Back store " + sfx, branch);
        String other = product("Sand " + sfx, "warn");
        receive(other, store, 50);
        receive(goods, store, 50);
        BigDecimal floorBefore = onHand(goods);
        Map<String, Object> b = body(customer(), "cash", 1, List.of(tender(mode("cash"), 590)));
        b.put("lines", List.of(Map.of("productId", goods, "quantity", 2, "unitPrice", 100, "taxId", vat),
                lineFrom(other, 2, vat, store), lineFrom(goods, 1, vat, store)));
        JsonNode s = registered(b);
        assertThat(s.get("directSale").get("stage").asString()).isEqualTo("done");
        assertThat(sale(s.get("id").asString()).get("deliveryStatus").asString()).isEqualTo("full");
        assertThat(onHand(goods)).as("the line without a warehouse").isEqualByComparingTo(floorBefore.subtract(
                new BigDecimal("2")));
        assertThat(onHandAt(other, store)).isEqualByComparingTo("48");
        assertThat(onHandAt(other, location)).as("nothing left the sale's warehouse").isEqualByComparingTo("0");
        assertThat(onHandAt(goods, store)).isEqualByComparingTo("49");
        assertThat(count("SELECT count(*) FROM \"StockReservation\" r JOIN \"SalesOrderLine\" l ON l.id = r.\"sourceId\""
                + " WHERE l.\"orderId\" = ? AND r.status = 'active'", s.get("id").asString())).isZero();
    }

    @Test
    @DisplayName("INV-prod A3: a branch user cannot sell from another branch's warehouse, on an order or a direct sale")
    void lineWarehouseStaysInScope() {
        String foreignBranch = branch("Other branch " + sfx);
        String foreign = location("Other store " + sfx, foreignBranch);
        receive(goods, foreign, 20);
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "A3 seller " + sfx,
                        everyPermissionBut(List.of(com.inventoryerp.kernel.security.Permissions.SALES__BRANCH_OVERRIDE)))
                .update();
        String email = "a3-" + sfx + "@demo.test";
        String userId = createUser(demoOrg, email, "Orders@12345", role);
        ok(200, "PUT", "/user-data-scopes/" + userId, Map.of("branchIds", List.of(branch), "locationIds", List.of()));
        String token = login("DEMO", email, "Orders@12345");
        String c = customer();

        Map<String, Object> order = orderBody(branch, c, goods, 1);
        order.put("lines", List.of(lineFrom(goods, 1, vat, foreign)));
        Res refused = call("POST", "/sales/orders", order, key(token));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        assertThat(message(refused)).isEqualTo("This warehouse is outside your data access");

        Map<String, Object> direct = body(c, "cash", 1, List.of(tender(mode("cash"), 118)));
        direct.put("lines", List.of(lineFrom(goods, 1, vat, foreign)));
        assertThat(call("POST", PATH, direct, key(token)).status()).isEqualTo(403);
        Map<String, Object> header = body(c, "cash", 1, List.of(tender(mode("cash"), 118)));
        header.put("locationId", foreign);
        assertThat(call("POST", PATH, header, key(token)).status()).isEqualTo(403);
        assertThat(onHandAt(goods, foreign)).isEqualByComparingTo("20");

        // their own branch's warehouse works, and a line a manager put elsewhere stays editable
        order.put("lines", List.of(lineFrom(goods, 1, vat, location)));
        Res mine = call("POST", "/sales/orders", order, key(token));
        assertThat(mine.status()).as(mine.raw().body()).isEqualTo(201);
        String id = mine.body().get("id").asString();
        ok(200, "PUT", "/sales/orders/" + id, Map.of("lines", List.of(lineFrom(goods, 1, vat, foreign))));
        Res edit = call("PUT", "/sales/orders/" + id, Map.of("lines", List.of(lineFrom(goods, 2, vat, foreign))),
                key(token));
        assertThat(edit.status()).as(edit.raw().body()).isEqualTo(200);

        // a copy leaves the foreign warehouse behind instead of being refused
        Res copy = call("POST", "/sales/orders/" + id + "/duplicate", null, key(token));
        assertThat(copy.status()).as(copy.raw().body()).isEqualTo(201);
        assertThat(copy.body().get("lines").get(0).path("sourceLocationId").asString("")).isEmpty();

        // once confirmed: a change request and a delivery follow the same rule
        order.put("lines", List.of(lineFrom(goods, 1, vat, location)));
        String open = call("POST", "/sales/orders", order, key(token)).body().get("id").asString();
        ok(200, "POST", "/sales/orders/" + open + "/confirm", null);
        Map<String, Object> added = Map.of("reason", "More", "changes", Map.of("addLines", List.of(lineFrom(goods, 1, vat,
                foreign))));
        assertThat(message(call("POST", "/sales/orders/" + open + "/change-requests", added, key(token))))
                .isEqualTo("This warehouse is outside your data access");
        Map<String, Object> moved = Map.of("reason", "Elsewhere", "changes", Map.of("header", Map.of("locationId", foreign)));
        assertThat(message(call("POST", "/sales/orders/" + open + "/change-requests", moved, key(token))))
                .isEqualTo("This warehouse is outside your data access");
        assertThat(message(call("POST", "/sales/orders/" + open + "/deliveries", Map.of("vehiclePlate", "UAX 1",
                "locationId", foreign), key(token)))).isEqualTo("This warehouse is outside your data access");
        ok(201, "POST", "/sales/orders/" + open + "/change-requests", added);
    }

    @Test
    @DisplayName("INV-prod A2: a quantity with more than three decimals is handed over from two warehouses")
    void longQuantityFromTwoWarehouses() {
        String store = location("Scale store " + sfx, branch);
        receive(goods, store, 10);
        Map<String, Object> b = body(customer(), "credit", 1, null);
        b.put("lines", List.of(Map.of("productId", goods, "quantity", 2.3454, "unitPrice", 100, "taxId", vat),
                lineFrom(goods, 1, vat, store)));
        BigDecimal floorBefore = onHandAt(goods, location);
        registered(b);
        // deliveries hold three decimals (so does a one-warehouse sale); the order keeps the rest open
        assertThat(floorBefore.subtract(onHandAt(goods, location))).isEqualByComparingTo("2.345");
        assertThat(onHandAt(goods, store)).isEqualByComparingTo("9");
    }
}
