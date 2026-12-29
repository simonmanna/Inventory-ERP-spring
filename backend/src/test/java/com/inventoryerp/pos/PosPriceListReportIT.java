package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S113 (docs/spec/pos-retail.md "Price lists"), the report "Sales by Price List": every sale made with a list, who
 * approved it and who checked that, and what was sold with each list, in the amounts of the Sales Report.
 */
class PosPriceListReportIT extends PosPriceListSupport {

    static final String PIN = "531906";
    static final String REFUND_PIN = "620517";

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
        manager = user("Martha", PIN, APPROVES);
        discounter = user("Dora", null, "pos:access", "pos:read", "pos:override", "pos:discount");
        ministry = customerOn(government, "Ministry");
        regular = customer("Regular");
    }

    // ------------------------------------------------------------------------------------------------ helpers

    String days(String report) {
        return "/pos/reports/" + report + "?fromDate=" + demoSalesFrom() + "&toDate=" + demoToday();
    }

    JsonNode report(String filters) {
        return ok(200, "GET", days("price-list-sales") + filters, null);
    }

    /** The report of the sales this person made. */
    JsonNode salesOf(Who cashier) {
        return report("&cashierId=" + cashier.id());
    }

    static JsonNode row(JsonNode report, String invoice) {
        for (JsonNode r : report.get("rows")) {
            if (invoice.equals(r.get("invoiceId").asString())) {
                return r;
            }
        }
        throw new AssertionError("Not in the report: " + invoice);
    }

    static String text(JsonNode value) {
        return value.isNull() ? "-" : value.asString();
    }

    /** What a row says of its approval: whether it counts, who gave it, who checked it, what is wrong; empty: none. */
    static List<String> approval(JsonNode row) {
        JsonNode a = row.get("approval");
        return a.isNull() ? List.of() : List.of(a.get("approved").asBoolean() ? "approved" : "not approved",
                text(a.get("approvedByName")), text(a.get("source")), text(a.get("problem")));
    }

    /** The totals of the list in this place: its name, sales, amount, refunded, net, sales without an approval. */
    static List<String> total(JsonNode report, int place) {
        JsonNode l = report.get("lists").get(place);
        List<String> out = new ArrayList<>();
        for (String field : List.of("pricelistName", "sales", "amount", "refunded", "net", "unapproved")) {
            out.add(l.get(field).asString());
        }
        return out;
    }

    /** Paid at the counter; the id of the invoice. */
    String paid(Who who, Map<String, Object> sale) {
        return done(by(who, "/pos/checkout", sale)).get("invoiceId").asString();
    }

    /** One piece on the Government list, sold without a connection; {@code approvedBy}: whom the till names. */
    String offline(Who who, String customer, String approvedBy) {
        Map<String, Object> sale = with(sale(government, customer, 8000), "amountTendered", 8000);
        if (approvedBy != null) {
            sale.put("tillApproval", Map.of("approvedById", approvedBy, "kinds", List.of("price_list"), "approvedAt",
                    Instant.now().minusSeconds(400).toString()));
        }
        return sentLater(device("web"), who, sale);
    }

    // ------------------------------------------------------------------------------------------------ who approved

    @Test
    @DisplayName("every sale with a list is there. Nobody approved one for a customer who has the list anyway; for the"
            + " others it says who did: with a PIN, at the till themselves, or before a colleague took the money")
    void whoApproved() {
        Who cashier = user("Peter", null, SELLS);
        String automatic = paid(cashier, sale(null, ministry, 8000));
        String theirs = paid(cashier, sale(government, ministry, 8000));
        String usual = paid(cashier, sale(null, null, 9900));
        String withPin = paid(cashier, approvedBy(sale(government, null, 8000), manager, PIN));
        JsonNode report = salesOf(cashier);
        assertThat(report.get("rows")).hasSize(4);
        JsonNode row = row(report, automatic);
        assertThat(row.get("chosen").asBoolean()).isFalse();
        assertThat(row.get("pricelistId").asString()).isEqualTo(government);
        assertThat(row.get("pricelistName").asString()).isEqualTo("Government " + sfx);
        assertThat(row.get("customerName").asString()).isEqualTo("Ministry " + sfx);
        assertThat(row.get("cashierName").asString()).isEqualTo("Peter " + sfx);
        assertThat(row.get("registerName").asString()).startsWith("PL-" + sfx);
        assertThat(row.get("invoiceNumber").asString()).isNotBlank();
        assertThat(row.get("saleDate").asString()).isNotBlank();
        assertThat(row.get("amount").asString()).isEqualTo("8000.00");
        assertThat(approval(row)).isEmpty();
        assertThat(row(report, theirs).get("chosen").asBoolean()).isTrue();
        assertThat(approval(row(report, theirs))).isEmpty();
        assertThat(row(report, usual).get("pricelistId").asString()).as("the default list").isEqualTo(shelf);
        assertThat(approval(row(report, usual))).isEmpty();
        assertThat(approval(row(report, withPin))).containsExactly("approved", "Martha " + sfx, "server_checked", "-");

        String own = paid(manager, sale(government, regular, 8000));
        assertThat(approval(row(salesOf(manager), own))).containsExactly("approved", "Martha " + sfx,
                "server_checked", "-");

        JsonNode order = parked(cashier, government, regular, line(good, 1));
        done(by(cashier, approvalOf(order), Map.of("managerId", manager.id(), "pin", PIN, "kinds",
                List.of("price_list"), "expectedVersion", order.get("version").asInt())));
        Who colleague = user("Joyce", null, SELLS);
        String later = done(by(colleague, settle(order), pay(8000))).get("invoiceId").asString();
        row = row(salesOf(colleague), later);
        assertThat(row.get("cashierName").asString()).as("who took the money").isEqualTo("Joyce " + sfx);
        assertThat(approval(row)).containsExactly("approved", "Martha " + sfx, "server_checked", "-");
    }

    @Test
    @DisplayName("a sale made without a connection: an approval is the till's word. One by somebody who may not, one"
            + " that turns out wrong and one that never came are none, and the list counts these sales")
    void withoutAConnection() {
        Who cashier = user("Sam", null, SELLS);
        String reported = offline(cashier, regular, manager.id());
        String denied = offline(cashier, regular, discounter.id());
        String unknown = offline(cashier, regular, UUID.randomUUID().toString());
        String missing = offline(cashier, regular, null);
        String needless = offline(cashier, ministry, discounter.id());
        Who other = user("Nora", "840213", APPROVES);
        Map<String, Object> wrongPin = approvedBy(sale(government, regular, 8000), other, "000000");
        wrongPin.putAll(Map.of("amountTendered", 8000, "tillApproval", Map.of("approvedById", other.id(), "kinds",
                List.of("price_list"))));
        String wrong = sentLater(device("web"), cashier, wrongPin);

        JsonNode report = salesOf(cashier);
        String mayNot = "approved by somebody who may not";
        assertThat(approval(row(report, reported))).containsExactly("approved", "Martha " + sfx, "till_reported", "-");
        assertThat(approval(row(report, denied))).containsExactly("not approved", "Dora " + sfx, "till_reported",
                mayNot);
        assertThat(approval(row(report, unknown))).containsExactly("not approved", "-", "till_reported", mayNot);
        assertThat(approval(row(report, missing))).containsExactly("not approved", "-", "-", "no manager approval");
        assertThat(approval(row(report, wrong))).containsExactly("not approved", "-", "-",
                "manager approval not verified");
        assertThat(approval(row(report, needless))).as("the customer has the list").isEmpty();
        assertThat(report.get("lists")).hasSize(1);
        assertThat(total(report, 0)).containsExactly("Government " + sfx, "6", "48000.00", "0.00", "48000.00", "4");

        String own = offline(manager, regular, null);
        assertThat(approval(row(salesOf(manager), own))).as("may decide it themselves").containsExactly("approved",
                "Martha " + sfx, "till_reported", "-");
    }

    @Test
    @DisplayName("what it says of a sale stays when the list is deleted and the customer has it no more")
    void laterChanges() {
        Who cashier = user("Tom", null, SELLS);
        String fair = list("Fair", Map.of("tillSelectable", true));
        rule(fair, Map.of("productId", good, "value", 6000));
        String visitor = customerOn(fair, "Visitor");
        String theirs = paid(cashier, sale(fair, visitor, 6000));
        String others = paid(cashier, approvedBy(sale(fair, regular, 6000), manager, PIN));
        ok(200, "DELETE", "/sales/pricelists/" + fair, null);
        JsonNode report = salesOf(cashier);
        assertThat(row(report, theirs).get("pricelistName").asString()).isEqualTo("Fair " + sfx);
        assertThat(approval(row(report, theirs))).isEmpty();
        assertThat(approval(row(report, others))).containsExactly("approved", "Martha " + sfx, "server_checked", "-");
        assertThat(total(report, 0)).containsExactly("Fair " + sfx, "2", "12000.00", "0.00", "12000.00", "0");
    }

    // ------------------------------------------------------------------------------------------------ the figures

    @Test
    @DisplayName("the lists add up their sales, the one that brought in most first, less what was given back; the"
            + " amounts are those of the Sales Report, and each filter narrows both")
    void figuresAndFilters() {
        Who cashier = user("Rita", null, SELLS);
        Who boss = user("Grace", REFUND_PIN, "pos:read", "pos:override", "pos:refund");
        String back = paid(cashier, sale(government, ministry, 8000));
        paid(cashier, sale(government, ministry, 8000));
        paid(cashier, sale(null, null, 9900));
        done(keyed("/pos/invoices/" + back + "/refund", Map.of("reason", "Returned", "overrideById", boss.id(),
                "overridePin", REFUND_PIN, "stockDisposition", "no_return", "cashSessionId", till)));
        JsonNode report = salesOf(cashier);
        assertThat(report.get("rows")).hasSize(3);
        assertThat(report.get("lists")).hasSize(2);
        assertThat(total(report, 0)).containsExactly("Shelf " + sfx, "1", "9900.00", "0.00", "9900.00", "0");
        assertThat(total(report, 1)).containsExactly("Government " + sfx, "2", "16000.00", "8000.00", "8000.00", "0");

        Map<String, JsonNode> sales = new HashMap<>();
        ok(200, "GET", days("sales-report"), null).forEach(s -> sales.put(s.get("id").asString(), s));
        for (JsonNode r : report.get("rows")) {
            JsonNode s = sales.get(r.get("invoiceId").asString());
            assertThat(r.get("amount").asString()).isEqualTo(s.get("totalAmount").asString());
            assertThat(r.get("refunded").asString()).isEqualTo(s.get("amountRefunded").asString());
            assertThat(r.get("net").asString()).isEqualTo(s.get("netAmount").asString());
            assertThat(r.get("status").asString()).isEqualTo(s.get("status").asString());
        }

        String number = row(report, back).get("invoiceNumber").asString();
        JsonNode found = report("&search=" + number);
        assertThat(row(found, back).get("net").asString()).isEqualTo("0.00");
        found.get("rows").forEach(r -> assertThat(r.get("invoiceNumber").asString()).contains(number));
        String here = "&cashierId=" + cashier.id() + "&registerId=";
        assertThat(report(here + registers.getFirst()).get("rows")).hasSize(3);
        JsonNode elsewhere = report(here + UUID.randomUUID());
        assertThat(elsewhere.get("rows")).isEmpty();
        assertThat(elsewhere.get("lists")).isEmpty();
    }

    @Test
    @DisplayName("it is for those who may see the till reports, and shows nothing of another company")
    void rights() {
        String path = days("price-list-sales");
        assertThat(call("GET", path, null, (String) null).status()).isEqualTo(401);
        assertThat(call("GET", path, null, manager.token()).status()).isEqualTo(403);
        assertThat(call("GET", path, null, tokenHolding(Permissions.POS__REPORTS)).status()).isEqualTo(200);
        assertThat(call("GET", "/pos/reports/price-list-sales", null, adminToken).status()).as("without days")
                .isEqualTo(400);
        paid(manager, sale(government, null, 8000));
        Res other = call("GET", path, null, otherToken);
        if (other.status() == 200) {
            assertThat(other.body().get("rows")).isEmpty();
        } else {
            assertThat(other.status()).isEqualTo(403);
        }
    }
}
