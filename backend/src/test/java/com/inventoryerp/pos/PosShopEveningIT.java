package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.OrgDates;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * A shop that sells past midnight (docs/spec/pos.md "Retail day, end to end"): the figures of an evening stay together
 * whatever the clock says, cash taken to the bank during a shift is not missing, and a sale rung up by mistake can be
 * taken back at once.
 */
class PosShopEveningIT extends ApiTestSupport {

    static final String PIN = "7412";
    /** An evening no other suite reports on, and the night after it. */
    static final LocalDate EVENING = LocalDate.of(2019, 5, 17);

    @Autowired
    StockService stock;

    @Autowired
    PosInvoiceService billing;

    @Autowired
    Flyway flyway;

    String suffix;
    String adminId;
    String managerId;
    String warehouseId;
    String customerId;
    String itemId;
    final List<String> registers = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        warehouseId = pinPosWarehouse();
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        managerId = person("night-mgr", "5630");
        customerId = ok(201, "POST", "/partners", Map.of("name", "Night customer " + suffix, "isCustomer", true))
                .get("id").asString();
        itemId = product("NIGHT", 5000);
    }

    @AfterAll
    void cleanup() {
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    // ------------------------------------------------------------------ helpers

    Res keyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(String method, String path, Object body) {
        Res r = keyed(method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    /** A second administrator with a till PIN. */
    String person(String name, String pin) {
        String role = jdbc.sql("SELECT \"A\" FROM \"_UserRoles\" WHERE \"B\" = ? LIMIT 1").param(adminId)
                .query(String.class).single();
        String email = name + "-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";
        String id = createUser(demoOrg, email, "Night@12345", role);
        assertThat(call("POST", "/pos/override/pin", Map.of("pin", pin), login("DEMO", email, "Night@12345")).status())
                .isEqualTo(201);
        return id;
    }

    String product(String code, int price) {
        return ok(201, "POST", "/products", Map.of("code", code + "-" + suffix, "name", code + " " + suffix,
                "productType", "service", "salesPrice", price)).get("id").asString();
    }

    Map<String, Object> line(String product, int qty, int price) {
        return new LinkedHashMap<>(Map.of("productId", product, "description", "Bottle", "quantity", qty, "unitPrice",
                price));
    }

    String sell(String session, Map<String, Object> line, int total) {
        return money("POST", "/pos/checkout", Map.of("cashSessionId", session, "lines", List.of(line), "tenders",
                List.of(Map.of("method", "cash", "amount", total)))).get("invoiceId").asString();
    }

    Map<String, Object> refundBody(String session, String disposition) {
        return new LinkedHashMap<>(Map.of("cashSessionId", session, "reason", "Brought back", "stockDisposition",
                disposition, "overrideById", adminId, "overridePin", PIN));
    }

    String returnOne(String session, String invoiceId) {
        String lineId = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ? ORDER BY \"lineNumber\""
                + " LIMIT 1").param(invoiceId).query(String.class).single();
        Map<String, Object> body = refundBody(session, "no_return");
        body.put("lines", List.of(Map.of("lineId", lineId, "quantity", 1)));
        return money("POST", "/pos/invoices/" + invoiceId + "/refund", body).get("refundId").asString();
    }

    String returnWithoutReceipt(String session) {
        return money("POST", "/pos/returns/no-receipt", Map.of("cashSessionId", session, "reason", "No receipt",
                "lines", List.of(Map.of("productId", itemId, "quantity", 1, "unitPrice", 5000)), "refundTo",
                "store_credit", "partnerId", customerId, "stockDisposition", "no_return", "overrideById", adminId,
                "overridePin", PIN)).get("id").asString();
    }

    static BigDecimal figure(JsonNode node, String name) {
        return new BigDecimal(node.path(name).asString("0"));
    }

    static JsonNode row(JsonNode rows, String key, String value) {
        for (JsonNode r : rows) {
            if (value.equals(r.path(key).asString(null))) {
                return r;
            }
        }
        return null;
    }

    static LocalDate tradingToday() {
        return OrgDates.tradingDate(Instant.now(), ZoneId.of("Africa/Kampala")).atZone(ZoneOffset.UTC).toLocalDate();
    }

    LocalDate businessDate(String session) {
        return jdbc.sql("SELECT \"businessDate\" FROM \"CashSession\" WHERE id = ?").param(session)
                .query(LocalDate.class).single();
    }

    void setBusinessDate(String session, LocalDate day) {
        moveTo("CashSession", "\"businessDate\" = '" + day + "'", session);
    }

    /** The database lets nobody move a shift or a return in time: the test does it as the owner of the table. */
    void moveTo(String table, String columns, String id) {
        try (Connection c = flyway.getConfiguration().getDataSource().getConnection();
                Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("ALTER TABLE \"" + table + "\" DISABLE TRIGGER USER");
            assertThat(st.executeUpdate("UPDATE \"" + table + "\" SET " + columns + " WHERE id = '" + id + "'"))
                    .isEqualTo(1);
            st.execute("ALTER TABLE \"" + table + "\" ENABLE TRIGGER USER");
            c.commit();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ the evening

    @Test
    @DisplayName("what a till does after midnight counts on the evening it belongs to: sales, returns, orders, shifts")
    void afterMidnight() {
        String session = openAdminShift("NGT1-" + suffix, registers);
        String invoice = sell(session, line(itemId, 3, 5000), 15000);
        String refund = returnOne(session, invoice);
        String loose = returnWithoutReceipt(session);
        String order = jdbc.sql("SELECT \"orderId\" FROM \"Invoice\" WHERE id = ?").param(invoice)
                .query(String.class).single();
        // 01:30 at night in Kampala (UTC+3): the calendar says the 18th, the shop is still in the evening of the 17th
        String night = "'2019-05-17 22:30:00'::timestamp";
        moveTo("CashSession", "\"businessDate\" = '" + EVENING + "', \"openedAt\" = " + night + " - interval '1 hour'",
                session);
        jdbc.sql("UPDATE \"Invoice\" SET \"businessDate\" = ?, \"issueDate\" = " + night + " WHERE id = ?")
                .params(java.sql.Date.valueOf(EVENING), invoice).update();
        jdbc.sql("UPDATE \"Order\" SET \"createdAt\" = " + night + " WHERE id = ?").param(order).update();
        moveTo("PosRefund", "\"createdAt\" = " + night + " + interval '10 minutes'", refund);
        moveTo("PosNoReceiptReturn", "\"createdAt\" = " + night + " + interval '20 minutes'", loose);

        String evening = "fromDate=" + EVENING + "&toDate=" + EVENING;
        String dayAfter = "fromDate=" + EVENING.plusDays(1) + "&toDate=" + EVENING.plusDays(1);
        JsonNode summary = ok(200, "GET", "/pos/reports/sales-summary?groupBy=day&" + evening, null);
        assertThat(figure(summary.get("totals"), "grossSales")).isEqualByComparingTo("15000");
        assertThat(figure(summary.get("totals"), "refunds")).as("both returns of that night")
                .isEqualByComparingTo("10000");
        assertThat(figure(summary.get("totals"), "netSales")).isEqualByComparingTo("5000");
        assertThat(summary.get("periods")).hasSize(1);
        assertThat(figure(summary.get("periods").get(0), "refunds")).isEqualByComparingTo("10000");
        JsonNode next = ok(200, "GET", "/pos/reports/sales-summary?groupBy=day&" + dayAfter, null).get("totals");
        assertThat(figure(next, "netSales")).as("no loss on a day without a sale").isEqualByComparingTo("0");

        String number = jdbc.sql("SELECT \"orderNumber\" FROM \"Order\" WHERE id = ?").param(order)
                .query(String.class).single();
        assertThat(ok(200, "GET", "/pos/reports/order-report?" + evening, null).toString()).contains(number);
        assertThat(ok(200, "GET", "/pos/reports/order-report?" + dayAfter, null).toString()).doesNotContain(number);
        assertThat(ok(200, "GET", "/pos/reports/cashier-shift-summary?" + evening, null).toString()).contains(session);
        assertThat(ok(200, "GET", "/pos/reports/cashier-shift-summary?" + dayAfter, null).toString())
                .doesNotContain(session);
        JsonNode daily = row(ok(200, "GET", "/cash-sessions/report/daily?date=" + EVENING, null).get("sessions"),
                "sessionId", session);
        assertThat(daily).isNotNull();
        String register = registers.get(registers.size() - 1);
        assertThat(daily.get("cashRegisterId").asString()).isEqualTo(register);
        JsonNode past = row(ok(200, "GET", "/cash-sessions/history?registerId=" + register, null).get("data"), "id",
                session);
        assertThat(past.get("cashierName").asString()).as("whose shift it was").isNotBlank()
                .isEqualTo(daily.get("cashierName").asString());
        assertThat(row(ok(200, "GET", "/cash-sessions/report/daily?date=" + EVENING.plusDays(1), null).get("sessions"),
                "sessionId", session)).isNull();
    }

    @Test
    @DisplayName("the till agrees with the ledger on both days when goods come back without a receipt after midnight")
    void ledgerAfterMidnight() {
        String session = openAdminShift("NGT2-" + suffix, registers);
        LocalDate yesterday = demoToday().minusDays(1);
        setBusinessDate(session, yesterday); // the shift of last night: its entries are dated on that day
        Map<LocalDate, BigDecimal> before = new LinkedHashMap<>();
        for (LocalDate d : List.of(yesterday, demoToday())) {
            before.put(d, revenueDifference(d));
        }
        returnWithoutReceipt(session);
        before.forEach((d, was) -> assertThat(revenueDifference(d)).as("difference on " + d).isEqualByComparingTo(was));
    }

    BigDecimal revenueDifference(LocalDate day) {
        return figure(ok(200, "GET", "/reports/accounting/pos-gl-reconciliation?from=" + day + "&to=" + day, null)
                .get("variance"), "revenue");
    }

    // ------------------------------------------------------------------ cash of the day

    @Test
    @DisplayName("the daily cash report: money taken to the bank during the shift is not missing from the drawer")
    void depositDuringTheShift() {
        releaseHeldOrders();
        String session = openAdminShift("NGT3-" + suffix, registers);
        sell(session, line(itemId, 2, 5000), 10000);
        String bank = freshBankAccount();
        money("POST", "/cash-sessions/" + session + "/banking", Map.of("destinationAccountId", bank, "amount", 4000,
                "bankName", "Stanbic", "reference", "SLIP-1"));
        String report = "/cash-sessions/report/daily?date=" + businessDate(session);
        assertThat(figure(row(ok(200, "GET", report, null).get("sessions"), "sessionId", session), "expectedCash"))
                .as("while the shift is open").isEqualByComparingTo("6000");

        money("POST", "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", session, "closingCounted",
                6000)));
        JsonNode closed = row(ok(200, "GET", report, null).get("sessions"), "sessionId", session);
        assertThat(figure(closed, "expectedCash")).isEqualByComparingTo("6000");
        assertThat(figure(closed, "bankedAmount")).isEqualByComparingTo("4000");
        assertThat(figure(closed, "variance")).as("it said 4,000 were missing").isEqualByComparingTo("0");

        // a deposit after the count takes nothing from what was counted
        money("POST", "/cash-sessions/" + session + "/banking", Map.of("destinationAccountId", bank, "amount", 1000,
                "bankName", "Stanbic", "reference", "SLIP-2"));
        closed = row(ok(200, "GET", report, null).get("sessions"), "sessionId", session);
        assertThat(figure(closed, "expectedCash")).isEqualByComparingTo("6000");
        assertThat(figure(closed, "variance")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a shift left open since an earlier day and handed over: the new shift belongs to today")
    void handoverTheMorningAfter() {
        releaseHeldOrders();
        String nextId = person("night-next", "8820");
        String session = openAdminShift("NGT4-" + suffix, registers);
        String register = registers.getLast();
        LocalDate today = tradingToday();
        assertThat(businessDate(session)).isEqualTo(today);
        setBusinessDate(session, today.minusDays(3));
        String second = handOver(register, nextId, "8820");
        assertThat(businessDate(second)).isEqualTo(today);
        // and one within the same day keeps it
        releaseHeldOrders();
        String third = handOver(register, adminId, PIN);
        assertThat(businessDate(third)).isEqualTo(today);
    }

    String handOver(String register, String toUser, String pin) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashRegisterId", register, "closingCounted", 0,
                "incomingUserId", toUser, "incomingPin", pin, "approvedById", managerId, "managerPin", "5630"));
        body.put("uncountedAccounts", uncountedTenders());
        return money("POST", "/pos/shift/handover", body).get("incomingSessionId").asString();
    }

    // ------------------------------------------------------------------ items and returns

    @Test
    @DisplayName("top items: a return takes off what that sale was worth, not the average price of the item")
    void topItemsAfterAReturn() {
        String gin = product("NGIN", 5000);
        String session = openAdminShift("NGT5-" + suffix, registers);
        Map<String, Object> cheap = line(gin, 2, 5000);
        cheap.put("discountPercent", 10);
        cheap.put("discountReason", "Two bottles");
        sell(session, cheap, 9000);
        String dear = sell(session, line(gin, 2, 5000), 10000);
        returnOne(session, dear);
        LocalDate day = tradingToday();
        JsonNode top = row(ok(200, "GET", "/pos/reports/top-items?limit=200&fromDate=" + day + "&toDate=" + day, null),
                "productId", gin);
        assertThat(top).isNotNull();
        assertThat(figure(top, "quantity")).isEqualByComparingTo("3");
        assertThat(figure(top, "total")).as("9,000 + 5,000; the average price left 14,250")
                .isEqualByComparingTo("14000");
    }

    @Test
    @DisplayName("a sale voided at the very moment its stock is being booked waits for that instead of being refused")
    void voidWhileTheStockIsBooked() {
        String bottle = ok(201, "POST", "/products", Map.of("code", "NBTL-" + suffix, "name", "Bottle " + suffix,
                "productType", "stockable", "trackInventory", true, "costingMethod", "AVCO", "costPrice", 0,
                "salesPrice", 5000)).get("id").asString();
        asOrg(() -> stock.receive(StockMove.of(bottle, warehouseId, BigDecimal.TEN)
                .unitCost(BigDecimal.valueOf(3000))));
        String session = openAdminShift("NGT6-" + suffix, registers);
        String invoice = sell(session, line(bottle, 2, 5000), 10000);
        String job = jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"invoiceId\" = ?").param(invoice)
                .query(String.class).single();
        assertThat(jdbc.sql("UPDATE \"StockPostingJob\" SET status = 'processing', \"claimToken\" = 'worker',"
                + " \"claimedAt\" = now() WHERE id = ? AND status = 'pending'").param(job).update())
                .as("the worker took the job").isEqualTo(1);
        CompletableFuture<Void> worker = CompletableFuture.runAsync(() -> asOrg(() -> {
            billing.processStockPostingJob(job, "worker");
            return null;
        }), CompletableFuture.delayedExecutor(700, TimeUnit.MILLISECONDS));
        Res voided = keyed("POST", "/pos/sales/" + invoice + "/void", refundBody(session, "restock"));
        worker.join();
        assertThat(voided.status()).as(voided.raw().body()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ?")
                .param(bottle).query(BigDecimal.class).single()).as("sold and taken back").isEqualByComparingTo("10");
    }

    <T> T asOrg(java.util.function.Supplier<T> body) {
        return TenantContext.run(TenantStore.organization(demoOrg), body);
    }
}
