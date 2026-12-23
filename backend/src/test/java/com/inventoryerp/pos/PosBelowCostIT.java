package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * R-series (docs/spec/pos-retail.md "Selling below cost" and "Shift handovers", owner decisions 2026-12-23): a till
 * line below cost needs a manager and a reason on every way a sale is paid, and leaves a record; a store manager hands
 * a cashier's shift over, and the record says who, to whom and with what cash.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosBelowCostIT extends ApiTestSupport {

    static final String PRICER_PIN = "739164";
    static final String DISCOUNTER_PIN = "284613";
    static final String NEXT_PIN = "550918";

    @Autowired
    StockService stock;

    String sfx;
    String adminId;
    String warehouseId;
    /** Costs 6,137, sells at 10,000. */
    String goodId;
    /** Costs 6,137, sells at 5,000. */
    String lossId;
    String comboId;
    String cashierId;
    String cashier;
    String pricerId;
    String pricer;
    String discounterId;
    String registerId;
    String sessionId;
    final List<String> registers = new ArrayList<>();

    record Who(String id, String token) {}

    Res keyed(String token, String method, String path, Object body) {
        return keyed(token, UUID.randomUUID().toString(), method, path, body);
    }

    Res keyed(String token, String key, String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key", key));
    }

    Who user(String name, String pin, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, name + "-" + role, permissions).update();
        String email = name.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";
        String id = createUser(demoOrg, email, "BelowCost@12345", role);
        jdbc.sql("UPDATE \"User\" SET \"firstName\" = ?, \"lastName\" = ? WHERE id = ?").params(name, sfx, id).update();
        if (pin != null) {
            jdbc.sql("UPDATE \"User\" SET \"pinHash\" = ? WHERE id = ?").params(passwords.hash(pin), id).update();
        }
        return new Who(id, login("DEMO", email, "BelowCost@12345"));
    }

    String product(String name, int price, int cost, int onHand) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"stockPolicy\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, 'stockable', true, 'AVCO', 0, ?, 'warn', now())").params(id, demoOrg,
                        "BLC-" + UUID.randomUUID().toString().substring(0, 8), name + " " + sfx, price).update();
        StockMove in = StockMove.of(id, warehouseId, BigDecimal.valueOf(onHand)).unitCost(BigDecimal.valueOf(cost));
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(in));
        return id;
    }

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        warehouseId = pinPosWarehouse();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        goodId = product("Good", 10000, 6137, 50);
        lossId = product("Loss", 5000, 6137, 50);
        comboId = ok(201, "POST", "/pos/modifiers/combos", Map.of("name", "Pair " + sfx, "price", 9000, "items",
                List.of(Map.of("productId", goodId, "quantity", 2)))).get("id").asString();
        Who c = user("Peter", null, "cash_session:open", "cash_session:read", "pos:access", "pos:checkout", "pos:read");
        cashierId = c.id();
        cashier = c.token();
        Who p = user("Martha", PRICER_PIN, "cash_session:open", "cash_session:read", "cash_session:close",
                "cash_session:approve_variance", "pos:access", "pos:checkout", "pos:read", "pos:override",
                "pos:price_override", "pos:discount", "pos:reports", "pos:close_session");
        pricerId = p.id();
        pricer = p.token();
        discounterId = user("Dora", DISCOUNTER_PIN, "pos:access", "pos:read", "pos:override", "pos:discount").id();
        registerId = register("BLC-" + sfx);
        sessionId = open(cashier, registerId, 0);
    }

    String register(String code) {
        String id = ok(201, "POST", "/cash-registers", Map.of("code", code, "name", "Till " + code)).get("id").asString();
        registers.add(id);
        return id;
    }

    String open(String token, String register, int openingFloat) {
        Res opened = keyed(token, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat",
                openingFloat));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    @AfterAll
    void restore() {
        ask(false);
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    void ask(boolean on) {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("belowCostRequiresApproval", on)));
    }

    Map<String, Object> line(String productId, int qty, int price) {
        return new LinkedHashMap<>(Map.of("productId", productId, "description", "Item " + productId.substring(0, 4),
                "quantity", qty, "unitPrice", price));
    }

    Map<String, Object> sale(List<Map<String, Object>> lines, int amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", sessionId);
        body.put("lines", lines);
        body.put("tenders", List.of(Map.of("method", "cash", "amount", amount)));
        return body;
    }

    static Map<String, Object> approved(Map<String, Object> body, String managerId, String pin, String reason) {
        Map<String, Object> out = new LinkedHashMap<>(body);
        out.put("overrideById", managerId);
        out.put("overridePin", pin);
        if (reason != null) {
            out.put("belowCostReason", reason);
        }
        return out;
    }

    /** The below-cost record of an invoice, or null. */
    JsonNode recordOf(String invoiceId) {
        String json = jdbc.sql("SELECT \"newValues\"::text FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity ="
                + " 'Invoice' AND \"entityId\" = ? AND \"newValues\"->>'kind' = 'below_cost_sale'").params(demoOrg, invoiceId)
                .query(String.class).optional().orElse(null);
        return json == null ? null : mapper.readTree(json);
    }

    JsonNode quote(List<Map<String, Object>> lines) {
        Res q = call("POST", "/pos/orders/quote", Map.of("cashSessionId", sessionId, "lines", lines), cashier);
        assertThat(q.status()).as(q.raw().body()).isEqualTo(201);
        return q.body();
    }

    long ordersOfTheShift() {
        return jdbc.sql("SELECT count(*) FROM \"Order\" WHERE \"cashSessionId\" = ?").param(sessionId).query(Long.class)
                .single();
    }

    @Test
    @Order(1)
    @DisplayName("a company that did not ask sells below cost as before: nothing in the quote, no approval, no record")
    void offByDefault() {
        assertThat(ok(200, "GET", "/pos/settings", null).get("retail").get("belowCostRequiresApproval").asBoolean())
                .isFalse();
        assertThat(quote(List.of(line(lossId, 1, 5000))).get("authority").has("belowCostLines")).isFalse();
        Res sold = keyed(cashier, "POST", "/pos/checkout", sale(List.of(line(lossId, 1, 5000)), 5000));
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        assertThat(recordOf(sold.body().get("invoiceId").asString())).isNull();
    }

    @Test
    @Order(2)
    @DisplayName("the switch is a till setting whose change is in the audit trail, old and new")
    void switchedOnAndAudited() {
        ask(true);
        assertThat(ok(200, "GET", "/pos/settings", null).get("retail").get("belowCostRequiresApproval").asBoolean())
                .isTrue();
        Map<String, Object> row = jdbc.sql("SELECT \"oldValues\"::text AS was, \"newValues\"::text AS now, \"actorId\""
                + " FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity = 'PosSettings' ORDER BY \"createdAt\" DESC, id"
                + " LIMIT 1").param(demoOrg).query().singleRow();
        assertThat(mapper.readTree((String) row.get("now")).get("retail").get("belowCostRequiresApproval").asBoolean())
                .isTrue();
        assertThat(mapper.readTree((String) row.get("was")).path("retail").path("belowCostRequiresApproval")
                .asBoolean(false)).isFalse();
        assertThat(row.get("actorId")).isEqualTo(adminId);
        long rows = settingRows();
        ask(true);
        assertThat(settingRows()).as("a save that changes nothing leaves no row").isEqualTo(rows);
    }

    long settingRows() {
        return jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity = 'PosSettings'")
                .param(demoOrg).query(Long.class).single();
    }

    @Test
    @Order(3)
    @DisplayName("the quote names the lines below cost and never the cost: the price itself, a discount, a bill discount, a combo")
    void quoteNamesTheLines() {
        JsonNode q = quote(List.of(line(goodId, 1, 10000), line(lossId, 3, 5000)));
        assertThat(q.get("authority").get("belowCostLines").toString()).isEqualTo("[1]");
        assertThat(q.toString()).as("what an item costs is not told").doesNotContain("6137").doesNotContain("cost\"")
                .doesNotContain("18411");

        Map<String, Object> cheap = line(goodId, 1, 10000);
        cheap.put("discountPercent", 39);
        cheap.put("discountReason", "Clearance");
        assertThat(quote(List.of(cheap)).get("authority").get("belowCostLines").toString()).isEqualTo("[0]");
        cheap.put("discountPercent", 38);
        assertThat(quote(List.of(cheap)).get("authority").has("belowCostLines")).as("6,200 is above 6,137").isFalse();

        // each line on its own: what the other line earns does not hide it, and a bill discount reaches every line
        Res billDiscount = call("POST", "/pos/orders/quote", Map.of("cashSessionId", sessionId, "lines",
                List.of(line(goodId, 1, 10000), line(goodId, 4, 10000)), "transactionDiscountType", "fixed_amount",
                "transactionDiscountAmount", 20000, "discountReason", "Clearance"), cashier);
        assertThat(billDiscount.body().get("authority").get("belowCostLines").toString()).isEqualTo("[0,1]");

        Map<String, Object> pair = new LinkedHashMap<>(Map.of("comboId", comboId, "description", "Pair", "quantity", 1,
                "unitPrice", 9000));
        assertThat(quote(List.of(pair)).get("authority").get("belowCostLines").toString())
                .as("two of 6,137 for 9,000").isEqualTo("[0]");
    }

    @Test
    @Order(4)
    @DisplayName("checkout: refused without a manager, without a reason, and with a manager who may not change prices;"
            + " nothing is written until it is approved")
    void checkoutNeedsManagerAndReason() {
        Map<String, Object> body = sale(List.of(line(lossId, 2, 5000)), 10000);
        long before = ordersOfTheShift();
        Res plain = keyed(cashier, "POST", "/pos/checkout", body);
        assertThat(plain.status()).as(plain.raw().body()).isEqualTo(403);
        assertThat(plain.body().get("message").asString()).startsWith(
                "Selling below cost requires manager approval and PIN: Item ");
        assertThat(plain.raw().body()).doesNotContain("6137");
        Res noReason = keyed(cashier, "POST", "/pos/checkout", approved(body, pricerId, PRICER_PIN, "  "));
        assertThat(noReason.status()).as(noReason.raw().body()).isEqualTo(400);
        assertThat(noReason.body().get("message").asString()).startsWith("A reason for selling below cost is required");
        Res notHers = keyed(cashier, "POST", "/pos/checkout", approved(body, discounterId, DISCOUNTER_PIN, "Damaged"));
        assertThat(notHers.status()).as(notHers.raw().body()).isEqualTo(401);
        Res wrongPin = keyed(cashier, "POST", "/pos/checkout", approved(body, pricerId, "000000", "Damaged"));
        assertThat(wrongPin.status()).as(wrongPin.raw().body()).isEqualTo(401);
        assertThat(ordersOfTheShift()).as("a refusal leaves no order behind").isEqualTo(before);

        Res sold = keyed(cashier, "POST", "/pos/checkout", approved(body, pricerId, PRICER_PIN, " Damaged labels "));
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        JsonNode rec = recordOf(sold.body().get("invoiceId").asString());
        assertThat(rec).isNotNull();
        assertThat(rec.get("reason").asString()).isEqualTo("Damaged labels");
        assertThat(rec.get("approved").asBoolean()).isTrue();
        assertThat(rec.get("approvedById").asString()).isEqualTo(pricerId);
        assertThat(rec.get("net").asString()).isEqualTo("10000");
        assertThat(rec.get("cost").asString()).isEqualTo("12274");
        assertThat(rec.get("loss").asString()).isEqualTo("2274");
        assertThat(rec.get("lines")).hasSize(1);
        assertThat(rec.get("lines").get(0).get("quantity").asString()).isEqualTo("2");
        Map<String, Object> row = jdbc.sql("SELECT \"actorId\", action::text AS action FROM \"AuditLog\" WHERE entity ="
                + " 'Invoice' AND \"entityId\" = ? AND \"newValues\"->>'kind' = 'below_cost_sale'")
                .param(sold.body().get("invoiceId").asString()).query().singleRow();
        assertThat(row.get("actorId")).as("who sold it").isEqualTo(cashierId);
        assertThat(row.get("action")).isEqualTo("approve");
    }

    @Test
    @Order(5)
    @DisplayName("a manager at the till approves like anybody else; a sale at or above cost asks nobody")
    void managersAreAskedToo() {
        String till = register("BLM-" + sfx);
        Map<String, Object> body = sale(List.of(line(lossId, 1, 5000)), 5000);
        body.put("cashSessionId", open(pricer, till, 0));
        assertThat(keyed(pricer, "POST", "/pos/checkout", body).status()).isEqualTo(403);
        Res own = keyed(pricer, "POST", "/pos/checkout", approved(body, pricerId, PRICER_PIN, "Staff purchase"));
        assertThat(own.status()).as(own.raw().body()).isEqualTo(200);

        Res normal = keyed(cashier, "POST", "/pos/checkout", sale(List.of(line(goodId, 1, 10000)), 10000));
        assertThat(normal.status()).as(normal.raw().body()).isEqualTo(200);
        assertThat(recordOf(normal.body().get("invoiceId").asString())).isNull();
    }

    @Test
    @Order(6)
    @DisplayName("one approval of the sale covers its discount, its changed price and the line below cost")
    void oneApprovalForTheSale() throws Exception {
        JsonNode mode = ok(200, "GET", "/pos/settings", null).get("posMode");
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail")); // the till that may change prices
        Map<String, Object> changed = line(goodId, 1, 10000);
        changed.put("overridePrice", 4000);
        changed.put("priceOverrideReason", "Price match");
        Map<String, Object> cheap = line(goodId, 1, 10000);
        cheap.put("discountPercent", 50);
        cheap.put("discountReason", "Clearance");
        Map<String, Object> body = sale(List.of(changed, cheap), 9000);
        body.put("overrideById", pricerId);
        body.put("belowCostReason", "Clearance");
        String key = UUID.randomUUID().toString();
        Res grant = call("POST", "/pos/operation-approval", Map.of("managerId", pricerId, "pin", PRICER_PIN,
                "operationKey", key, "endpoint", "/pos/checkout", "payload", body, "overrideKind", "below_cost"), cashier);
        assertThat(grant.status()).as(grant.raw().body()).isEqualTo(201);
        body.put("approvalToken", grant.body().get("approvalToken").asString());
        Res sold = keyed(cashier, key, "POST", "/pos/checkout", body);
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", mode == null || mode.isNull() ? "cafe" : mode.asString()));
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        JsonNode rec = recordOf(sold.body().get("invoiceId").asString());
        assertThat(rec.get("lines")).hasSize(2);
        assertThat(rec.get("approvedById").asString()).isEqualTo(pricerId);

        // the approval belongs to this sale: another reason is another payload (refused in plain text, as in Nest)
        Map<String, Object> other = new LinkedHashMap<>(body);
        other.put("belowCostReason", "Something else");
        HttpResponse<String> reused = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                + "/api/v1/pos/checkout")).header("Authorization", "Bearer " + cashier).header("Content-Type",
                "application/json").header("Idempotency-Key", UUID.randomUUID().toString()).POST(
                HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(other))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(reused.statusCode()).as(reused.body()).isEqualTo(403);
        assertThat(reused.body()).contains("does not match this operation");
    }

    @Test
    @Order(7)
    @DisplayName("a saved order: refused before anything of the payment is written, paid once approved")
    void savedOrder() {
        String customer = ok(201, "POST", "/partners", Map.of("name", "Regular " + sfx, "isCustomer", true)).get("id")
                .asString();
        Res saved = call("POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId", sessionId,
                "lines", List.of(line(lossId, 1, 5000), line(goodId, 1, 10000))), cashier);
        assertThat(saved.status()).as(saved.raw().body()).isEqualTo(201);
        String orderId = saved.body().get("id").asString();
        Map<String, Object> pay = new LinkedHashMap<>(Map.of("cashSessionId", sessionId, "partnerId", customer, "tenders",
                List.of(Map.of("method", "cash", "amount", 15000))));
        Res refused = keyed(cashier, "POST", "/pos/orders/" + orderId + "/settle", pay);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        assertThat(jdbc.sql("SELECT count(*) FROM \"Order\" WHERE id = ? AND \"partnerId\" = ?").params(orderId, customer)
                .query(Long.class).single()).as("the customer is not attached by a refused payment").isZero();
        // the plain bill of the order is a way to sell it too
        Res billed = keyed(cashier, "POST", "/pos/orders/" + orderId + "/invoice", Map.of("cashSessionId", sessionId));
        assertThat(billed.status()).as(billed.raw().body()).isEqualTo(403);

        Res paid = keyed(cashier, "POST", "/pos/orders/" + orderId + "/settle", approved(pay, pricerId, PRICER_PIN,
                "Short date"));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        JsonNode rec = recordOf(paid.body().get("invoiceId").asString());
        assertThat(rec.get("lines")).as("only the line below cost").hasSize(1);
        assertThat(rec.get("lines").get(0).get("productId").asString()).isEqualTo(lossId);
    }

    @Test
    @Order(8)
    @DisplayName("a split bill with such a line is paid with the approval and reason on that bill")
    void splitBill() {
        int n = 700_000 + (int) (Math.random() * 90_000);
        String table = ok(201, "POST", "/pos/tables", Map.of("name", "Below " + n, "number", n)).get("id").asString();
        ok(201, "POST", "/pos/tabs/" + table + "/save", Map.of("cashSessionId", sessionId, "lines",
                List.of(line(lossId, 2, 5000)), "newRound", true));
        JsonNode state = ok(201, "POST", "/pos/tabs/" + table + "/split/equal", Map.of("count", 2));
        String bill = state.get("bills").get(0).get("id").asString();
        Map<String, Object> pay = Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", 5000)));
        Res refused = keyed(cashier, "POST", "/pos/split-bills/" + bill + "/settle", pay);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        Res paid = keyed(cashier, "POST", "/pos/split-bills/" + bill + "/settle", approved(pay, pricerId, PRICER_PIN,
                "Happy hour"));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        assertThat(recordOf(paid.body().get("invoiceId").asString()).get("reason").asString()).isEqualTo("Happy hour");
    }

    @Test
    @Order(9)
    @DisplayName("a sale an offline till already made is kept and recorded as not approved, never refused")
    void offlineSaleIsKept() {
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Below cost till " + sfx, "platform",
                "android"));
        String provisional = "BLC-OFF-" + sfx;
        Map<String, Object> payload = sale(List.of(line(lossId, 1, 5000)), 5000);
        payload.put("clientId", "sale-" + UUID.randomUUID());
        payload.put("provisionalNumber", provisional);
        payload.put("amountTendered", 5000);
        Map<String, Object> op = new LinkedHashMap<>(Map.of("opId", payload.get("clientId"), "deviceSeq", 1, "type",
                "sale.checkout", "actorUserId", cashierId, "occurredAt",
                java.time.Instant.now().minusSeconds(300).toString(), "payload", payload));
        Res r = call("POST", "/sync/push", Map.of("deviceId", device.get("id").asString(), "ops", List.of(op)),
                Map.of("X-Device-Token", device.get("deviceToken").asString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        assertThat(r.body().get("results").get(0).get("status").asString()).as(r.body().toString()).isEqualTo("applied");
        JsonNode rec = recordOf(jdbc.sql("SELECT id FROM \"Invoice\" WHERE \"organizationId\" = ? AND"
                + " \"provisionalNumber\" = ?").params(demoOrg, provisional).query(String.class).single());
        assertThat(rec.get("approved").asBoolean()).isFalse();
        assertThat(rec.get("problem").asString()).isEqualTo("no manager approval");
        assertThat(rec.path("approvedById").isNull() || rec.path("approvedById").isMissingNode()).isTrue();
    }

    @Test
    @Order(10)
    @DisplayName("the report: each line with its reason and who approved it; cost and loss only for who may see costs")
    void report() {
        String day = demoToday().toString();
        String path = "/pos/reports/below-cost-sales?fromDate=" + day + "&toDate=" + day;
        assertThat(call("GET", path, null, cashier).status()).isEqualTo(403);
        Res forManager = call("GET", path + "&cashierId=" + cashierId, null, pricer);
        assertThat(forManager.status()).as(forManager.raw().body()).isEqualTo(200);
        assertThat(forManager.raw().body()).as("a store manager does not see what items cost").doesNotContain("6137");
        List<JsonNode> mine = new ArrayList<>();
        ok(200, "GET", path + "&cashierId=" + cashierId, null).forEach(mine::add);
        assertThat(mine).as("2 + 1 + 1 + 1 + 1 lines of the sales above").hasSize(6);
        JsonNode first = mine.stream().filter(x -> "Damaged labels".equals(x.get("reason").asString(""))).findFirst()
                .orElseThrow();
        assertThat(first.get("net").asString()).isEqualTo("10000.00");
        assertThat(first.get("cost").asString()).isEqualTo("12274.00");
        assertThat(first.get("loss").asString()).isEqualTo("2274.00");
        assertThat(first.get("cashierName").asString()).isEqualTo("Peter " + sfx);
        assertThat(first.get("approvedByName").asString()).isEqualTo("Martha " + sfx);
        assertThat(first.get("registerName").asString()).contains("BLC-" + sfx);
        assertThat(mine).filteredOn(x -> !x.get("approved").asBoolean()).as("the offline sale").hasSize(1);
    }

    @Test
    @Order(11)
    @DisplayName("a store manager hands a cashier's shift to the next one; the record names both, the manager and the cash")
    void handoverRecord() {
        ask(false);
        releaseHeldOrders();
        String till = register("BLH-" + sfx);
        String outgoing = open(cashier, till, 0);
        Map<String, Object> body = sale(List.of(line(goodId, 1, 10000)), 10000);
        body.put("cashSessionId", outgoing);
        assertThat(keyed(cashier, "POST", "/pos/checkout", body).status()).isEqualTo(200);
        Who next = user("Joyce", NEXT_PIN, "cash_session:open", "cash_session:read", "pos:access", "pos:checkout",
                "pos:read");
        Map<String, Object> handover = new LinkedHashMap<>(Map.of("cashRegisterId", till, "closingCounted", 9500,
                "incomingUserId", next.id(), "incomingPin", NEXT_PIN, "approvedById", pricerId, "managerPin", PRICER_PIN,
                "varianceReason", "Coins short"));
        handover.put("uncountedAccounts", uncountedTenders());
        assertThat(keyed(cashier, "POST", "/pos/shift/handover", handover).status())
                .as("a cashier cannot hand over by themselves").isEqualTo(403);
        Res done = keyed(pricer, "POST", "/pos/shift/handover", handover);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);

        String day = demoToday().toString();
        String path = "/pos/reports/shift-handovers?fromDate=" + day + "&toDate=" + day + "&registerId=" + till;
        assertThat(call("GET", path, null, cashier).status()).isEqualTo(403);
        Res listed = call("GET", path, null, pricer);
        assertThat(listed.status()).as(listed.raw().body()).isEqualTo(200);
        assertThat(listed.body()).hasSize(1);
        JsonNode h = listed.body().get(0);
        assertThat(h.get("outgoingCashierName").asString()).isEqualTo("Peter " + sfx);
        assertThat(h.get("incomingCashierName").asString()).isEqualTo("Joyce " + sfx);
        assertThat(h.get("approvedByName").asString()).isEqualTo("Martha " + sfx);
        assertThat(h.get("recordedByName").asString()).isEqualTo("Martha " + sfx);
        assertThat(h.get("openingFloat").asString()).isEqualTo("0.00");
        assertThat(h.get("expected").asString()).isEqualTo("10000.00");
        assertThat(h.get("counted").asString()).isEqualTo("9500.00");
        assertThat(h.get("difference").asString()).isEqualTo("-500.00");
        assertThat(h.get("varianceReason").asString()).isEqualTo("Coins short");
        assertThat(h.get("carriedCash").asString()).isEqualTo("9500.00");
        assertThat(h.get("outgoingSessionId").asString()).isEqualTo(outgoing);
        assertThat(h.get("incomingSessionId").asString()).isEqualTo(done.body().get("incomingSessionId").asString());
        assertThat(h.get("registerName").asString()).contains("BLH-" + sfx);
        assertThat(h.get("handedOverAt").asString()).isNotBlank();
    }

    @Test
    @Order(12)
    @DisplayName("another company sees neither list of this one")
    void tenantIsolation() {
        String day = demoToday().toString();
        for (String report : List.of("below-cost-sales", "shift-handovers")) {
            Res r = call("GET", "/pos/reports/" + report + "?fromDate=" + day + "&toDate=" + day, null, otherToken);
            assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
            assertThat(r.body()).as(report).isEmpty();
        }
    }
}
