package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;

/**
 * IIP gates, race evidence for two lock-order fixes of stage J4 (lock audit 2026-11-27, LK-2 and LK-4). Each scenario
 * runs at least ten rounds in its own organisation and ends with the integrity report (reservations check included)
 * and the GL tie-out green.
 *
 * <p>The forced variants do not hope for a bad interleaving, they build it: a schema-owner connection holds the one
 * lock the first racer needs late in its transaction (a quant advisory lock, L4), the second racer is started once the
 * first waits on it, and the hold is released once both wait. On the code before the fix that interleaving is a
 * deadlock cycle every time; after the fix the second racer either waits at a lock taken earlier (LK-2: the supplier
 * lock) or never meets the first (LK-4: the reservation re-plan runs after the dispatch committed).
 */
class IipLockOrderRaceIT extends InventoryAuditSupport {

    static final int ROUNDS = 10;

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
    }

    String partner(String name, boolean supplier) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"isCustomer\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?, now())").params(id, org, "P-" + UUID.randomUUID()
                        .toString().substring(0, 8), name, supplier, !supplier).update();
        return id;
    }

    Res moneyRes(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + auditToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    static boolean collided(Res r) {
        String body = r.raw().body() == null ? "" : r.raw().body().toLowerCase();
        return body.contains("deadlock") || body.contains("collided with a concurrent update");
    }

    static void assertNoDeadlock(String what, Res r) {
        assertThat(collided(r)).as(what + " died of a deadlock: " + r.status() + " " + r.raw().body()).isFalse();
    }

    // ------------------------------------------------------------------ schema-owner connection (forced interleaving)

    Connection ownerConnection() throws SQLException {
        FlywayConnectionDetails o = ownerDetails.getIfAvailable();
        String url = o != null && o.getJdbcUrl() != null ? o.getJdbcUrl() : System.getenv("JDBC_DATABASE_URL");
        String user = o != null && o.getUsername() != null ? o.getUsername() : System.getenv("FLYWAY_USER");
        String password = o != null && o.getPassword() != null ? o.getPassword() : System.getenv("FLYWAY_PASSWORD");
        Connection c = DriverManager.getConnection(url, user, password);
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            // Never hang the suite: a lock the owner cannot get within 20 s fails the round instead.
            s.execute("SET LOCAL lock_timeout = '20s'");
        }
        return c;
    }

    /** The engine's quant advisory lock (L4) of one cell, as {@code StockService.quantLockKey} names it. */
    static void lockQuant(Connection c, String org, String productId, String locationId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?)::bigint)")) {
            ps.setString(1, "avco:" + org + ":" + productId + "::" + locationId);
            ps.executeQuery().close();
        }
    }

    /** Wait until at least {@code n} other sessions of this database wait on a lock (row or advisory). */
    static void awaitWaiters(Connection c, int n) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE datname ="
                    + " current_database() AND wait_event_type = 'Lock' AND pid <> pg_backend_pid()");
                    ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) >= n) {
                    return;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("fewer than " + n + " sessions waiting on a lock");
    }

    // ------------------------------------------------------------------ LK-2 fixtures (procurement)

    String po(String supplier, String productId, int qty, int price) {
        return okA(201, "POST", "/procurement/purchase-orders", Map.of("partnerId", supplier, "warehouseId", main,
                "paymentType", "credit", "currencyCode", "UGX", "lines", List.of(Map.of("productId", productId,
                        "description", "Cement", "quantity", qty, "unitPrice", price)))).get("id").asString();
    }

    String receive(String poId, String productId, int qty) {
        Res r = moneyRes("POST", "/procurement/purchase-orders/" + poId + "/receive", Map.of("warehouseId", main,
                "lines", List.of(Map.of("productId", productId, "description", "Cement", "quantity", qty))));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body().get("grn").get("id").asString();
    }

    String draftReceipt(String poId, String productId, int qty) {
        String poLine = asOrg(() -> jdbc.sql("SELECT id FROM \"PurchaseOrderLine\" WHERE \"organizationId\" = ? AND"
                + " \"purchaseOrderId\" = ?").params(org, poId).query(String.class).single());
        return okA(201, "POST", "/procurement/goods-receipts", Map.of("purchaseOrderId", poId, "warehouseId", main,
                "lines", List.of(Map.of("purchaseOrderLineId", poLine, "productId", productId, "description",
                        "Cement", "quantity", qty)))).get("id").asString();
    }

    Res reverse(String grn) {
        return moneyRes("PATCH", "/procurement/goods-receipts/" + grn + "/reverse", Map.of("reason", "Race round"));
    }

    BigDecimal poReceived(String poId) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(\"receivedQuantity\"), 0) FROM \"PurchaseOrderLine\" WHERE"
                + " \"organizationId\" = ? AND \"purchaseOrderId\" = ?").params(org, poId).query(BigDecimal.class)
                .single());
    }

    String status(String table, String id) {
        return asOrg(() -> jdbc.sql("SELECT status::text FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org).query(String.class).single());
    }

    @Test
    @DisplayName("LK-2: reversing one receipt while a second receipt on the same order posts, forced to interleave"
            + " (10 rounds): no deadlock, both succeed, stock and the order agree")
    void receiptReverseVersusReceiptPost() throws Exception {
        fresh();
        String supplier = partner("Supplier", true);
        for (int round = 0; round < ROUNDS; round++) {
            String item = product("LK2-" + round);
            String poId = po(supplier, item, 10, 50);
            String grn1 = receive(poId, item, 5);
            String grn2 = draftReceipt(poId, item, 5);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Res reversed;
            Res posted;
            try (Connection c = ownerConnection()) {
                // The reversal stops at its stock move (L4 of the item), after the receipt row, the supplier lock
                // (fixed code) and the purchase order (FOR UPDATE).
                lockQuant(c, org, item, main);
                Future<Res> a = pool.submit(() -> reverse(grn1));
                awaitWaiters(c, 1);
                // The second receipt runs as far as it can: before the fix it updated the order line and then waited
                // for the order the reversal held; after it, it waits at the supplier lock.
                Future<Res> b = pool.submit(() -> moneyRes("PATCH", "/procurement/goods-receipts/" + grn2 + "/post",
                        null));
                awaitWaiters(c, 2);
                c.rollback();
                reversed = a.get(60, TimeUnit.SECONDS);
                posted = b.get(60, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertNoDeadlock("round " + round + " reverse", reversed);
            assertNoDeadlock("round " + round + " post", posted);
            assertThat(reversed.status()).as("round " + round + " reverse " + reversed.raw().body()).isEqualTo(200);
            assertThat(posted.status()).as("round " + round + " post " + posted.raw().body()).isEqualTo(200);
            assertThat(status("GoodsReceiptNote", grn1)).isEqualTo("reversed");
            assertThat(status("GoodsReceiptNote", grn2)).isEqualTo("posted");
            assertThat(onHand(item, main)).as("round " + round).isEqualByComparingTo("5");
            assertThat(poReceived(poId)).as("round " + round + " order received").isEqualByComparingTo("5");
        }
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    @Test
    @DisplayName("LK-2: reversing a receipt while a vendor bill of the same supplier posts (10 rounds): no deadlock;"
            + " the bill posts, the reversal succeeds or is refused because the bill came first")
    void receiptReverseVersusBillPost() throws Exception {
        fresh();
        String supplier = partner("Supplier", true);
        int refused = 0;
        for (int round = 0; round < ROUNDS; round++) {
            String item = product("LK2B-" + round);
            String poId = po(supplier, item, 10, 50);
            String grn1 = receive(poId, item, 5);
            receive(poId, item, 5);
            String bill = okA(200, "POST", "/vendor-bills", Map.of("partnerId", supplier, "issueDate",
                    LocalDate.now().toString(), "lines", List.of(Map.of("productId", item, "description", "Cement",
                            "quantity", 5, "unitPrice", 50)))).get("id").asString();
            List<Raced<Res>> out = race(Duration.ofSeconds(60), List.<Callable<Res>>of(
                    () -> reverse(grn1),
                    () -> call("POST", "/vendor-bills/" + bill + "/post", Map.of("override3WM", true), auditToken)));
            Res reversed = out.get(0).value();
            Res posted = out.get(1).value();
            assertThat(out.get(0).ok()).as(out.get(0).message()).isTrue();
            assertThat(out.get(1).ok()).as(out.get(1).message()).isTrue();
            assertNoDeadlock("round " + round + " reverse", reversed);
            assertNoDeadlock("round " + round + " bill", posted);
            assertThat(posted.status()).as("round " + round + " bill " + posted.raw().body()).isEqualTo(200);
            if (reversed.status() == 200) {
                assertThat(onHand(item, main)).as("round " + round).isEqualByComparingTo("5");
                assertThat(poReceived(poId)).isEqualByComparingTo("5");
            } else {
                refused++;
                assertThat(reversed.status()).as(reversed.raw().body()).isEqualTo(400);
                assertThat(reversed.body().get("message").asString()).matches(m -> m.endsWith(
                        "is matched to a vendor bill — reverse the bill or raise a debit note instead")
                        || m.endsWith("already has a vendor bill — return the goods with a debit note instead"), "a"
                        + " bill-first refusal");
                assertThat(status("GoodsReceiptNote", grn1)).isEqualTo("posted");
                assertThat(onHand(item, main)).as("round " + round).isEqualByComparingTo("10");
                assertThat(poReceived(poId)).isEqualByComparingTo("10");
            }
        }
        System.out.println("LK-2 bill race: reversal refused (bill first) in " + refused + " of " + ROUNDS + " rounds");
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    // ------------------------------------------------------------------ LK-4 fixtures (sales delivery)

    String confirmedOrder(String customer, String first, String second) {
        String so = okA(201, "POST", "/sales/orders", Map.of("partnerId", customer, "locationId", main, "lines",
                List.of(Map.of("productId", first, "quantity", 5, "unitPrice", 200), Map.of("productId", second,
                        "quantity", 5, "unitPrice", 200)))).get("id").asString();
        okA(200, "POST", "/sales/orders/" + so + "/confirm", null);
        return so;
    }

    String orderLine(String so, String productId) {
        return asOrg(() -> jdbc.sql("SELECT id FROM \"SalesOrderLine\" WHERE \"orderId\" = ? AND \"productId\" = ?")
                .params(so, productId).query(String.class).single());
    }

    /** A delivery of order {@code so} that loads only {@code productId} (5); the other line stays open. */
    String delivery(String so, String productId) {
        return okA(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UAX 123B", "lines",
                List.of(Map.of("lineId", orderLine(so, productId), "quantity", 5)))).get("id").asString();
    }

    Res issue(String delivery) {
        return moneyRes("POST", "/sales/deliveries/" + delivery + "/issue", null);
    }

    BigDecimal reserved(String lineId) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"StockReservation\" WHERE"
                + " \"organizationId\" = ? AND \"sourceId\" = ? AND status = 'active'").params(org, lineId)
                .query(BigDecimal.class).single());
    }

    /** Two products whose ids sort {@code [low, high]} (the engine's lock order). */
    String[] sortedPair(String code) {
        String a = product(code + "-A");
        String b = product(code + "-B");
        receive(a, 100, 100);
        receive(b, 100, 100);
        return a.compareTo(b) < 0 ? new String[] {a, b} : new String[] {b, a};
    }

    @Test
    @DisplayName("LK-4: a dispatch whose order re-plans an open line's reservation, against a mover that holds that"
            + " cell and then wants the dispatched cell (engine order), forced (10 rounds): no deadlock")
    void dispatchReplanVersusEngineOrderMover() throws Exception {
        fresh();
        String customer = partner("Customer", false);
        for (int round = 0; round < ROUNDS; round++) {
            String[] p = sortedPair("LK4F" + round);
            String low = p[0];
            String high = p[1];
            String so = confirmedOrder(customer, high, low);
            String d = delivery(so, high);
            ExecutorService pool = Executors.newFixedThreadPool(1);
            Res issued;
            SQLException moverError = null;
            try (Connection c = ownerConnection()) {
                // The mover: a cash sale / invoice issuing low then high at the yard (sorted, the engine's order). It
                // holds low first.
                lockQuant(c, org, low, main);
                Future<Res> a = pool.submit(() -> issue(d));
                // The dispatch issued high and its order's re-plan now wants low: before the fix inside the dispatch
                // transaction (still holding high), after it in its own transaction once the dispatch committed.
                awaitWaiters(c, 1);
                try {
                    lockQuant(c, org, high, main);
                } catch (SQLException e) {
                    moverError = e;
                }
                c.rollback();
                issued = a.get(60, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertThat((Throwable) moverError).as("round " + round + " mover: " + (moverError == null ? null
                    : moverError.getSQLState() + " " + moverError.getMessage())).isNull();
            assertNoDeadlock("round " + round + " dispatch", issued);
            assertThat(issued.status()).as("round " + round + " " + issued.raw().body()).isEqualTo(200);
            assertThat(onHand(high, main)).isEqualByComparingTo("95");
            assertThat(onHand(low, main)).isEqualByComparingTo("100");
            assertThat(reserved(orderLine(so, low))).as("round " + round + " open line re-planned")
                    .isEqualByComparingTo("5");
            assertThat(reserved(orderLine(so, high))).as("round " + round + " dispatched line released")
                    .isEqualByComparingTo("0");
        }
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    @Test
    @DisplayName("LK-4: two orders dispatched at once, one loading A (B open), the other loading B (A open), 10 rounds:"
            + " no deadlock, each open line reserved, stock issued once")
    void crossedDispatches() throws Exception {
        fresh();
        String customer = partner("Customer", false);
        List<String> outcomes = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            String[] p = sortedPair("LK4X" + round);
            String a = p[0];
            String b = p[1];
            String so1 = confirmedOrder(customer, a, b);
            String so2 = confirmedOrder(customer, a, b);
            String d1 = delivery(so1, a);
            String d2 = delivery(so2, b);
            List<Raced<Res>> out = race(Duration.ofSeconds(60), List.<Callable<Res>>of(() -> issue(d1),
                    () -> issue(d2)));
            for (Raced<Res> r : out) {
                assertThat(r.ok()).as(r.message()).isTrue();
                assertNoDeadlock("round " + round, r.value());
                assertThat(r.value().status()).as("round " + round + " " + r.value().raw().body()).isEqualTo(200);
            }
            outcomes.add(out.get(0).value().status() + "/" + out.get(1).value().status());
            assertThat(onHand(a, main)).isEqualByComparingTo("95");
            assertThat(onHand(b, main)).isEqualByComparingTo("95");
            assertThat(reserved(orderLine(so1, b))).as("round " + round + " SO1 open B").isEqualByComparingTo("5");
            assertThat(reserved(orderLine(so2, a))).as("round " + round + " SO2 open A").isEqualByComparingTo("5");
            assertThat(reserved(orderLine(so1, a))).isEqualByComparingTo("0");
            assertThat(reserved(orderLine(so2, b))).isEqualByComparingTo("0");
        }
        System.out.println("LK-4 crossed dispatches: " + outcomes);
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    // ------------------------------------------------------------------ INV-prod A5 (direct sale vs invoice post)

    @Test
    @DisplayName("INV-prod A5: registering a direct sale while an invoice of the same product posts, forced to"
            + " interleave (10 rounds): no deadlock, both succeed")
    void directSaleVersusInvoicePost() throws Exception {
        fresh();
        String customer = partner("Customer", false);
        String branch = insert("Branch", new LinkedHashMap<>(Map.of("organizationId", org, "code", "B-A5", "name",
                "Branch A5", "updatedAt", now())));
        jdbc.sql("UPDATE \"InventoryLocation\" SET \"branchId\" = ? WHERE id = ?").params(branch, main).update();
        // The invoice names no branch, so it issues from the company's oldest warehouse: make that main. The audit
        // company's two warehouses can share a millisecond, and the update above can then put the other one first.
        assertThat(asOrg(() -> jdbc.sql("UPDATE \"InventoryLocation\" SET \"createdAt\" = \"createdAt\" - interval"
                + " '1 minute' WHERE id = ?").param(main).update())).isEqualTo(1);
        for (int round = 0; round < ROUNDS; round++) {
            String item = product("A5-" + round, Map.of("salesPrice", 100));
            receive(item, main, 20, 5, null);
            String invoice = okA(200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate",
                    LocalDate.now().toString(), "lines", List.of(Map.of("productId", item, "quantity", 2, "unitPrice",
                            100)))).get("id").asString();
            Map<String, Object> sale = Map.of("branchId", branch, "partnerId", customer, "locationId", main,
                    "paymentMode", "credit", "lines", List.of(Map.of("productId", item, "quantity", 3, "unitPrice",
                            100)));
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Res sold;
            Res posted;
            try (Connection c = ownerConnection()) {
                // The direct sale waits at the item's stock lock (its reservation), before it takes an invoice number.
                lockQuant(c, org, item, main);
                Future<Res> a = pool.submit(() -> moneyRes("POST", "/sales/direct-sales", sale));
                awaitWaiters(c, 1);
                // The invoice takes its number, then waits at the same stock lock behind the sale.
                Future<Res> b = pool.submit(() -> moneyRes("POST", "/invoices/" + invoice + "/post", null));
                awaitWaiters(c, 2);
                c.rollback();
                sold = a.get(60, TimeUnit.SECONDS);
                posted = b.get(60, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertNoDeadlock("round " + round + " direct sale", sold);
            assertNoDeadlock("round " + round + " invoice post", posted);
            assertThat(sold.status()).as("round " + round + " " + sold.raw().body()).isEqualTo(201);
            assertThat(posted.status()).as("round " + round + " " + posted.raw().body()).isEqualTo(200);
            assertThat(sold.body().get("directSale").get("stage").asString()).isEqualTo("done");
            assertThat(onHand(item, main)).as("round " + round).isEqualByComparingTo("15");
        }
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }
}
