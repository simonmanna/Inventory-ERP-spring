package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;

/**
 * Inventory readiness check 2026-12-08: a sales quarantine release or scrap locked the quarantine {@code StockItem} row
 * (L5) before the stock engine took the quant's costing and advisory locks (L3, L4), the reverse of every engine move.
 *
 * <p>Forced interleaving, as in {@link IipLockOrderRaceIT}: a schema-owner connection plays an engine mover of the same
 * quant that has taken its advisory lock (L4). The release or scrap is started and waits; then the mover asks for the
 * quant's {@code StockItem} row (L5, its next lock). Before the fix the release or scrap already held that row: a
 * deadlock every round. After it the release or scrap waits at L4 without the row, so the mover gets the row and both
 * finish.
 */
class SalesQuarantineLockOrderRaceIT extends InventoryAuditSupport {

    static final int ROUNDS = 5;

    Connection ownerConnection() throws SQLException {
        FlywayConnectionDetails o = ownerDetails.getIfAvailable();
        String url = o != null && o.getJdbcUrl() != null ? o.getJdbcUrl() : System.getenv("JDBC_DATABASE_URL");
        String user = o != null && o.getUsername() != null ? o.getUsername() : System.getenv("FLYWAY_USER");
        String password = o != null && o.getPassword() != null ? o.getPassword() : System.getenv("FLYWAY_PASSWORD");
        Connection c = DriverManager.getConnection(url, user, password);
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            s.execute("SET LOCAL lock_timeout = '20s'");
        }
        return c;
    }

    /** The mover's next lock: the quant's {@code StockItem} row (L5). */
    static void lockRow(Connection c, String org, String productId, String locationId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM \"StockItem\" WHERE \"organizationId\" = ? AND"
                + " \"productId\" = ? AND \"locationId\" = ? AND \"variantKey\" = '' FOR UPDATE")) {
            ps.setString(1, org);
            ps.setString(2, productId);
            ps.setString(3, locationId);
            ps.executeQuery().close();
        }
    }

    Res moneyRes(String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + auditToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call("POST", path, body, h);
    }

    @Test
    @DisplayName("quarantine scrap and release against an engine-order mover of the same quant, forced to interleave"
            + " (5 rounds each): no deadlock, both finish, stock, integrity and GL agree")
    void quarantineVersusEngineOrderMover() throws Exception {
        AuditOrg o = newOrg();
        org = o.id();
        orgCode = o.code();
        auditUserId = o.userId();
        auditToken = o.token();
        main = o.main();
        alt = o.alt();
        categoryId = o.categoryId();
        uomId = o.uomId();
        String quarantine = location("SALES-QUARANTINE", "Sales quarantine", "virtual");
        String p = product("QLK-" + UUID.randomUUID().toString().substring(0, 6));
        receive(p, quarantine, 2 * ROUNDS, 10, m -> m.quarantineFlow());

        int released = 0;
        for (int round = 0; round < ROUNDS; round++) {
            for (String action : List.of("scrap", "release")) {
                Map<String, Object> body = "scrap".equals(action)
                        ? Map.of("productId", p, "fromLocationId", quarantine, "quantity", 1, "reason", "Race round")
                        : Map.of("productId", p, "fromLocationId", quarantine, "quantity", 1, "locationId", main,
                                "notes", "Race round");
                ExecutorService pool = Executors.newFixedThreadPool(1);
                Res res;
                SQLException moverError = null;
                try (Connection c = ownerConnection()) {
                    IipLockOrderRaceIT.lockQuant(c, org, p, quarantine);
                    Future<Res> f = pool.submit(() -> moneyRes("/sales/quarantine/" + action, body));
                    IipLockOrderRaceIT.awaitWaiters(c, 1);
                    try {
                        lockRow(c, org, p, quarantine);
                    } catch (SQLException e) {
                        moverError = e;
                    }
                    c.rollback();
                    res = f.get(60, TimeUnit.SECONDS);
                } finally {
                    pool.shutdownNow();
                }
                String what = "round " + round + " " + action;
                assertThat((Throwable) moverError).as(what + " mover: " + (moverError == null ? null
                        : moverError.getSQLState() + " " + moverError.getMessage())).isNull();
                IipLockOrderRaceIT.assertNoDeadlock(what, res);
                assertThat(res.status()).as(what + " " + res.raw().body()).isLessThan(300);
                if ("release".equals(action)) {
                    released++;
                }
            }
        }
        assertThat(onHand(p, quarantine)).isEqualByComparingTo("0");
        assertThat(onHand(p, main)).isEqualByComparingTo(String.valueOf(released));
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }
}
