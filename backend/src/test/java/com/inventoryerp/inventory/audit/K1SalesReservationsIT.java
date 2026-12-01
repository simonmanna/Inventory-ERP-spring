package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Year;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * K1 (F5, owner policy 2026-12-01): a paid sale drain (here an online POS sale) is never refused for stock reserved for
 * sales orders; when it eats into one it raises exactly one report-only {@code reservation_overdrawn} exception, which
 * does not hold the period close. The report-only integrity check {@code reservations_overdrawn} shows a cell whose
 * active sales-order reservations exceed its on hand. A POS sale and a sales order's delivery racing on the last units
 * end consistent, without a deadlock. Integrity and the GL tie-out are asserted after each scenario.
 */
class K1SalesReservationsIT extends InventoryAuditSupport {

    static final String FLAG = "reservation_overdrawn";
    static final String CHECK = "reservations_overdrawn";

    @Autowired
    PosInvoiceService billing;

    String sessionId;
    String customer;

    @BeforeAll
    void till() {
        String register = okA(201, "POST", "/cash-registers", Map.of("code", "K1REG-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "K1 till")).get("id").asString();
        sessionId = keyed(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0))
                .get("id").asString();
        // Order-timed posting: the order's job issues the stock (the pattern of IprPosRefundRestockIT).
        orgSetting("inventory.stockPostingTiming", "\"at_fulfillment_complete\"");
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"isCustomer\","
                + " \"updatedAt\") VALUES (?, ?, ?, 'K1 customer', false, true, now())").params(customer, org,
                        "K1-C-" + UUID.randomUUID().toString().substring(0, 8)).update();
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

    /** A confirmed sales order of {@code qty} at {@code main} (confirm reserves it). */
    String salesOrder(String product, int qty) {
        String so = okA(201, "POST", "/sales/orders", Map.of("partnerId", customer, "locationId", main, "lines",
                List.of(Map.of("productId", product, "quantity", qty, "unitPrice", 200)))).get("id").asString();
        okA(200, "POST", "/sales/orders/" + so + "/confirm", null);
        return so;
    }

    BigDecimal reserved(String product) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"StockReservation\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"locationId\" = ? AND status = 'active' AND"
                + " \"sourceType\" = 'sales_order_line'").params(org, product, main).query(BigDecimal.class).single());
    }

    /** A POS order of {@code qty} × {@code product}, its stock issued by its job (a sale drain). */
    String issuedOrder(String product, int qty) {
        String orderId = okA(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(new LinkedHashMap<>(Map.of("productId", product,
                        "description", "Item", "quantity", qty, "unitPrice", 100))))).get("id").asString();
        asOrgRun(() -> billing.enqueueStockPosting(orderId, null, null, "at_fulfillment_complete"));
        String job = asOrg(() -> jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                + " \"orderId\" = ?").params(org, orderId).query(String.class).single());
        TenantContext.run(TenantStore.user(org, auditUserId), () -> billing.processStockPostingJob(job));
        return orderId;
    }

    void settle(String orderId, int amount) {
        keyed(200, "POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", amount))));
    }

    List<Map<String, Object>> flags(String product) {
        return asOrg(() -> jdbc.sql("SELECT quantity, status::text AS status, reason, payload::text AS payload FROM"
                + " \"InventoryException\" WHERE \"organizationId\" = ? AND kind = ? AND \"productId\" = ?")
                .params(org, FLAG, product).query().listOfRows());
    }

    BigDecimal ledgerIssued(String product, String referencePrefix) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(-SUM(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"referenceType\" LIKE ?")
                .params(org, product, referencePrefix + "%").query(BigDecimal.class).single());
    }

    /** The {@code inventory_exceptions} item of this year's close checklist (the close gate's own query). */
    JsonNode closeExceptionsItem() {
        String period = asOrg(() -> jdbc.sql("SELECT id FROM \"FiscalPeriod\" WHERE \"organizationId\" = ? AND name = ?")
                .params(org, "FY" + Year.now().getValue()).query(String.class).single());
        for (JsonNode c : okA(200, "GET", "/fiscal-periods/" + period + "/close-checklist", null).get("checks")) {
            if ("inventory_exceptions".equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no inventory_exceptions item");
    }

    /** Rows of the {@code reservations_overdrawn} check for {@code product} (the org holds other tests' cells). */
    static List<JsonNode> overdrawnRows(JsonNode report, String product) {
        List<JsonNode> rows = new java.util.ArrayList<>();
        integrityCheck(report, CHECK).get("rows").forEach(r -> {
            if (product.equals(r.get("productId").asString())) {
                rows.add(r);
            }
        });
        return rows;
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("K1: a POS sale over stock reserved for a sales order succeeds and raises exactly one"
            + " reservation_overdrawn exception, which does not hold the period close")
    void posSaleOverReservedCellIsFlagged() {
        String p = product("K1-POS", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        String so = salesOrder(p, 8);
        assertThat(reserved(p)).as("confirm reserves the order").isEqualByComparingTo("8");
        long closeBefore = closeExceptionsItem().get("count").asLong();

        String orderId = issuedOrder(p, 5);
        settle(orderId, 500);
        assertThat(onHand(p, main)).as("the paid sale is never refused").isEqualByComparingTo("5");
        List<Map<String, Object>> flags = flags(p);
        assertThat(flags).as("exactly one reservation_overdrawn").hasSize(1);
        assertThat((BigDecimal) flags.get(0).get("quantity")).as("3 of the 5 sold were reserved")
                .isEqualByComparingTo("3");
        assertThat(flags.get(0).get("status")).isEqualTo("open");
        assertThat((String) flags.get(0).get("payload")).contains("\"sourceType\": \"pos");
        assertThat(closeExceptionsItem().get("count").asLong()).as("report-only: not a close item")
                .isEqualTo(closeBefore);
        assertThat(overdrawnRows(integrityReport(), p)).as("3 still reserved beyond the 5 left").hasSize(1);
        assertIntegrityGreen();
        assertGlTieOut();

        // A second sale with free stock left (none reserved beyond on hand) raises nothing more.
        okA(200, "POST", "/sales/orders/" + so + "/cancel", Map.of("reason", "K1 done"));
        settle(issuedOrder(p, 1), 100);
        assertThat(flags(p)).hasSize(1);
        assertThat(overdrawnRows(integrityReport(), p)).isEmpty();
        assertIntegrityGreen();
        assertGlTieOut();
    }

    @Test
    @DisplayName("K1: a back-office waste write-off over a cell reserved for a sales order is approved (a physical"
            + " loss is never refused) and raises exactly one reservation_overdrawn")
    void wasteOverReservedCellIsFlagged() {
        String p = product("K1-WST", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 10, 5, null);
        salesOrder(p, 8);
        JsonNode waste = okA(200, "POST", "/inventory/waste", Map.of("locationId", main, "responsibleById",
                auditUserId, "approvedById", auditUserId, "items", List.of(Map.of("productId", p, "qty", 4))));
        okA(200, "POST", "/inventory/waste/" + waste.get("id").asString() + "/approve", null);
        assertThat(onHand(p, main)).as("the write-off is never refused").isEqualByComparingTo("6");
        List<Map<String, Object>> flags = flags(p);
        assertThat(flags).as("exactly one reservation_overdrawn").hasSize(1);
        assertThat((BigDecimal) flags.get(0).get("quantity")).as("2 of the 4 written off were reserved")
                .isEqualByComparingTo("2");
        assertThat((String) flags.get(0).get("reason")).startsWith("Wrote off 2");
        assertIntegrityGreen();
        assertGlTieOut();
    }

    @Test
    @DisplayName("K1: the report-only integrity check reservations_overdrawn lists a cell whose active sales-order"
            + " reservations exceed its on hand, and clears when the order lets go")
    void integrityCheckReservationsOverdrawn() {
        String p = product("K1-INT", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 6, 5, null);
        String so = salesOrder(p, 6);
        assertThat(overdrawnRows(integrityReport(), p)).isEmpty();

        // An issue that does not opt in (a pre-K1 caller) takes 2 of the reserved 6.
        issue(p, main, 2, null);
        JsonNode report = integrityReport();
        JsonNode check = integrityCheck(report, CHECK);
        assertThat(check.get("ok").asBoolean()).as(check.toString()).isFalse();
        List<JsonNode> rows = overdrawnRows(report, p);
        assertThat(rows).as(check.toString()).hasSize(1);
        JsonNode row = rows.get(0);
        assertThat(new BigDecimal(row.get("overdrawn").asString())).isEqualByComparingTo("2");
        assertThat(failingChecks(report, "checks")).as("report-only: the gating checks stay green").isEmpty();

        okA(200, "POST", "/sales/orders/" + so + "/cancel", Map.of("reason", "K1 done"));
        assertThat(overdrawnRows(integrityReport(), p)).isEmpty();
        assertIntegrityGreen();
        assertGlTieOut();
    }

    @Test
    @DisplayName("K1 race: a POS sale and a sales order's delivery issue on the last units at once — no deadlock, the"
            + " stock leaves once per document, the flag matches the order of events, integrity coherent")
    void posSaleVersusSalesOrderDelivery() throws Exception {
        for (int round = 0; round < 3; round++) {
            String p = product("K1-RACE" + round, Map.of("salesPrice", 100, "costPrice", 5));
            receive(p, main, 10, 5, null);
            String so = salesOrder(p, 10);
            assertThat(reserved(p)).isEqualByComparingTo("10");
            JsonNode delivery = keyed(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate",
                    "UK1 " + round));
            String deliveryId = delivery.get("id").asString();

            List<Callable<Object>> racers = List.of(
                    () -> issuedOrder(p, 3),
                    () -> keyedRes("POST", "/sales/deliveries/" + deliveryId + "/issue", null));
            List<Raced<Object>> out = race(Duration.ofSeconds(90), racers);
            assertThat(out.get(0).ok()).as("the POS sale is never refused: " + out.get(0).message()).isTrue();
            Res issued = (Res) out.get(1).value();
            assertThat(out.get(1).ok()).as(out.get(1).message()).isTrue();
            assertThat(issued.status()).as(issued.raw().body()).isLessThan(500);
            drainOutboxFully();

            BigDecimal pos = ledgerIssued(p, "pos");
            BigDecimal delivered = ledgerIssued(p, "fleet_trip");
            assertThat(pos).as("round " + round + ": the sale left once").isEqualByComparingTo("3");
            assertThat(delivered).as("round " + round + ": the delivery issued all or nothing ("
                    + issued.raw().body() + ")").isIn(BigDecimal.ZERO.setScale(delivered.scale()),
                            BigDecimal.TEN.setScale(delivered.scale()));
            if (issued.status() < 300) {
                assertThat(delivered).isEqualByComparingTo("10");
            }
            assertThat(onHand(p, main)).as("conservation").isEqualByComparingTo(BigDecimal.TEN.subtract(pos)
                    .subtract(delivered));
            // The sale ate into the reservation only when it came first (the order still held 10 of 10).
            List<Map<String, Object>> flags = flags(p);
            assertThat(flags.size()).as("round " + round).isLessThanOrEqualTo(1);
            if (!flags.isEmpty()) {
                assertThat((BigDecimal) flags.get(0).get("quantity")).isEqualByComparingTo("3");
            }
            BigDecimal left = reserved(p);
            boolean overdrawn = left.signum() > 0 && left.compareTo(onHand(p, main)) > 0;
            JsonNode report = integrityReport();
            assertThat(overdrawnRows(report, p)).as("round " + round + ": reserved " + left + ", on hand "
                    + onHand(p, main)).hasSize(overdrawn ? 1 : 0);
            assertThat(failingChecks(report, "checks")).as("integrity checks round " + round).isEmpty();
            assertGlTieOut();
            if (left.signum() > 0) {
                okA(200, "POST", "/sales/orders/" + so + "/cancel", Map.of("reason", "K1 race done"));
            }
        }
    }
}
