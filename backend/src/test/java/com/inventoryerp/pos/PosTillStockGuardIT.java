package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * POS readiness W2 (2026-12-14): what the stock engine would refuse when a sale's stock is posted is refused at the
 * till, before the bill and the payment. An item with stock policy {@code block} that the till's location cannot cover
 * used to sell and then fail in the stock job, after the customer had paid; a till without an active stock location
 * failed the stock of every sale the same way.
 */
class PosTillStockGuardIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    String sfx;
    String adminId;
    String warehouseId;
    final List<String> registers = new ArrayList<>();
    final List<String> orders = new ArrayList<>();
    String sessionId;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        warehouseId = pinPosWarehouse();
        ok(200, "PUT", "/settings/inventory.stockPostingTiming", Map.of("value", "at_invoice"));
        sessionId = openShift(register("TSG-" + sfx, null));
    }

    @AfterAll
    void cleanup() {
        for (String o : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status::text NOT IN ('closed', 'cancelled')")
                    .param(o).update();
        }
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    Res keyed(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    String register(String code, String locationId) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("code", code, "name", "Guard till " + code));
        if (locationId != null) {
            body.put("locationId", locationId);
        }
        String id = ok(201, "POST", "/cash-registers", body).get("id").asString();
        registers.add(id);
        return id;
    }

    String openShift(String registerId) {
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    /** A stocked product with the given stock policy; {@code lots} = lot-tracked (received as one lot). */
    String product(String name, String policy, boolean lots, int onHand) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"stockPolicy\", \"batchTracking\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, 'stockable', true, 'AVCO', 0, 100, '" + policy + "', ?, now())").params(id,
                        demoOrg, "TSG-" + UUID.randomUUID().toString().substring(0, 8), name + " " + sfx, lots).update();
        if (onHand > 0) {
            StockMove in = StockMove.of(id, warehouseId, BigDecimal.valueOf(onHand)).unitCost(BigDecimal.TEN);
            if (lots) {
                in.batchNumber = "L-" + sfx;
            }
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(in));
        }
        return id;
    }

    String order(String session, String productId, int quantity) {
        String id = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                session, "lines", List.of(Map.of("productId", productId, "description", "Item", "quantity", quantity,
                        "unitPrice", 100)))).get("id").asString();
        orders.add(id);
        return id;
    }

    Res settle(String session, String orderId, int total) {
        return keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", session, "tenders",
                List.of(Map.of("method", "cash", "amount", total))));
    }

    long invoicesOf(String orderId) {
        return jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"orderId\" = ?").param(orderId).query(Long.class)
                .single();
    }

    @Test
    @DisplayName("a block-policy item the till cannot cover is refused before the bill and the payment; one it can"
            + " cover sells")
    void blockItemRefusedBeforePayment() {
        String blocked = product("Blocked", "block", true, 1);
        String tooMany = order(sessionId, blocked, 2);
        Res refused = settle(sessionId, tooMany, 200);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.body().get("message").asString()).contains("Insufficient stock for Blocked " + sfx)
                .contains("on hand 1").contains("requested 2");
        assertThat(invoicesOf(tooMany)).as("no bill was written").isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM \"StockPostingJob\" WHERE \"orderId\" = ?").param(tooMany)
                .query(Long.class).single()).as("and no stock job was left to fail").isZero();
        // the payment had passed its own checks by then; they write nothing, so the till is told that nothing was booked
        assertThat(refused.body().path("safeToRetry").asBoolean(false)).as(refused.raw().body()).isTrue();

        String one = order(sessionId, blocked, 1);
        Res sold = settle(sessionId, one, 100);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
        assertThat(invoicesOf(one)).isEqualTo(1);
    }

    @Test
    @DisplayName("an item that only warns still sells short, as before")
    void warnItemStillSells() {
        String warned = product("Warned", "warn", false, 0);
        String orderId = order(sessionId, warned, 1);
        Res sold = settle(sessionId, orderId, 100);
        assertThat(sold.status()).as(sold.raw().body()).isEqualTo(200);
    }

    @Test
    @DisplayName("a register whose stock location was switched off: no new shift opens on it, and a shift already"
            + " open refuses a sale of stock instead of failing its stock afterwards")
    void inactiveTillLocation() {
        String location = ok(201, "POST", "/inventory/locations", Map.of("code", "TSG-" + sfx, "name",
                "Guard store " + sfx, "type", "warehouse")).get("id").asString();
        try {
            String open = register("TSGA-" + sfx, location);
            String later = register("TSGB-" + sfx, location);
            String session = openShift(open);
            jdbc.sql("UPDATE \"InventoryLocation\" SET \"isActive\" = false WHERE id = ?").param(location).update();

            Res noShift = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", later, "openingFloat", 0));
            assertThat(noShift.status()).as(noShift.raw().body()).isEqualTo(400);
            assertThat(noShift.body().get("message").asString()).contains("is no longer active");

            String item = product("Shelf", "warn", false, 5);
            String orderId = order(session, item, 1);
            Res refused = settle(session, orderId, 100);
            assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
            assertThat(refused.body().get("message").asString()).contains("no active stock location");
            assertThat(invoicesOf(orderId)).isZero();
        } finally {
            jdbc.sql("UPDATE \"InventoryLocation\" SET \"isActive\" = false, \"deletedAt\" = now() WHERE id = ?")
                    .param(location).update();
        }
    }

    @Test
    @DisplayName("a register cannot name a stock location of another branch")
    void locationOfAnotherBranch() {
        List<String> branches = List.of(
                ok(201, "POST", "/branches", Map.of("code", "TSGA-" + sfx, "name", "Guard branch A " + sfx)).get("id")
                        .asString(),
                ok(201, "POST", "/branches", Map.of("code", "TSGB-" + sfx, "name", "Guard branch B " + sfx)).get("id")
                        .asString());
        String location = ok(201, "POST", "/inventory/locations", Map.of("code", "TSGX-" + sfx, "name",
                "Branch store " + sfx, "type", "warehouse")).get("id").asString();
        try {
            jdbc.sql("UPDATE \"InventoryLocation\" SET \"branchId\" = ? WHERE id = ?").params(branches.get(0), location)
                    .update();
            Res other = as("POST", "/cash-registers", Map.of("code", "TSGX-" + sfx, "name", "Other branch till",
                    "locationId", location, "branchId", branches.get(1)));
            assertThat(other.status()).as(other.raw().body()).isEqualTo(400);
            assertThat(other.body().get("message").asString())
                    .isEqualTo("The register's stock location belongs to another branch");

            Res same = as("POST", "/cash-registers", Map.of("code", "TSGY-" + sfx, "name", "Same branch till",
                    "locationId", location, "branchId", branches.get(0)));
            assertThat(same.status()).as(same.raw().body()).isEqualTo(201);
            registers.add(same.body().get("id").asString());
        } finally {
            jdbc.sql("UPDATE \"InventoryLocation\" SET \"isActive\" = false, \"deletedAt\" = now() WHERE id = ?")
                    .param(location).update();
        }
    }
}
