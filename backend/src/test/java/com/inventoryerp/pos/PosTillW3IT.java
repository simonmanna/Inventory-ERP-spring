package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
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
import tools.jackson.databind.JsonNode;

/**
 * POS terminals readiness W3: what the till screens need from the server. The safe and bank accounts a cashier may
 * send drawer cash to ({@code /cash-sessions/{id}/drop-targets}), the stock the till can still sell
 * ({@code /pos/stock-levels}), and the alerts for kitchen tickets and fiscal operations nobody is looking at.
 */
class PosTillW3IT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    MeterRegistry registry;

    String sfx;
    String adminId;
    String warehouseId;
    String registerId;
    String sessionId;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        warehouseId = pinPosWarehouse();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "TW3-" + sfx, "name", "W3 till " + sfx))
                .get("id").asString();
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        releaseHeldOrders();
        forceCloseSessions(List.of(registerId));
    }

    Res keyed(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    String product(String name, int onHand) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true,"
                + " 'AVCO', 0, 100, now())").params(id, demoOrg, "TW3-" + UUID.randomUUID().toString().substring(0, 8),
                        name + " " + sfx).update();
        if (onHand > 0) {
            TenantContext.run(TenantStore.user(demoOrg, adminId), () -> stock.receive(StockMove.of(id, warehouseId,
                    BigDecimal.valueOf(onHand)).unitCost(BigDecimal.TEN)));
        }
        return id;
    }

    /** The account the books use for this purpose. */
    String mapped(String key) {
        return jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = ?")
                .params(demoOrg, key).query(String.class).single();
    }

    List<String> ids(JsonNode rows) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.get("id").asString()));
        return out;
    }

    @Test
    @DisplayName("drop targets: safes and banks, never a drawer, no balance; only the shift's cashier or a reconciler")
    void dropTargets() {
        String safe = ok(201, "POST", "/accounts/cash-flow", Map.of("code", "S" + sfx, "name", "Safe " + sfx,
                "accountType", "cash")).get("id").asString();
        String bank = ok(201, "POST", "/accounts/cash-flow", Map.of("code", "B" + sfx, "name", "Bank " + sfx,
                "accountType", "bank", "bankName", "Test Bank")).get("id").asString();
        String drawer = jdbc.sql("SELECT \"defaultAccountId\" FROM \"CashRegister\" WHERE id = ?").param(registerId)
                .query(String.class).single();

        JsonNode targets = ok(200, "GET", "/cash-sessions/" + sessionId + "/drop-targets", null);
        assertThat(ids(targets.get("safes"))).contains(safe).doesNotContain(bank, drawer);
        assertThat(ids(targets.get("banks"))).contains(bank).doesNotContain(safe, drawer);
        List<String> drawers = jdbc.sql("SELECT \"defaultAccountId\" FROM \"CashRegister\" WHERE \"organizationId\" = ?"
                + " AND \"defaultAccountId\" IS NOT NULL AND \"deletedAt\" IS NULL").param(demoOrg).query(String.class).list();
        assertThat(ids(targets.get("safes"))).as("no register's drawer is a safe").doesNotContainAnyElementsOf(drawers);
        assertThat(targets.toString()).as("no balance leaves the back office").doesNotContain("balance");
        // What a cash-out may be spent on: an expense the shop named itself, and the general one. The accounts the books
        // post to by themselves are no choice for a person at the till.
        String transport = ok(201, "POST", "/accounts", Map.of("code", "E" + sfx, "name", "Transport " + sfx,
                "categoryId", jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE id = ?").param(mapped("default_expense"))
                        .query(String.class).single())).get("id").asString();
        targets = ok(200, "GET", "/cash-sessions/" + sessionId + "/drop-targets", null);
        assertThat(ids(targets.get("expenses"))).contains(transport, mapped("default_expense"))
                .doesNotContain(mapped("cash_short_over"), mapped("rounding"), mapped("fx_loss"), mapped("cogs"),
                        mapped("purchase_price_variance"), mapped("depreciation_expense"));
        assertThat(ids(targets.get("owed"))).doesNotContain(mapped("accounts_payable"), mapped("tax_payable"),
                mapped("gift_card_liability"));
        assertThat(ids(targets.get("owner"))).doesNotContain(mapped("retained_earnings"));
        // The owner's and the loan accounts are for those who may read accounts.
        JsonNode checker = call("GET", "/cash-sessions/" + sessionId + "/drop-targets", null,
                tokenHolding("cash_session:open", "cash_session:reconcile")).body();
        assertThat(ids(checker.get("expenses"))).contains(transport);
        assertThat(checker.has("owner") || checker.has("owed")).isFalse();

        // Another cashier (till permissions only) cannot read this shift's targets; without the permission: 403.
        String cashier = tokenHolding("cash_session:open", "cash_session:read", "pos:read");
        assertThat(call("GET", "/cash-sessions/" + sessionId + "/drop-targets", null, cashier).status()).isEqualTo(403);
        assertThat(call("GET", "/cash-sessions/" + sessionId + "/drop-targets", null, tokenHolding("pos:read")).status())
                .isEqualTo(403);
        assertThat(as("GET", "/cash-sessions/" + UUID.randomUUID() + "/drop-targets", null).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("stock levels: on hand minus reservations per product at the till's location; servings per recipe")
    void stockLevels() {
        String full = product("Full", 20);
        String empty = product("Empty", 0);
        String flour = product("Flour", 9);
        String menuItemId = ok(201, "POST", "/pos/menu/items", Map.of("name", "Bread " + sfx, "basePrice", 100,
                "isInventoryTracked", true, "ingredients", List.of(Map.of("productId", flour, "quantity", 2),
                        Map.of("productId", full, "quantity", 1)))).get("id").asString();

        JsonNode levels = ok(200, "GET", "/pos/stock-levels?cashSessionId=" + sessionId, null);
        assertThat(levels.get("locationId").asString()).isEqualTo(warehouseId);
        assertThat(available(levels, full)).isEqualByComparingTo("20");
        assertThat(available(levels, empty)).as("a tracked product with no stock row is listed at zero")
                .isEqualByComparingTo("0");
        assertThat(servings(levels, menuItemId)).as("9 flour / 2 per loaf: 4 whole servings").isEqualTo(4);

        // A reservation takes the units off what the till shows.
        String reservation = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"StockReservation\" (id, \"organizationId\", \"productId\", \"variantKey\", \"locationId\","
                + " quantity, status, \"sourceType\", \"sourceId\", \"updatedAt\") VALUES (?, ?, ?, '', ?, 5, 'active',"
                + " 'test', ?, now())").params(reservation, demoOrg, full, warehouseId, UUID.randomUUID().toString())
                .update();
        try {
            assertThat(available(ok(200, "GET", "/pos/stock-levels?cashSessionId=" + sessionId, null), full))
                    .isEqualByComparingTo("15");
        } finally {
            jdbc.sql("DELETE FROM \"StockReservation\" WHERE id = ?").param(reservation).update();
        }

        assertThat(call("GET", "/pos/stock-levels", null, tokenHolding("cash_session:read")).status()).isEqualTo(403);
    }

    BigDecimal available(JsonNode levels, String productId) {
        BigDecimal sum = null;
        for (JsonNode r : levels.get("products")) {
            if (productId.equals(r.get("productId").asString())) {
                sum = (sum == null ? BigDecimal.ZERO : sum).add(new BigDecimal(r.get("available").asString()));
            }
        }
        assertThat(sum).as("product %s is listed", productId).isNotNull();
        return sum;
    }

    long servings(JsonNode levels, String menuItemId) {
        for (JsonNode r : levels.get("menuItems")) {
            if (menuItemId.equals(r.get("menuItemId").asString())) {
                return r.get("servings").asLong();
            }
        }
        throw new AssertionError("menu item " + menuItemId + " is not listed");
    }

    long events(String subjectLike) {
        return jdbc.sql("SELECT count(*) FROM \"AlertEvent\" WHERE \"organizationId\" = ? AND \"subjectKey\" LIKE ?")
                .params(demoOrg, subjectLike).query(Long.class).single();
    }

    @Test
    @DisplayName("a failed kitchen ticket raises pos_print_failed once and counts on the gauge")
    void printAlert() {
        Gauge failed = registry.find("erp.pos.print.jobs.failed").gauge();
        assertThat(failed).isNotNull();
        double before = failed.value();
        String station = "w3" + sfx.toLowerCase();
        String jobId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PosPrintJob\" (id, \"organizationId\", \"stationCode\", \"deliveryMode\", kind, payload,"
                + " status, attempts, \"lastError\", \"updatedAt\") VALUES (?, ?, ?, 'server', 'kot', 'ticket', 'failed', 5,"
                + " 'Connection refused', now() - interval '1 minute')").params(jobId, demoOrg, station).update();
        try {
            assertThat(failed.value()).isEqualTo(before + 1);
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("enabled", true);
            rule.put("threshold", 0);
            rule.put("repeatEvery", "daily");
            rule.put("channels", List.of("in_app"));
            ok(200, "PUT", "/alerts/rules/pos_print_failed", rule);
            ok(201, "POST", "/alerts/run", Map.of("alertType", "pos_print_failed"));
            assertThat(events("print:" + station + ":failed")).isEqualTo(1);
            ok(201, "POST", "/alerts/run", Map.of("alertType", "pos_print_failed"));
            assertThat(events("print:" + station + ":failed")).as("once in its period").isEqualTo(1);
        } finally {
            jdbc.sql("DELETE FROM \"PosPrintJob\" WHERE id = ?").param(jobId).update();
        }
        assertThat(failed.value()).isEqualTo(before);
    }

    @Test
    @DisplayName("a failed POS fiscal operation raises pos_fiscal_failed and counts on the gauge")
    void fiscalAlert() {
        Gauge failed = registry.find("erp.pos.fiscal.failed").gauge();
        assertThat(failed).isNotNull();
        double before = failed.value();
        String productId = product("Fiscal", 5);
        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(Map.of("productId", productId, "description", "Item",
                        "quantity", 1, "unitPrice", 100)))).get("id").asString();
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", 100))));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        String invoiceId = paid.body().get("invoiceId").asString();
        drainOutboxFully();
        String docId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"FiscalDocument\" (id, \"organizationId\", \"invoiceId\", \"ownerKind\", provider, operation,"
                + " \"requestRef\", status, attempts, \"lastError\", \"updatedAt\") VALUES (?, ?, ?, 'pos', 'test', 'issue',"
                + " ?, 'failed', 3, 'Rejected', now())").params(docId, demoOrg, invoiceId, "w3:" + docId).update();
        try {
            assertThat(failed.value()).isEqualTo(before + 1);
            long eventsBefore = events("fiscal:failed");
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("enabled", true);
            rule.put("threshold", 1);
            rule.put("repeatEvery", "daily");
            rule.put("channels", List.of("in_app"));
            ok(200, "PUT", "/alerts/rules/pos_fiscal_failed", rule);
            ok(201, "POST", "/alerts/run", Map.of("alertType", "pos_fiscal_failed"));
            assertThat(events("fiscal:failed")).isGreaterThanOrEqualTo(Math.max(1, eventsBefore));
        } finally {
            jdbc.sql("DELETE FROM \"FiscalDocument\" WHERE id = ?").param(docId).update();
        }
        assertThat(failed.value()).isEqualTo(before);
    }
}
