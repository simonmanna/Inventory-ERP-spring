package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * K-review (independent review of K1–K4): reservation types are measured together (R1), an accepted sale drain over
 * any reservation type is flagged and keeps the gating check green (R2), repair parts follow the caller's branch
 * scope (R3), the repair issue takes the cell locks before its reservation row (R6), reservations are released by
 * delete / cancel / close, and back-office issuers racing for the last free units never overdraw a reservation. Each
 * scenario runs in its own organisation and ends with integrity (report-only checks too) and the GL tie-out green.
 */
class KReviewIT extends InventoryAuditSupport {

    static final String FLAG = "reservation_overdrawn";

    @Autowired
    PosInvoiceService billing;

    String customer;
    String sessionId;

    void fresh() {
        AuditOrg o = newOrg();
        org = o.id();
        orgCode = o.code();
        auditUserId = o.userId();
        auditToken = o.token();
        main = o.main();
        alt = o.alt();
        categoryId = o.categoryId();
        uomId = o.uomId();
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"isCustomer\","
                + " \"updatedAt\") VALUES (?, ?, ?, 'KR customer', false, true, now())").params(customer, org,
                        "KR-C-" + UUID.randomUUID().toString().substring(0, 8)).update();
        sessionId = null;
    }

    // ------------------------------------------------------------------ fixtures

    Res keyedRes(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + auditToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    JsonNode keyed(int status, String method, String path, Object body) {
        Res r = keyedRes(method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    String salesOrder(String product, int qty) {
        String so = okA(201, "POST", "/sales/orders", Map.of("partnerId", customer, "locationId", main, "lines",
                List.of(Map.of("productId", product, "quantity", qty, "unitPrice", 200)))).get("id").asString();
        okA(200, "POST", "/sales/orders/" + so + "/confirm", null);
        return so;
    }

    BigDecimal reserved(String product, String sourceType) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"StockReservation\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"locationId\" = ? AND status = 'active' AND"
                + " \"sourceType\" = ?").params(org, product, main, sourceType).query(BigDecimal.class).single());
    }

    String repairOrder() {
        return okA(201, "POST", "/repair/orders", Map.of("itemType", "Phone", "brand", "Acme", "serialNumber",
                "SN-" + UUID.randomUUID().toString().substring(0, 8))).get("id").asString();
    }

    Res reservePart(String token, String orderId, String productId, int qty, String location) {
        return call("POST", "/repair/orders/" + orderId + "/parts", Map.of("productId", productId, "quantity", qty,
                "locationId", location), token);
    }

    String reservePart(String orderId, String productId, int qty) {
        Res r = reservePart(auditToken, orderId, productId, qty, main);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("id").asString();
    }

    Res directOut(String productId, int qty) {
        return api("POST", "/inventory/direct-stock/out", direct(main, List.of(item(productId, qty, null))));
    }

    BigDecimal available(String productId) {
        return num(okA(200, "GET", "/inventory/reservations/atp?productId=" + productId + "&locationId=" + main, null)
                .get("available"));
    }

    void delivers(String so, int qty, String product) {
        BigDecimal before = onHand(product, main);
        String delivery = keyed(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UKR "
                + UUID.randomUUID().toString().substring(0, 3))).get("id").asString();
        keyed(200, "POST", "/sales/deliveries/" + delivery + "/issue", null);
        assertThat(onHand(product, main)).as("the sales order delivers its reserved quantity")
                .isEqualByComparingTo(before.subtract(BigDecimal.valueOf(qty)));
    }

    void till() {
        String register = okA(201, "POST", "/cash-registers", Map.of("code", "KRREG-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "KR till")).get("id").asString();
        sessionId = keyed(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0))
                .get("id").asString();
        orgSetting("inventory.stockPostingTiming", "\"at_fulfillment_complete\"");
    }

    /** A paid POS sale of {@code qty} × {@code product}, its stock issued by its job (a sale drain). */
    void posSale(String product, int qty) {
        String orderId = okA(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(new LinkedHashMap<>(Map.of("productId", product,
                        "description", "Item", "quantity", qty, "unitPrice", 100))))).get("id").asString();
        asOrgRun(() -> billing.enqueueStockPosting(orderId, null, null, "at_fulfillment_complete"));
        String job = asOrg(() -> jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                + " \"orderId\" = ?").params(org, orderId).query(String.class).single());
        TenantContext.run(TenantStore.user(org, auditUserId), () -> billing.processStockPostingJob(job));
        keyed(200, "POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", qty * 100))));
    }

    List<Map<String, Object>> flags(String product) {
        return asOrg(() -> jdbc.sql("SELECT quantity, reason FROM \"InventoryException\" WHERE \"organizationId\" = ?"
                + " AND kind = ? AND \"productId\" = ?").params(org, FLAG, product).query().listOfRows());
    }

    void green() {
        assertIntegrityGreen(true, "feature_risk", "reservations_overdrawn");
        assertGlTieOut();
    }

    void greenStrict() {
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    // ------------------------------------------------------------------ R1 / R6

    @Test
    @DisplayName("R1: on hand 10, sales order 5 + repair part 5 — a back-office issue of 5 is refused; the repair part"
            + " (R6: holder, consumed after the issue) and the sales order still take their own 5")
    void mixedSalesAndRepairOnOneCell() {
        fresh();
        String p = product("KR-MIX", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String so = salesOrder(p, 5);
        String order = repairOrder();
        String part = reservePart(order, p, 5);
        assertThat(reserved(p, "sales_order_line")).isEqualByComparingTo("5");
        assertThat(reserved(p, "repair_part")).isEqualByComparingTo("5");

        Res taken = directOut(p, 5);
        assertThat(taken.status()).as("a back-office issue may not take units promised to both: " + taken.raw().body())
                .isEqualTo(400);
        assertThat(taken.body().get("message").asString()).isEqualTo("Only 0 of KR-MIX is free in Main Store; 5 is"
                + " reserved for sales orders. Release or deliver those reservations first.");
        assertThat(onHand(p, main)).isEqualByComparingTo("10");

        JsonNode issued = okA(201, "POST", "/repair/parts/" + part + "/issue", Map.of());
        assertThat(issued.get("status").asString()).isEqualTo("issued");
        assertThat(reserved(p, "repair_part")).as("consumed after the issue").isEqualByComparingTo("0");
        assertThat(onHand(p, main)).isEqualByComparingTo("5");
        delivers(so, 5, p);
        assertThat(onHand(p, main)).isEqualByComparingTo("0");
        assertThat(flags(p)).isEmpty();
        greenStrict();
    }

    // ------------------------------------------------------------------ R2

    @Test
    @DisplayName("R2: on hand 5 with a repair part holding 5 — a POS sale of 5 is accepted, flagged, and the gating"
            + " reservations check stays green")
    void posSaleOverRepairReservation() {
        fresh();
        till();
        String p = product("KR-POSR", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 5, 5, null);
        reservePart(repairOrder(), p, 5);
        posSale(p, 5);
        assertThat(onHand(p, main)).as("the paid sale is never refused").isEqualByComparingTo("0");
        List<Map<String, Object>> flags = flags(p);
        assertThat(flags).as("exactly one reservation_overdrawn").hasSize(1);
        assertThat((BigDecimal) flags.get(0).get("quantity")).isEqualByComparingTo("5");
        assertThat((String) flags.get(0).get("reason")).contains("reserved for repair orders");
        green();
    }

    @Test
    @DisplayName("R2: on hand 10 with a sales order 5 and a repair part 5 — a POS sale of 5 is accepted, flagged for 5,"
            + " and the gating reservations check stays green")
    void posSaleOverSalesAndRepairReservations() {
        fresh();
        till();
        String p = product("KR-POSM", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        salesOrder(p, 5);
        reservePart(repairOrder(), p, 5);
        posSale(p, 5);
        assertThat(onHand(p, main)).isEqualByComparingTo("5");
        List<Map<String, Object>> flags = flags(p);
        assertThat(flags).as("exactly one reservation_overdrawn").hasSize(1);
        assertThat((BigDecimal) flags.get(0).get("quantity")).isEqualByComparingTo("5");
        green();
    }

    // ------------------------------------------------------------------ R3

    String scopedUser(List<String> locations) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, org, "KR " + role,
                        Permissions.ALL.toArray(String[]::new)).update();
        String email = "kr-" + UUID.randomUUID().toString().substring(0, 8) + "@audit.test";
        String userId = createUser(org, email, "Scope@12345", role);
        okA(200, "PUT", "/user-data-scopes/" + userId, Map.of("branchIds", List.of(), "locationIds", locations));
        return login(orgCode, email, "Scope@12345");
    }

    @Test
    @DisplayName("R3: a user restricted to one location gets 403 reserving or issuing a repair part at another"
            + " location, and succeeds in their own")
    void repairPartsFollowBranchScope() {
        fresh();
        String p = product("KR-SCOPE", Map.of("costPrice", 5));
        receive(p, main, 10, 5, null);
        receive(p, alt, 10, 5, null);
        String altOnly = scopedUser(List.of(alt));
        String order = repairOrder();

        Res outside = reservePart(altOnly, order, p, 2, main);
        assertThat(outside.status()).as(outside.raw().body()).isEqualTo(403);
        assertThat(reserved(p, "repair_part")).as("nothing reserved at main").isEqualByComparingTo("0");
        assertThat(okA(200, "GET", "/repair/parts?repairOrderId=" + order, null)).as("no part row left").isEmpty();

        Res inside = reservePart(altOnly, order, p, 2, alt);
        assertThat(inside.status()).as(inside.raw().body()).isEqualTo(201);
        String own = inside.body().get("id").asString();

        // an unrestricted user's part at main: the restricted user may not issue it from main
        String mainPart = reservePart(order, p, 3);
        Res issueOutside = call("POST", "/repair/parts/" + mainPart + "/issue", Map.of(), altOnly);
        assertThat(issueOutside.status()).as(issueOutside.raw().body()).isEqualTo(403);
        assertThat(onHand(p, main)).isEqualByComparingTo("10");
        Res issueInside = call("POST", "/repair/parts/" + own + "/issue", Map.of(), altOnly);
        assertThat(issueInside.status()).as(issueInside.raw().body()).isEqualTo(201);
        assertThat(onHand(p, alt)).isEqualByComparingTo("8");
        greenStrict();
    }

    // ------------------------------------------------------------------ release

    @Test
    @DisplayName("Release: a repair part's reservation is released by part delete, order cancel and order close; free"
            + " stock comes back each time and integrity stays green")
    void repairReservationsAreReleased() {
        fresh();
        String p = product("KR-REL", Map.of("costPrice", 5));
        receive(p, main, 10, 5, null);
        String order = repairOrder();

        String deleted = reservePart(order, p, 4);
        assertThat(available(p)).isEqualByComparingTo("6");
        okA(200, "DELETE", "/repair/parts/" + deleted, null);
        assertThat(available(p)).as("after delete").isEqualByComparingTo("10");
        greenStrict();

        reservePart(order, p, 3);
        assertThat(available(p)).isEqualByComparingTo("7");
        okA(201, "POST", "/repair/orders/" + order + "/transition", Map.of("status", "cancelled"));
        assertThat(available(p)).as("after cancel").isEqualByComparingTo("10");
        greenStrict();

        String closing = repairOrder();
        reservePart(closing, p, 5);
        assertThat(available(p)).isEqualByComparingTo("5");
        for (String s : List.of("diagnosis", "waiting_approval", "approved", "repairing", "testing", "ready_pickup",
                "delivered", "closed")) {
            okA(201, "POST", "/repair/orders/" + closing + "/transition", Map.of("status", s));
        }
        assertThat(available(p)).as("after close").isEqualByComparingTo("10");
        assertThat(reserved(p, "repair_part")).isEqualByComparingTo("0");
        assertThat(directOut(p, 10).status()).as("all of it is free again").isEqualTo(200);
        greenStrict();
    }

    // ------------------------------------------------------------------ race

    @Test
    @DisplayName("Race: a repair issue and two back-office stock-outs compete for the last free units of a cell that"
            + " also holds a sales-order reservation — no deadlock or 409, exactly the free quantity leaves, nothing"
            + " reserved is overdrawn, integrity and GL green (5 rounds)")
    void backOfficeIssuersRaceForFreeUnits() throws Exception {
        fresh();
        for (int round = 0; round < 5; round++) {
            String p = product("KR-RACE" + round, Map.of("salesPrice", 100, "costPrice", 5));
            receive(p, main, 10, 5, null);
            String so = salesOrder(p, 6);
            String part = reservePart(repairOrder(), p, 2);
            // free for a back-office issuer: 10 − 6 (sales order) − 2 (repair part) = 2

            List<Callable<Res>> racers = List.of(
                    () -> api("POST", "/repair/parts/" + part + "/issue", Map.of()),
                    () -> directOut(p, 2),
                    () -> directOut(p, 2));
            List<Raced<Res>> out = race(Duration.ofSeconds(90), racers);
            List<Integer> statuses = new ArrayList<>();
            for (Raced<Res> r : out) {
                assertThat(r.ok()).as("round " + round + ": " + r.message()).isTrue();
                String body = r.value().raw().body() == null ? "" : r.value().raw().body().toLowerCase();
                assertThat(r.value().status()).as("round " + round + ": no 409 / 5xx: " + body).isIn(200, 201, 400);
                assertThat(body).doesNotContain("deadlock").doesNotContain("collided with a concurrent update");
                statuses.add(r.value().status());
            }
            assertThat(statuses.get(0)).as("round " + round + ": the repair part takes its own reservation")
                    .isEqualTo(201);
            assertThat(statuses.subList(1, 3).stream().filter(s -> s == 200).count())
                    .as("round " + round + ": exactly one stock-out fits the free 2").isEqualTo(1);
            assertThat(onHand(p, main)).as("round " + round + ": exactly the free quantity left")
                    .isEqualByComparingTo("6");
            assertThat(reserved(p, "sales_order_line")).isEqualByComparingTo("6");
            assertThat(flags(p)).as("a refusing path never overdraws").isEmpty();
            greenStrict();
            delivers(so, 6, p);
        }
        greenStrict();
    }
}
