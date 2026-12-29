package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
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
 * ADR-S113 (docs/spec/pos-retail.md "Price lists"), a till without a connection: it checks a manager's PIN by itself,
 * and the server has only its word for that. The customer has paid, so no sale is refused: what the till says is
 * written down as just that, and a sale without a good approval is put up for review.
 */
class PosPriceListOfflineIT extends PosPriceListSupport {

    static final String PIN = "740258";
    static final String NONE_CAME = "The price list needs a manager's approval for this customer, and none came";
    static final String NOT_VALID = "The price list is not valid any more, the sale was priced without it";
    static final String NOT_OFFERED = "The price list is no longer offered at the tills";

    JsonNode device;
    int seq;
    Who cashier;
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
        device = device("web");
        cashier = user("Peter", null, SELLS);
        manager = user("Martha", PIN, APPROVES);
        discounter = user("Dora", null, "pos:access", "pos:read", "pos:override", "pos:discount");
        ministry = customerOn(government, "Ministry");
        regular = customer("Regular");
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** What a till says a manager approved there. */
    static Map<String, Object> said(String managerId, Instant at, String reason, String... kinds) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approvedById", managerId);
        m.put("kinds", List.of(kinds));
        m.put("reason", reason);
        m.put("approvedAt", at == null ? null : at.toString());
        return m;
    }

    /** Something this till did without a connection, as it sends it later. */
    Map<String, Object> op(String type, Who who, Instant at, Map<String, Object> payload) {
        String id = "sale-" + UUID.randomUUID();
        return Map.of("opId", id, "deviceSeq", ++seq, "type", type, "actorUserId", who.id(), "occurredAt",
                at.toString(), "payload", with(payload, "clientId", id));
    }

    /** Sends it now; the id of the invoice. */
    String sent(Map<String, Object> op) {
        return sent(device, op);
    }

    String sent(JsonNode from, Map<String, Object> op) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", from.get("id").asString(), "ops", List.of(op)),
                Map.of("X-Device-Token", from.get("deviceToken").asString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        JsonNode result = r.body().get("results").get(0);
        assertThat(result.get("status").asString()).as(r.raw().body()).isIn("applied", "replayed");
        return result.get("mapping").get("invoiceId").asString();
    }

    /** A sale at the counter a few minutes ago; the id of its invoice. */
    String sold(Who who, Map<String, Object> sale) {
        return sent(op("sale.checkout", who, Instant.now().minusSeconds(300), sale));
    }

    /** What is written about the approval of a sale, by kind. */
    List<Map<String, Object>> approvals(String invoice) {
        return jdbc.sql("SELECT a.\"approvedById\", a.\"cashierId\", a.\"pricelistId\", a.\"partnerId\", a.reason,"
                + " a.fingerprint, a.source, a.\"rightsHeld\", a.\"deviceId\", a.\"opId\","
                + " extract(epoch FROM a.\"approvedAt\")::bigint AS at, array_to_string(a.kinds, ',') AS kinds"
                + " FROM \"PosSaleApproval\" a JOIN \"Order\" o ON o.id = a.\"orderId\" WHERE o.\"invoiceId\" = ?"
                + " ORDER BY kinds, a.id").param(invoice).query().listOfRows();
    }

    /** What the back office is asked to look at about a sale: the reasons, in its offline sales review. */
    List<String> toReview(String invoice) {
        List<String> out = new ArrayList<>();
        for (JsonNode r : reviews(invoice)) {
            out.add(r.get("reason").asString());
        }
        return out;
    }

    List<JsonNode> reviews(String invoice) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode r : ok(200, "GET", "/sync/sales-reviews?kind=till_approval&status=open&deviceId="
                + device.get("id").asString(), null)) {
            if (invoice.equals(r.path("documentId").asString(""))) {
                out.add(r);
            }
        }
        return out;
    }

    /** The invoice, and who approved a changed price on it by the server's own record. */
    Map<String, Object> bill(String invoice) {
        return jdbc.sql("SELECT i.\"totalAmount\", i.\"amountResidual\", i.\"discountApprovedBy\", i.notes,"
                + " l.\"priceOverrideBy\" FROM \"Invoice\" i JOIN \"Order\" o ON o.\"invoiceId\" = i.id"
                + " JOIN \"OrderItem\" l ON l.\"orderId\" = o.id WHERE i.id = ?").param(invoice).query()
                .singleRow();
    }

    static BigDecimal amount(Map<String, Object> row, String name) {
        return (BigDecimal) row.get(name);
    }

    // ------------------------------------------------------------------------------------------------ the till's word

    @Test
    @DisplayName("what a manager approved at the till is written down as the till's word: till, operation, manager,"
            + " cashier and time. Nobody has to look at it, and a sale sent twice is one sale with one approval")
    void reportedByTheTill() {
        Instant sold = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        Instant asked = sold.minusSeconds(40);
        Map<String, Object> op = op("sale.checkout", cashier, sold, with(sale(government, regular, 8000),
                "tillApproval", said(manager.id(), asked, null, "price_list")));
        String invoice = sent(op);
        assertThat(sent(op)).isEqualTo(invoice);
        assertThat(listOfInvoice(invoice)).isEqualTo(government);
        List<Map<String, Object>> kept = approvals(invoice);
        assertThat(kept).hasSize(1);
        Map<String, Object> row = kept.getFirst();
        assertThat(row.get("source")).isEqualTo("till_reported");
        assertThat(row.get("fingerprint")).as("it stands for no other payment").isNull();
        assertThat(row.get("kinds")).isEqualTo("price_list");
        assertThat(row.get("approvedById")).isEqualTo(manager.id());
        assertThat(row.get("cashierId")).isEqualTo(cashier.id());
        assertThat(row.get("pricelistId")).isEqualTo(government);
        assertThat(row.get("partnerId")).isEqualTo(regular);
        assertThat(row.get("rightsHeld")).isEqualTo(true);
        assertThat(row.get("deviceId")).isEqualTo(device.get("id").asString());
        assertThat(row.get("opId")).isEqualTo(op.get("opId"));
        assertThat(row.get("at")).isEqualTo(asked.getEpochSecond());
        assertThat(toReview(invoice)).isEmpty();

        // a time that cannot be right is the time of the sale
        op = op("sale.checkout", cashier, sold, with(sale(government, regular, 8000), "tillApproval",
                said(manager.id(), sold.plusSeconds(3600), null, "price_list")));
        assertThat(approvals(sent(op)).getFirst().get("at")).isEqualTo(sold.getEpochSecond());
        op = op("sale.checkout", cashier, sold, with(sale(government, regular, 8000), "tillApproval",
                with(said(manager.id(), null, null, "price_list"), "approvedAt", "soon")));
        assertThat(approvals(sent(op)).getFirst().get("at")).isEqualTo(sold.getEpochSecond());
    }

    @Test
    @DisplayName("one approval at the till covers the list, a changed price and a discount. Where the server writes"
            + " down what it checked itself, nobody is named")
    void severalAtOnce() {
        Map<String, Object> body = cart(government, null, List.of(typed(line(good, 1), 7000)));
        body.putAll(Map.of("transactionDiscountPercent", 20, "discountReason", "Bulk", "tenders", cash(5600),
                "expectedTotal", 5600));
        String invoice = sold(cashier, with(body, "tillApproval", said(manager.id(), null, null, "price_list",
                "price_change", "discount")));
        List<Map<String, Object>> kept = approvals(invoice);
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("kinds")).isEqualTo("discount,price_change,price_list");
        assertThat(toReview(invoice)).isEmpty();
        Map<String, Object> bill = bill(invoice);
        assertThat(amount(bill, "totalAmount")).isEqualByComparingTo("5600");
        assertThat(bill.get("discountApprovedBy")).isNull();
        assertThat(bill.get("priceOverrideBy")).isNull();
        assertThat(String.valueOf(bill.get("notes"))).doesNotContain("Offline");

        // without it all three are missing: a price and a discount are noted on the bill, as always
        invoice = sold(cashier, body);
        assertThat(approvals(invoice)).isEmpty();
        assertThat(toReview(invoice)).containsExactly(NONE_CAME);
        assertThat(String.valueOf(bill(invoice).get("notes"))).contains(
                "Offline price change without manager approval", "Offline discount without approval");
    }

    @Test
    @DisplayName("an approval of somebody who may not give it, who left or whom the company does not know: the sale is"
            + " kept, the till's word is written down as what it is, and somebody has to look at it")
    void bySomebodyWhoMayNot() {
        Who left = user("Grace", null, APPROVES);
        jdbc.sql("UPDATE \"User\" SET \"isActive\" = false WHERE id = ?").param(left.id()).update();
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, otherOrg, "Manager-" + role, APPROVES).update();
        String neighbour = createUser(otherOrg, "neighbour-" + role + "@other.test", "PriceList@12345", role);
        String mayNot = "Approved at the till by %s " + sfx + ", who may not approve it: price list";
        String unknown = "Approved at the till by somebody this company does not know: price list";
        Map<String, String> reasons = new LinkedHashMap<>();
        reasons.put(discounter.id(), mayNot.formatted("Dora"));
        reasons.put(left.id(), mayNot.formatted("Grace"));
        reasons.put(neighbour, unknown);
        reasons.put(UUID.randomUUID().toString(), unknown);
        for (Map.Entry<String, String> e : reasons.entrySet()) {
            String invoice = sold(cashier, with(sale(government, null, 8000), "tillApproval", said(e.getKey(), null,
                    null, "price_list")));
            assertThat(listOfInvoice(invoice)).as("the price the customer paid").isEqualTo(government);
            assertThat(toReview(invoice)).containsExactly(e.getValue());
            List<Map<String, Object>> kept = approvals(invoice);
            assertThat(kept).hasSize(1);
            assertThat(kept.getFirst().get("source")).isEqualTo("till_reported");
            assertThat(kept.getFirst().get("rightsHeld")).isEqualTo(false);
            assertThat(kept.getFirst().get("approvedById")).isEqualTo(unknown.equals(e.getValue()) ? null : e.getKey());
        }
        // what the review shows of it
        JsonNode item = reviews(sold(cashier, with(sale(government, regular, 8000), "tillApproval",
                said(discounter.id(), null, null, "price_list")))).getFirst();
        assertThat(item.get("documentType").asString()).isEqualTo("pos_invoice");
        assertThat(item.get("documentNumber").asString()).isNotBlank();
        assertThat(item.get("partnerId").asString()).isEqualTo(regular);
        assertThat(item.get("actorName").asString()).isEqualTo("Peter " + sfx);
        assertThat(item.get("actualAmount").decimalValue()).isEqualByComparingTo("8000");
        assertThat(item.get("details").get("approvedByName").asString()).isEqualTo("Dora " + sfx);
    }

    @Test
    @DisplayName("no approval, one for something else, or something that is none: the sale is kept and put up for"
            + " review, and nothing says that anybody approved the list")
    void noneCame() {
        Map<String, Object> odd = said(manager.id(), null, null);
        List<Object> none = new ArrayList<>();
        none.add(null);
        none.add("yes");
        none.add(List.of("price_list"));
        none.add(Map.of("approvedById", manager.id()));
        none.add(odd);
        none.add(said(manager.id(), null, null, "void"));
        none.add(with(odd, "kinds", "price_list"));
        none.add(with(odd, "kinds", Arrays.asList((Object) null)));
        for (Object said : none) {
            String invoice = sold(cashier, with(sale(government, null, 8000), "tillApproval", said));
            assertThat(listOfInvoice(invoice)).isEqualTo(government);
            assertThat(approvals(invoice)).as(String.valueOf(said)).isEmpty();
            assertThat(toReview(invoice)).as(String.valueOf(said)).containsExactly(NONE_CAME);
        }
        String invoice = sold(cashier, with(sale(government, null, 8000), "tillApproval", said(manager.id(), null, null,
                "discount")));
        assertThat(approvals(invoice)).hasSize(1);
        assertThat(approvals(invoice).getFirst().get("kinds")).isEqualTo("discount");
        assertThat(toReview(invoice)).containsExactly(NONE_CAME);
    }

    @Test
    @DisplayName("whoever may decide it needs nobody: the till's word says who sold it, and nobody has to look at it."
            + " What somebody else approved on the same sale stands beside it")
    void sellerDecides() {
        String invoice = sold(manager, sale(government, null, 8000));
        List<Map<String, Object>> kept = approvals(invoice);
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("source")).isEqualTo("till_reported");
        assertThat(kept.getFirst().get("approvedById")).isEqualTo(manager.id());
        assertThat(kept.getFirst().get("cashierId")).isEqualTo(manager.id());
        assertThat(kept.getFirst().get("rightsHeld")).isEqualTo(true);
        assertThat(kept.getFirst().get("opId")).isNotNull();
        assertThat(toReview(invoice)).isEmpty();

        List<String> rights = new ArrayList<>(List.of(SELLS));
        rights.add("pos:price_override");
        Who pricer = user("Paul", null, rights.toArray(String[]::new));
        Map<String, Object> cheaper = sale(government, null, 6400);
        cheaper.putAll(Map.of("transactionDiscountPercent", 20, "discountReason", "Bulk"));
        invoice = sold(pricer, with(cheaper, "tillApproval", said(discounter.id(), null, null, "discount")));
        kept = approvals(invoice);
        assertThat(kept).hasSize(2);
        assertThat(kept.get(0).get("kinds")).isEqualTo("discount");
        assertThat(kept.get(0).get("approvedById")).isEqualTo(discounter.id());
        assertThat(kept.get(1).get("kinds")).isEqualTo("price_list");
        assertThat(kept.get(1).get("approvedById")).isEqualTo(pricer.id());
        assertThat(kept.get(1).get("deviceId")).isEqualTo(device.get("id").asString());
        assertThat(toReview(invoice)).isEmpty();
    }

    @Test
    @DisplayName("a list the customer has anyway needs nobody without a connection either")
    void nothingToApprove() {
        for (Map<String, Object> sale : List.of(sale(government, ministry, 8000), sale(null, ministry, 8000),
                sale(shelf, regular, 9900), sale(null, null, 9900))) {
            String invoice = sold(cashier, sale);
            assertThat(approvals(invoice)).isEmpty();
            assertThat(toReview(invoice)).isEmpty();
        }
    }

    // ------------------------------------------------------------------------------------------------ other ways

    @Test
    @DisplayName("a sale that the server of a branch passes on names the till it was made at, not that server")
    void passedOnByABranch() {
        String branch = ok(201, "POST", "/branches", Map.of("code", "PLO-" + sfx, "name", "Branch " + sfx)).get("id")
                .asString();
        JsonNode server = ok(201, "POST", "/sync/devices/register", Map.of("name", "List branch " + sfx, "platform",
                "branch", "branchId", branch));
        JsonNode there = ok(201, "POST", "/sync/devices/register", Map.of("name", "List till there " + sfx, "platform",
                "web", "branchId", branch));
        Map<String, Object> op = with(op("sale.checkout", cashier, Instant.now().minusSeconds(300), with(sale(
                government, null, 8000), "tillApproval", said(manager.id(), null, null, "price_list"))), "originChain",
                List.of("device:" + there.get("id").asString()));
        List<Map<String, Object>> kept = approvals(sent(server, op));
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("deviceId")).isEqualTo(there.get("id").asString());
        assertThat(kept.getFirst().get("opId")).isEqualTo(op.get("opId"));
    }

    @Test
    @DisplayName("a parked sale that was approved with a connection and is paid without one brings along what the"
            + " server checked, with its time; another cart does not")
    void parkedSale() {
        JsonNode order = approvedOrder();
        Object asked = jdbc.sql("SELECT extract(epoch FROM \"approvedAt\")::bigint AS at FROM \"PosSaleApproval\" WHERE"
                + " \"orderId\" = ?").param(order.get("id").asString()).query().singleRow().get("at");
        String invoice = sold(cashier, with(sale(government, regular, 8000), "replacesOrderId",
                order.get("id").asString()));
        List<Map<String, Object>> kept = approvals(invoice);
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("source")).isEqualTo("server_checked");
        assertThat(kept.getFirst().get("approvedById")).isEqualTo(manager.id());
        assertThat(kept.getFirst().get("at")).isEqualTo(asked);
        assertThat(toReview(invoice)).isEmpty();

        Map<String, Object> two = with(sale(government, regular, 16000), "lines", List.of(line(good, 2)));
        invoice = sold(cashier, with(two, "replacesOrderId", approvedOrder().get("id").asString()));
        assertThat(approvals(invoice)).isEmpty();
        assertThat(toReview(invoice)).containsExactly(NONE_CAME);
    }

    @Test
    @DisplayName("the till names the approval of a parked sale again: it counts once while the sale is the one that was"
            + " approved, and as the till's word when its price changed before it got here")
    void parkedSaleNamedAgain() {
        Map<String, Object> said = said(manager.id(), null, null, "price_list");
        Map<String, Object> sale = with(sale(government, regular, 8000), "tillApproval", said);
        String invoice = sold(cashier, with(sale, "replacesOrderId", approvedOrder().get("id").asString()));
        assertThat(approvals(invoice)).hasSize(1);
        assertThat(approvals(invoice).getFirst().get("source")).isEqualTo("server_checked");
        assertThat(toReview(invoice)).isEmpty();

        String moving = product("Moving", 10000);
        String fair = list("Fair", Map.of("tillSelectable", true));
        rule(fair, Map.of("productId", moving, "value", 8000));
        JsonNode order = parked(cashier, fair, regular, line(moving, 1));
        done(by(cashier, approvalOf(order), Map.of("managerId", manager.id(), "pin", PIN, "kinds",
                List.of("price_list"), "expectedVersion", order.get("version").asInt())));
        String rule = jdbc.sql("SELECT id FROM \"PricelistItem\" WHERE \"pricelistId\" = ?").param(fair)
                .query(String.class).single();
        ok(200, "PUT", "/sales/pricelists/" + fair + "/items/" + rule, Map.of("value", 8200));
        sale = with(with(sale(fair, regular, 8000), "lines", List.of(line(moving, 1))), "tillApproval", said);
        invoice = sold(cashier, with(sale, "replacesOrderId", order.get("id").asString()));
        assertThat(approvals(invoice)).hasSize(1);
        assertThat(approvals(invoice).getFirst().get("source")).isEqualTo("till_reported");
        assertThat(approvals(invoice).getFirst().get("approvedById")).isEqualTo(manager.id());
        assertThat(toReview(invoice)).isEmpty();
    }

    /** One piece on the Government list for somebody who does not have it, put aside with the manager's approval. */
    JsonNode approvedOrder() {
        JsonNode order = parked(cashier, government, regular, line(good, 1));
        done(by(cashier, approvalOf(order), Map.of("managerId", manager.id(), "pin", PIN, "kinds",
                List.of("price_list"), "expectedVersion", order.get("version").asInt())));
        return order;
    }

    @Test
    @DisplayName("a table paid without a connection obeys the same rules")
    void atATable() {
        JsonNode approved = tab(government, line(good, 2));
        String invoice = sent(op("tab.settle", cashier, Instant.now().minusSeconds(300), with(paid(approved),
                "tillApproval", said(manager.id(), null, null, "price_list"))));
        assertThat(listOfInvoice(invoice)).isEqualTo(government);
        List<Map<String, Object>> kept = approvals(invoice);
        assertThat(kept).hasSize(1);
        assertThat(kept.getFirst().get("source")).isEqualTo("till_reported");
        assertThat(kept.getFirst().get("approvedById")).isEqualTo(manager.id());
        assertThat(toReview(invoice)).isEmpty();

        invoice = sent(op("tab.settle", cashier, Instant.now().minusSeconds(300), paid(tab(government,
                line(good, 2)))));
        assertThat(approvals(invoice)).isEmpty();
        assertThat(toReview(invoice)).containsExactly(NONE_CAME);
    }

    Map<String, Object> paid(JsonNode table) {
        return Map.of("tableId", table.get("tableId").asString(), "cashSessionId", till, "tenders", cash(16000));
    }

    @Test
    @DisplayName("below cost with a manager's approval at the till: on record with the reason, as one the server did"
            + " not check itself")
    void belowCost() {
        String loss = product("Loss", 10000, "12000", Map.of());
        Map<String, Object> sale = with(sale(null, null, 10000), "lines", List.of(line(loss, 1)));
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("belowCostRequiresApproval", true)));
        try {
            String invoice = sold(cashier, with(sale, "tillApproval", said(manager.id(), null, "Short date",
                    "below_cost")));
            assertThat(approvals(invoice).getFirst().get("reason")).isEqualTo("Short date");
            JsonNode rec = recordOf(invoice);
            assertThat(rec.get("reason").asString()).isEqualTo("Short date");
            assertThat(rec.get("approved").asBoolean()).isFalse();
            assertThat(rec.get("problem").asString()).isEqualTo("approval reported by the till");
            assertThat(rec.path("approvedById").asString("")).isEmpty();
            assertThat(toReview(invoice)).isEmpty();

            invoice = sold(cashier, with(sale, "tillApproval", said(discounter.id(), null, "Short date",
                    "below_cost")));
            assertThat(recordOf(invoice).get("problem").asString()).isEqualTo("no manager approval");
            assertThat(toReview(invoice)).containsExactly("Approved at the till by Dora " + sfx
                    + ", who may not approve it: price too low");
        } finally {
            ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("belowCostRequiresApproval", false)));
        }
    }

    /** What is kept with an invoice about its low prices. */
    JsonNode recordOf(String invoice) {
        return mapper.readTree(jdbc.sql("SELECT \"newValues\"::text FROM \"AuditLog\" WHERE \"organizationId\" = ? AND"
                + " entity = 'Invoice' AND \"entityId\" = ? AND \"newValues\"->>'kind' = 'below_cost_sale'")
                .params(demoOrg, invoice).query(String.class).single());
    }

    // ------------------------------------------------------------------------------------------------ the list itself

    @Test
    @DisplayName("the lists of the day of the sale count: one that ended before the sale got here still prices it; one"
            + " that was over by then, or that nobody knows, does not, and what is not paid stays open")
    void listsOfThatDay() {
        String summer = list("Summer", Map.of("tillSelectable", true, "validTo", demoToday().minusDays(1).toString()));
        rule(summer, Map.of("productId", good, "value", 8500));
        String invoice = sent(op("sale.checkout", manager, Instant.now().minus(1, ChronoUnit.DAYS), sale(summer, null,
                8500)));
        assertThat(listOfInvoice(invoice)).isEqualTo(summer);
        assertThat(amount(bill(invoice), "totalAmount")).isEqualByComparingTo("8500");
        assertThat(toReview(invoice)).isEmpty();

        for (String list : List.of(summer, UUID.randomUUID().toString())) {
            invoice = sold(manager, sale(list, null, 8500));
            assertThat(listOfInvoice(invoice)).isEqualTo(shelf);
            assertThat(amount(bill(invoice), "totalAmount")).isEqualByComparingTo("9900");
            assertThat(amount(bill(invoice), "amountResidual")).isEqualByComparingTo("1400");
            assertThat(approvals(invoice)).isEmpty();
            assertThat(toReview(invoice)).containsExactly(NOT_VALID);
        }
    }

    @Test
    @DisplayName("a list that is no longer offered still prices the sale the customer paid, and somebody has to look"
            + " at it")
    void noLongerOffered() {
        String fair = list("Fair", Map.of("tillSelectable", true));
        rule(fair, Map.of("productId", good, "value", 8600));
        ok(200, "PUT", "/sales/pricelists/" + fair, Map.of("tillSelectable", false));
        String invoice = sold(manager, sale(fair, null, 8600));
        assertThat(listOfInvoice(invoice)).isEqualTo(fair);
        assertThat(toReview(invoice)).containsExactly(NOT_OFFERED);
        assertThat(toReview(sold(cashier, sale(fair, null, 8600)))).containsExactly(NOT_OFFERED + ". " + NONE_CAME);
    }

    @Test
    @DisplayName("a list switched off or deleted before the sale got here, and price lists turned off altogether: the"
            + " customer has paid by that list, so it still prices the sale, nothing stays open, and somebody has to"
            + " look at it")
    void listGoneBeforeTheSaleGotHere() {
        for (boolean deleted : List.of(false, true)) {
            String fair = list("Fair", Map.of("tillSelectable", true));
            rule(fair, Map.of("productId", good, "value", 8600));
            if (deleted) {
                ok(200, "DELETE", "/sales/pricelists/" + fair, null);
            } else {
                ok(200, "PUT", "/sales/pricelists/" + fair, Map.of("isActive", false));
            }
            assertPaidAsSold(fair, 8600);
            refused(as("POST", "/pos/orders/quote", cart(fair, null, List.of(line(good, 1)))), 400, NOT_HERE);
        }
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("pricelists", false)));
        try {
            assertPaidAsSold(government, 8000);
        } finally {
            ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of()));
        }
    }

    void assertPaidAsSold(String list, int price) {
        String invoice = sold(manager, sale(list, null, price));
        assertThat(listOfInvoice(invoice)).isEqualTo(list);
        assertThat(amount(bill(invoice), "totalAmount")).isEqualByComparingTo(BigDecimal.valueOf(price));
        assertThat(amount(bill(invoice), "amountResidual")).isEqualByComparingTo("0");
        assertThat(toReview(invoice)).containsExactly(NOT_OFFERED);
    }

    @Test
    @DisplayName("a sale without a chosen list says which list priced it: the one of the day it gets here, whose prices"
            + " it has")
    void listOfAnAutomaticPrice() {
        String own = list("Own", Map.of("validFrom", demoToday().toString()));
        rule(own, Map.of("productId", good, "value", 7700));
        String customer = customerOn(own, "Baker");
        String invoice = sent(op("sale.checkout", cashier, Instant.now().minus(1, ChronoUnit.DAYS), sale(null, customer,
                7700)));
        assertThat(amount(bill(invoice), "totalAmount")).isEqualByComparingTo("7700");
        assertThat(listOfInvoice(invoice)).isEqualTo(own);
        assertThat(toReview(invoice)).isEmpty();
    }

    @Test
    @DisplayName("something that is no list at all is none")
    void noList() {
        for (Object none : List.of("", false, 0)) {
            String invoice = sold(cashier, with(sale(null, null, 9900), "pricelistId", none));
            assertThat(listOfInvoice(invoice)).as(String.valueOf(none)).isEqualTo(shelf);
            assertThat(toReview(invoice)).as(String.valueOf(none)).isEmpty();
        }
    }

    // ------------------------------------------------------------------------------------------------ what a till has

    @Test
    @DisplayName("a till is told which lists a cashier may choose and which one a customer gets from their category;"
            + " one in another currency is not for choosing")
    void whatATillIsTold() {
        String euros = list("Euros", Map.of("tillSelectable", true, "currencyCode", "EUR"));
        Res r = call("GET", "/sync/pull?scopes=priceLists,customerCredit", null, Map.of("X-Device-Token",
                device.get("deviceToken").asString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        JsonNode lists = r.body().get("data").get("priceLists");
        assertThat(row(lists, government).get("tillSelectable").asBoolean()).isTrue();
        assertThat(row(lists, shelf).get("tillSelectable").asBoolean()).as("offered as the default").isFalse();
        assertThat(row(lists, contract).get("tillSelectable").asBoolean()).isFalse();
        JsonNode foreign = row(lists, euros);
        assertThat(foreign == null || !foreign.get("tillSelectable").asBoolean()).isTrue();

        JsonNode customers = r.body().get("data").get("customerCredit");
        assertThat(row(customers, ministry).get("categoryPricelistId").asString()).isEqualTo(government);
        assertThat(row(customers, ministry).get("pricelistId").isNull()).isTrue();
        assertThat(row(customers, regular).get("categoryPricelistId").isNull()).isTrue();
    }

    static JsonNode row(JsonNode rows, String id) {
        for (JsonNode r : rows) {
            if (id.equals(r.get("id").asString())) {
                return r;
            }
        }
        return null;
    }

    @Test
    @DisplayName("with a connection the till's word counts for nothing: the payment does not take it")
    void notOverRest() {
        refused(by(cashier, "/pos/checkout", with(sale(government, null, 8000), "tillApproval", said(manager.id(), null,
                null, "price_list"))), 400, "tillApproval");
    }
}
