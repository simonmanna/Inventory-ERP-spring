package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * IPR Phase 3, gate G3: the branch-scope matrix (S-1) and the cost-visibility matrix (S-2) on the inventory reads.
 *
 * <ul>
 *   <li>S-1: a user restricted to one location, to two locations, and an unrestricted user read the stock levels, the
 *       item detail, every inventory report and the integrity report. A blank location filter covers the caller's
 *       locations (was 400 "Choose a location" with two or more); a location outside the access is 403.</li>
 *   <li>S-2: a user without {@code inventory_valuation:read} gets every cost and value field as {@code null} on the
 *       stock items, item detail, stock levels, register, waste and stock-out reads; quantities stay.</li>
 * </ul>
 */
class IprBranchScopeCostIT extends InventoryAuditSupport {

    private static final String PASSWORD = "Scope@12345";

    @Autowired
    private org.flywaydb.core.Flyway flyway;
    @Autowired
    private com.inventoryerp.kernel.auth.PasswordService passwords;

    String third;
    String product;
    String oneToken;
    String twoToken;
    String noCostToken;
    String wasteId;

    @BeforeAll
    void fixtures() {
        third = location("THIRD", "Third Store", "warehouse");
        product = product("IPR-SCOPE", Map.of("costPrice", 2));
        okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(item(product, 5, 2))));
        okA(200, "POST", "/inventory/direct-stock/in", direct(alt, List.of(item(product, 3, 2))));
        okA(200, "POST", "/inventory/direct-stock/in", direct(third, List.of(item(product, 7, 2))));
        wasteId = okA(200, "POST", "/inventory/waste", Map.of("locationId", main, "responsibleById", auditUserId,
                "approvedById", auditUserId, "category", "spoiled", "items", List.of(Map.of("productId", product,
                        "qty", 1)))).get("id").asString();
        okA(200, "POST", "/inventory/waste/" + wasteId + "/approve", null);
        JsonNode out = okA(200, "POST", "/inventory/stock-outs", Map.of("locationId", alt, "responsibleById",
                auditUserId, "approvedById", auditUserId, "category", "sample", "items", List.of(Map.of("productId",
                        product, "qty", 1))));
        okA(200, "POST", "/inventory/stock-outs/" + out.get("id").asString() + "/approve", null);

        oneToken = scopedUser(List.of(main), Permissions.ALL.toArray(String[]::new));
        twoToken = scopedUser(List.of(main, alt), Permissions.ALL.toArray(String[]::new));
        noCostToken = scopedUser(null, everyPermissionBut(Set.of(Permissions.INVENTORY_VALUATION__READ)));
    }

    /** A user of the audit org with a role of {@code permissions}, restricted to {@code locations} (null: none). */
    String scopedUser(List<String> locations, String[] permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, org, "Scope " + role, permissions).update();
        String email = "scope-" + UUID.randomUUID().toString().substring(0, 8) + "@audit.test";
        String userId = createUser(org, email, PASSWORD, role);
        if (locations != null) {
            okA(200, "PUT", "/user-data-scopes/" + userId, Map.of("branchIds", List.of(), "locationIds", locations));
        }
        return login(orgCode, email, PASSWORD);
    }

    Res get(String token, String path) {
        return call("GET", path, null, token);
    }

    JsonNode ok(String token, String path) {
        Res r = get(token, path);
        assertThat(r.status()).as("GET " + path + " → " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    JsonNode stockLevel(String token, String query) {
        JsonNode page = ok(token, "/inventory/product-stock-levels?search=IPR-SCOPE" + query);
        for (JsonNode row : page.get("data")) {
            if (product.equals(row.get("id").asString())) {
                return row;
            }
        }
        throw new AssertionError("product not listed: " + page);
    }

    /** Every inventory read that takes an optional location filter (S-1 list). */
    static final List<String> SCOPED_READS = List.of(
            "/inventory/product-stock-levels",
            "/inventory/reports/expiring",
            "/inventory/reports/reorder",
            "/inventory/reports/movements",
            "/inventory/reports/item-movements",
            "/inventory/reports/valuation",
            "/inventory/reports/movement-analysis",
            "/inventory/reports/reconciliation",
            "/inventory/reports/stock-health",
            "/inventory/reports/negative-stock",
            "/inventory/reports/integrity");

    // ------------------------------------------------------------------ S-1

    @Test
    @DisplayName("S-1: a user restricted to two locations reads every scoped report over both, not a 400")
    void twoLocationUserGetsScopedReads() {
        List<String> refused = new ArrayList<>();
        for (String path : SCOPED_READS) {
            Res r = get(twoToken, path);
            if (r.status() != 200) {
                refused.add(path + " → " + r.status() + " " + r.raw().body());
            }
        }
        Res detail = get(twoToken, "/inventory/items/" + product);
        if (detail.status() != 200) {
            refused.add("/inventory/items/{id} → " + detail.status() + " " + detail.raw().body());
        }
        assertThat(refused).as("reads refused to a two-location user").isEmpty();
    }

    @Test
    @DisplayName("S-1 matrix: one location, two locations and all locations see exactly their stock")
    void branchScopeMatrix() {
        // main 5 - 1 waste = 4; alt 3 - 1 stock-out = 2; third 7.
        assertThat(num(stockLevel(oneToken, "").get("totalQuantity"))).isEqualByComparingTo("4");
        assertThat(num(stockLevel(twoToken, "").get("totalQuantity"))).isEqualByComparingTo("6");
        assertThat(num(stockLevel(auditToken, "").get("totalQuantity"))).isEqualByComparingTo("13");
        assertThat(stockLevel(twoToken, "").get("locationBreakdown")).hasSize(2);
        assertThat(num(stockLevel(twoToken, "&locationId=" + alt).get("totalQuantity"))).isEqualByComparingTo("2");

        JsonNode detail = ok(twoToken, "/inventory/items/" + product);
        assertThat(num(detail.get("totalOnHand"))).isEqualByComparingTo("6");
        assertThat(detail.get("items")).hasSize(2);
        for (JsonNode l : detail.get("recentLedger")) {
            assertThat(l.get("locationId").asString()).isIn(main, alt);
        }

        JsonNode valuation = ok(twoToken, "/inventory/reports/valuation?productId=" + product);
        assertThat(num(valuation.get("totals").get("quantity"))).isEqualByComparingTo("6");
        JsonNode movements = ok(twoToken, "/inventory/reports/item-movements?productId=" + product);
        assertThat(num(movements.get("data").get(0).get("closingQty"))).isEqualByComparingTo("6");
        JsonNode recon = ok(twoToken, "/inventory/reports/reconciliation?includeMatched=true");
        for (JsonNode row : recon.get("rows")) {
            assertThat(row.get("locationId").asString()).isIn(main, alt);
        }
        JsonNode integrity = ok(twoToken, "/inventory/reports/integrity");
        assertThat(integrity.get("ok").asBoolean()).as(integrity.toString()).isTrue();
        assertThat(integrity.path("locationId").isNull() || integrity.path("locationId").isMissingNode()).isTrue();

        // A location outside the access is refused, whatever the number of locations.
        for (String token : List.of(oneToken, twoToken)) {
            Res outside = get(token, "/inventory/product-stock-levels?locationId=" + third);
            assertThat(outside.status()).as(outside.raw().body()).isEqualTo(403);
            assertThat(get(token, "/inventory/items/" + product + "?locationId=" + third).status()).isEqualTo(403);
            assertThat(get(token, "/inventory/reports/integrity?locationId=" + third).status()).isEqualTo(403);
        }
        assertIntegrityGreen();
        assertGlTieOut();
    }

    // ------------------------------------------------------------------ S-2

    @Test
    @DisplayName("S-2 matrix: without inventory_valuation:read every cost and value is null; with it they are shown")
    void costVisibilityMatrix() {
        JsonNode level = stockLevel(noCostToken, "");
        assertThat(level.get("averageCost").isNull()).as(level.toString()).isTrue();
        assertThat(level.get("totalValue").isNull()).isTrue();
        assertThat(num(level.get("totalQuantity"))).isEqualByComparingTo("13");
        JsonNode seen = stockLevel(auditToken, "");
        assertThat(num(seen.get("averageCost"))).isEqualByComparingTo("2");
        assertThat(num(seen.get("totalValue"))).isEqualByComparingTo("26");

        for (JsonNode row : ok(noCostToken, "/inventory/items?search=IPR-SCOPE").get("data")) {
            assertThat(row.get("runningAverageCost").isNull()).as(row.toString()).isTrue();
            assertThat(row.get("quantity").isNull()).isFalse();
        }
        assertThat(ok(auditToken, "/inventory/items?search=IPR-SCOPE").get("data").get(0).get("runningAverageCost")
                .isNull()).isFalse();

        JsonNode detail = ok(noCostToken, "/inventory/items/" + product);
        assertThat(detail.get("totalValue").isNull()).isTrue();
        assertThat(detail.get("product").get("costPrice").isNull()).isTrue();
        assertThat(detail.get("items").get(0).get("runningAverageCost").isNull()).isTrue();
        for (JsonNode l : detail.get("recentLedger")) {
            assertThat(l.get("unitCost").isNull()).isTrue();
            assertThat(l.get("totalValue").isNull()).isTrue();
        }
        assertThat(ok(auditToken, "/inventory/items/" + product).get("totalValue").isNull()).isFalse();

        JsonNode register = ok(noCostToken, "/inventory/reports/register/all");
        assertThat(register.get("rows").size()).isGreaterThan(0);
        for (JsonNode row : register.get("rows")) {
            assertThat(row.get("unitCost").isNull()).as(row.toString()).isTrue();
            assertThat(row.get("value").isNull()).isTrue();
            assertThat(row.get("qty").isNull()).isFalse();
        }
        assertThat(register.get("summary").get("grossValue").isNull()).isTrue();
        assertThat(ok(auditToken, "/inventory/reports/register/all").get("rows").get(0).get("value").isNull())
                .isFalse();

        JsonNode waste = ok(noCostToken, "/inventory/waste/" + wasteId);
        assertThat(waste.get("totalValue").isNull()).isTrue();
        assertThat(waste.get("items").get(0).get("unitCost").isNull()).isTrue();
        assertThat(waste.get("items").get(0).get("totalCost").isNull()).isTrue();
        for (JsonNode l : waste.get("ledger")) {
            assertThat(l.get("unitCost").isNull()).isTrue();
            assertThat(l.get("totalValue").isNull()).isTrue();
        }
        for (JsonNode je : waste.get("journalEntries")) {
            for (JsonNode line : je.get("lines")) {
                assertThat(line.get("debit").isNull()).isTrue();
                assertThat(line.get("credit").isNull()).isTrue();
            }
        }
        assertThat(ok(auditToken, "/inventory/waste/" + wasteId).get("totalValue").isNull()).isFalse();
        assertThat(ok(noCostToken, "/inventory/waste/summary").get("totalValue").isNull()).isTrue();

        for (JsonNode so : ok(noCostToken, "/inventory/stock-outs")) {
            assertThat(so.get("totalValue").isNull()).as(so.toString()).isTrue();
            for (JsonNode line : so.get("items")) {
                assertThat(line.get("unitCost").isNull()).isTrue();
                assertThat(line.get("totalCost").isNull()).isTrue();
            }
        }
        assertIntegrityGreen();
        assertGlTieOut();
    }

    @Test
    @DisplayName("S-2 writes: creating, posting and cancelling stock documents answers no cost without the permission")
    void costHiddenOnWriteAnswers() {
        List<String> leaks = new ArrayList<>();
        Map<String, Object> line = Map.of("productId", product, "qty", 1);
        for (String doc : List.of("waste", "stock-outs")) {
            String base = "/inventory/" + doc;
            Map<String, Object> body = Map.of("locationId", main, "responsibleById", auditUserId, "approvedById",
                    auditUserId, "category", "waste".equals(doc) ? "spoiled" : "sample", "items", List.of(line));
            JsonNode posted = written(noCostToken, base, body, leaks);
            written(noCostToken, base + "/" + posted.get("id").asString() + "/approve", null, leaks);
            written(noCostToken, base + "/" + posted.get("id").asString() + "/reverse", Map.of("reason", "test"), leaks);
            JsonNode dropped = written(noCostToken, base, body, leaks);
            written(noCostToken, base + "/" + dropped.get("id").asString() + "/cancel", null, leaks);
        }
        JsonNode adj = written(noCostToken, "/inventory/adjustments", Map.of("locationId", main, "responsibleById",
                auditUserId, "approvedById", auditUserId, "reason", "found", "items", List.of(Map.of("productId", product, "qtyActual", 5))), leaks);
        written(noCostToken, "/inventory/adjustments/" + adj.get("id").asString() + "/approve", null, leaks);
        written(noCostToken, "/inventory/adjustments/" + adj.get("id").asString() + "/reverse", Map.of("reason", "test"),
                leaks);
        written(noCostToken, "/inventory/direct-stock/in", withPin(direct(main, List.of(Map.of("productId", product,
                "quantity", 1)))), leaks);
        written(noCostToken, "/inventory/direct-stock/out", withPin(direct(main, List.of(Map.of("productId", product,
                "quantity", 1)))), leaks);
        assertThat(leaks).as("cost fields answered to a user without inventory_valuation:read").isEmpty();

        JsonNode seen = okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(item(product, 1, 2))));
        assertThat(num(seen.get("totalValue"))).isEqualByComparingTo("2");
        okA(200, "POST", "/inventory/direct-stock/out", direct(main, List.of(Map.of("productId", product, "quantity",
                1))));
        assertIntegrityGreen();
        assertGlTieOut();
    }

    /** The named approver is someone else than the caller, so their PIN proves the approval. */
    private Map<String, Object> withPin(Map<String, Object> body) {
        jdbc.sql("UPDATE \"User\" SET \"pinHash\" = ? WHERE id = ?").params(passwords.hash("2468"), auditUserId).update();
        Map<String, Object> out = new java.util.LinkedHashMap<>(body);
        out.put("approverPin", "2468");
        return out;
    }

    /** POST as {@code token}, expect success, and note every non-null cost field anywhere in the answer. */
    private JsonNode written(String token, String path, Object body, List<String> leaks) {
        Res r = call("POST", path, body, token);
        assertThat(r.status()).as("POST " + path + " → " + r.raw().body()).isBetween(200, 201);
        for (String key : com.inventoryerp.inventory.application.CostVisibility.DOCUMENT_COST_KEYS) {
            for (JsonNode v : r.body().findValues(key)) {
                if (!v.isNull() && !v.isContainer()) {
                    leaks.add("POST " + path + " → " + key + " = " + v);
                }
            }
        }
        return r.body();
    }

    // ------------------------------------------------------------------ INV-prod A10

    String quietLocation(String name) {
        return location("IP-" + UUID.randomUUID().toString().substring(0, 5), name, "warehouse");
    }

    /** Gives a product's ledger rows one timestamp (rows written in the same millisecond), as the schema owner. */
    private void writtenAtOnce(String productId) throws java.sql.SQLException {
        try (java.sql.Connection c = flyway.getConfiguration().getDataSource().getConnection();
                java.sql.Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("ALTER TABLE \"InventoryLedger\" DISABLE TRIGGER USER");
            st.execute("UPDATE \"InventoryLedger\" SET \"createdAt\" = '2026-01-05T10:00:00Z' WHERE \"productId\" = '"
                    + productId + "'");
            st.execute("ALTER TABLE \"InventoryLedger\" ENABLE TRIGGER USER");
            c.commit();
        }
    }

    @Test
    @DisplayName("INV-prod A10: ledger pages neither repeat nor miss rows written at the same moment")
    void ledgerPagesAreStable() throws Exception {
        String p = product("IP-PAGE");
        String loc = quietLocation("Paging store");
        for (int i = 0; i < 12; i++) {
            receive(p, loc, 1, 2, null);
        }
        writtenAtOnce(p);
        List<String> codes = new ArrayList<>();
        for (int page = 1; page <= 4; page++) {
            for (JsonNode r : ok(auditToken, "/inventory/ledger?productId=" + p + "&pageSize=3&page=" + page)
                    .get("data")) {
                codes.add(r.get("ledgerCode").asString());
            }
        }
        assertThat(codes).hasSize(12).doesNotHaveDuplicates();
        List<String> newestFirst = jdbc.sql("SELECT \"ledgerCode\" FROM \"InventoryLedger\" WHERE \"organizationId\" = ?"
                + " AND \"productId\" = ? ORDER BY seq DESC").params(org, p).query(String.class).list();
        assertThat(codes).as("newest first, by the ledger's own order").isEqualTo(newestFirst);
    }

    @Test
    @DisplayName("INV-prod A10: a branch user's count list is not emptied by the other branches' newer counts")
    void countListIsFilteredBeforeItIsCut() {
        String mine = quietLocation("Quiet store");
        String token = scopedUser(List.of(mine), Permissions.ALL.toArray(String[]::new));
        String busy = quietLocation("Busy store");
        String id = insert("InventoryCountSession", countRow(mine, Instant.parse("2026-01-01T08:00:00Z")));
        for (int i = 0; i < 101; i++) {
            insert("InventoryCountSession", countRow(busy, Instant.parse("2026-02-01T08:00:00Z").plusSeconds(i)));
        }
        List<String> listed = new ArrayList<>();
        ok(token, "/inventory/counts").forEach(c -> listed.add(c.get("id").asString()));
        assertThat(listed).containsExactly(id);
    }

    private Map<String, Object> countRow(String loc, Instant startedAt) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("organizationId", org);
        m.put("countCode", "IPC-" + UUID.randomUUID().toString().substring(0, 10));
        m.put("name", "Count");
        m.put("locationId", loc);
        m.put("countType", "cycle");
        m.put("status", "cancelled");
        m.put("startedAt", java.sql.Timestamp.from(startedAt));
        m.put("updatedAt", now());
        return m;
    }

    @Test
    @DisplayName("INV-prod A10: approving another branch's adjustment is refused before an approval request is raised")
    void adjustmentScopeBeforeTheApprovalGate() {
        String p = product("IP-ADJ", Map.of("costPrice", 2));
        receive(p, alt, 5, 2, null);
        String adj = okA(200, "POST", "/inventory/adjustments", Map.of("locationId", alt, "responsibleById", auditUserId,
                "approvedById", auditUserId, "reason", "found", "items", List.of(Map.of("productId", p, "qtyActual", 4))))
                .get("id").asString();
        String wf = okA(201, "POST", "/approval-workflows", Map.of("name", "IP adj " + UUID.randomUUID(), "entityType",
                "stock_adjustment", "steps", List.of(Map.of("stepOrder", 1, "name", "Checker", "approverPermissions",
                        List.of(Permissions.INVENTORY_DOC__APPROVE), "requiredCount", 1)))).get("id").asString();
        try {
            Res r = call("POST", "/inventory/adjustments/" + adj + "/approve", null, oneToken);
            assertThat(r.status()).as(r.raw().body()).isEqualTo(403);
            long requests = asOrg(() -> count("SELECT count(*) FROM \"ApprovalRequest\" WHERE \"entityId\" = ?", adj));
            assertThat(requests).as("no approval request for a document outside the user's branches").isZero();
        } finally {
            okA(200, "DELETE", "/approval-workflows/" + wf, null);
        }
    }

    @Test
    @DisplayName("INV-prod A10: reversing a transfer takes stock out of its destination, so both ends must be in scope")
    void transferReversalNeedsBothEnds() {
        String p = product("IP-TRF", Map.of("costPrice", 2));
        receive(p, main, 5, 2, null);
        String id = okA(200, "POST", "/inventory/transfers", Map.of("fromLocationId", main, "toLocationId", alt,
                "responsibleById", auditUserId, "approvedById", auditUserId, "items", List.of(Map.of("productId", p,
                        "qtyRequested", 2)))).get("id").asString();
        okA(200, "POST", "/inventory/transfers/" + id + "/approve", null);
        assertThat(onHand(p, alt)).isEqualByComparingTo("2");
        Res r = call("POST", "/inventory/transfers/" + id + "/reverse", Map.of("reason", "test"), oneToken);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(403);
        assertThat(onHand(p, alt)).isEqualByComparingTo("2");
        Res both = call("POST", "/inventory/transfers/" + id + "/reverse", Map.of("reason", "test"), twoToken);
        assertThat(both.status()).as(both.raw().body()).isEqualTo(200);
        assertThat(onHand(p, alt)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("INV-prod A10: creating a warehouse task, pick order or wave twice with one key makes one")
    void warehouseCreatesAreIdempotent() {
        String p = product("IP-IDEM", Map.of("costPrice", 2));
        receive(p, main, 10, 2, null);
        Map<String, Object> task = Map.of("locationId", main, "type", "putaway", "productId", p, "quantity", 1,
                "toBinId", okA(201, "POST", "/warehouse/bins", Map.of("locationId", main, "code", "IP-"
                        + UUID.randomUUID().toString().substring(0, 6))).get("id").asString());
        Map<String, Object> pick = Map.of("locationId", main, "lines", List.of(Map.of("productId", p, "quantity", 1)));
        String first = twice("/warehouse/tasks", task);
        assertThat(first).isNotBlank();
        String order = twice("/warehouse/pick-orders", pick);
        twice("/warehouse/waves", Map.of("locationId", main, "pickOrderIds", List.of(order)));
    }

    /** POST twice with one idempotency key; both answers must name the same document. */
    private String twice(String path, Map<String, Object> body) {
        Map<String, String> h = Map.of("Authorization", "Bearer " + auditToken, "Idempotency-Key", UUID.randomUUID()
                .toString());
        Res a = call("POST", path, body, h);
        assertThat(a.status()).as(path + " → " + a.raw().body()).isEqualTo(201);
        Res b = call("POST", path, body, h);
        assertThat(b.status()).as(path + " again → " + b.raw().body()).isEqualTo(201);
        assertThat(b.body().get("id").asString()).as(path + " replayed").isEqualTo(a.body().get("id").asString());
        return a.body().get("id").asString();
    }

    // ------------------------------------------------------------------ INV-prod B3

    @Test
    @DisplayName("INV-prod B3: a count line says when its product is tracked by serial number")
    void countLinesSaySerialTracked() {
        String serial = product("IP-SER", Map.of("serialTracking", true));
        String plain = product("IP-PLAIN");
        String loc = quietLocation("Serial store");
        receive(serial, loc, 2, 5, m -> m.serialNumbers =
                List.of("SN-" + UUID.randomUUID(), "SN-" + UUID.randomUUID()));
        receive(plain, loc, 2, 5, null);
        Map<String, Object> start = Map.of("locationId", loc, "countType", "cycle", "scopeProductIds", List.of(serial, plain));
        JsonNode preview = ok(auditToken, "/inventory/counts/preview?locationId=" + loc + "&countType=cycle&scopeProductIds="
                + serial + "," + plain);
        assertSerialFlags(preview, serial, plain);
        JsonNode session = okA(201, "POST", "/inventory/counts/start", start);
        assertSerialFlags(session, serial, plain);
        assertSerialFlags(ok(auditToken, "/inventory/counts/" + session.get("id").asString()), serial, plain);
    }

    private static void assertSerialFlags(JsonNode sheet, String serial, String plain) {
        assertThat(sheet.get("lines").size()).as(sheet.toString()).isEqualTo(2);
        for (JsonNode l : sheet.get("lines")) {
            assertThat(l.path("serialTracked").asBoolean()).as(l.toString())
                    .isEqualTo(serial.equals(l.get("productId").asString()));
        }
        assertThat(plain).isNotNull();
    }
}
