package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.InventoryIntegrityService;
import com.inventoryerp.inventory.application.InventoryIntegrityService.IntegrityCheck;
import com.inventoryerp.inventory.application.InventoryIntegrityService.IntegrityReport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * IIP J2 (inventory integration program, sales returns ↔ stock): inspection moves exactly the serial units and lots a
 * return brought back, a rejected quantity is a linked reversal of the return's receipt at receipt cost, a multi-variant
 * return can be credited, receive and inspect respect the user's location scope, the quarantine transfer is not an
 * unlinked restock, and a fleet proof of delivery racing a return receive on the same order does not deadlock.
 */
class SalesReturnStockIT extends ApiTestSupport {

    static final String PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYP"
            + "hfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    /** Appends a failing test's message to the file named by {@code J2_DIAG} (the console shows only the class). */
    @org.junit.jupiter.api.extension.RegisterExtension
    final org.junit.jupiter.api.extension.TestWatcher failures = new org.junit.jupiter.api.extension.TestWatcher() {
        @Override
        public void testFailed(org.junit.jupiter.api.extension.ExtensionContext context, Throwable cause) {
            String diag = System.getenv("J2_DIAG");
            if (diag != null) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(diag), "[J2 failed] "
                            + context.getDisplayName() + ": " + cause + "\n", java.nio.file.StandardOpenOption.CREATE,
                            java.nio.file.StandardOpenOption.APPEND);
                } catch (java.io.IOException e) {
                    // diagnostics only
                }
            }
        }
    };

    @Autowired
    StockService stock;

    @Autowired
    InventoryIntegrityService integrity;

    @Autowired
    SettingResolverService settingResolver;

    final String sfx = UUID.randomUUID().toString().substring(0, 8);
    String adminId;
    String yard;
    String returns;
    String quarantine;
    String customer;

    @BeforeAll
    void fixtures() {
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        yard = location("J2Y");
        returns = location("J2R");
        quarantine = location("J2Q");
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, now())").params(customer, demoOrg, "J2C-" + sfx, "J2 cust " + sfx).update();
    }

    // ------------------------------------------------------------------ helpers

    String location(String code) {
        return ok(201, "POST", "/inventory/locations", Map.of("code", code + "-" + sfx, "name", code + " " + sfx,
                "type", "warehouse")).get("id").asString();
    }

    String product(String code, Map<String, Object> extra) {
        Map<String, Object> p = new LinkedHashMap<>(Map.of("code", code + sfx, "name", "J2 " + code + " " + sfx,
                "productType", "stockable", "trackInventory", true, "salesPrice", 100, "costPrice", 30));
        p.putAll(extra);
        return ok(201, "POST", "/products", p).get("id").asString();
    }

    void receive(String product, String loc, int qty, int cost, Consumer<StockMove> extra) {
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> {
                    StockMove m = StockMove.of(product, loc, new BigDecimal(qty)).unitCost(new BigDecimal(cost));
                    extra.accept(m);
                    // valued and posted to the GL (Dr stock / Cr GRNI), so the per-product GL tie-out holds
                    stock.receiveForDocument(m, new StockService.GlReceiptContext("j2_seed", "seed-"
                            + UUID.randomUUID(), java.time.Instant.now(), null));
                }));
    }

    void productSetting(String productId, String key, String jsonValue) {
        jdbc.sql("INSERT INTO \"Setting\" (id, \"organizationId\", key, value, \"scopeType\", \"scopeId\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?::jsonb, 'product', ?, now())")
                .params(UUID.randomUUID().toString(), demoOrg, key, jsonValue, productId).update();
        settingResolver.invalidate(demoOrg);
    }

    Map<String, String> key(String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    JsonNode money(String path, Object body) {
        Res r = call("POST", path, body, key(adminToken));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    /** A confirmed order with one line per {@code lines} entry ({@code productId}, {@code quantity}, …). */
    String order(List<Map<String, Object>> lines) {
        List<Map<String, Object>> in = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            Map<String, Object> x = new LinkedHashMap<>(l);
            x.putIfAbsent("unitPrice", 100);
            in.add(x);
        }
        String so = ok(201, "POST", "/sales/orders", Map.of("partnerId", customer, "locationId", yard, "lines", in))
                .get("id").asString();
        ok(200, "POST", "/sales/orders/" + so + "/confirm", null);
        return so;
    }

    String order(String product, int qty) {
        return order(List.of(Map.of("productId", product, "quantity", qty)));
    }

    JsonNode lines(String so) {
        return ok(200, "GET", "/sales/orders/" + so, null).get("lines");
    }

    String lineId(String so, int i) {
        return lines(so).get(i).get("id").asString();
    }

    /** A delivery of {@code qty} of order line {@code lineId}: created and issued (dispatched). */
    JsonNode dispatched(String so, String lineId, int qty, List<String> serials) {
        JsonNode d = ok(201, "POST", "/sales/orders/" + so + "/deliveries", Map.of("vehiclePlate", "UJ2 1", "lines",
                List.of(Map.of("lineId", lineId, "quantity", qty))));
        String loadLine = d.get("lines").get(0).get("id").asString();
        money("/sales/deliveries/" + d.get("id").asString() + "/issue", serials.isEmpty() ? null
                : Map.of("lines", List.of(Map.of("loadLineId", loadLine, "serialNumbers", serials))));
        drainOutboxFully();
        return d;
    }

    /** One delivery of {@code qty}, issued and accepted in full; returns its load line. */
    String deliver(String so, String lineId, int qty, List<String> serials) {
        JsonNode d = dispatched(so, lineId, qty, serials);
        String loadLine = d.get("lines").get(0).get("id").asString();
        money("/sales/deliveries/" + d.get("id").asString() + "/confirm", Map.of("receiverName", "Agent", "lines",
                List.of(Map.of("loadLineId", loadLine, "deliveredQty", qty))));
        drainOutboxFully();
        return loadLine;
    }

    String approvedReturn(String so, String orderLineId, int qty, String loadLineId) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("orderLineId", orderLineId, "quantity", qty));
        if (loadLineId != null) {
            line.put("loadLineId", loadLineId);
        }
        String id = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "lines", List.of(line)))
                .get("id").asString();
        ok(200, "POST", "/sales/returns/" + id + "/approve", null);
        return id;
    }

    String returnLineId(String returnId) {
        return ok(200, "GET", "/sales/returns/" + returnId, null).get("lines").get(0).get("id").asString();
    }

    /** Receive a return into the {@code returns} location (serials named when given). */
    void receiveReturn(String returnId, List<String> serials) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("lineId", returnLineId(returnId)));
        if (!serials.isEmpty()) {
            line.put("serialNumbers", serials);
        }
        money("/sales/returns/" + returnId + "/receive", Map.of("locationId", returns, "lines", List.of(line)));
    }

    Map<String, Object> serial(String product, String number) {
        return jdbc.sql("SELECT status::text AS status, \"locationId\", \"batchId\" FROM \"InventorySerial\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"serialNumber\" = ?").params(demoOrg, product, number)
                .query().singleRow();
    }

    /** Open lots of a product at a location: lot number → quantity. */
    Map<String, String> lots(String product, String loc) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.sql("SELECT \"batchNumber\", sum(quantity) AS q FROM \"InventoryBatch\" WHERE \"organizationId\" = ? AND"
                + " \"productId\" = ? AND \"locationId\" = ? AND quantity <> 0 GROUP BY 1 ORDER BY 1")
                .params(demoOrg, product, loc).query((rs, n) -> out.put(rs.getString(1),
                        rs.getBigDecimal(2).stripTrailingZeros().toPlainString())).list();
        return out;
    }

    BigDecimal onHand(String product, String loc) {
        return jdbc.sql("SELECT COALESCE(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ? AND"
                + " \"locationId\" = ?").params(product, loc).query(BigDecimal.class).single();
    }

    double returnable(String so, int line) {
        return ok(200, "GET", "/sales/returns/returnable?orderId=" + so, null).get(line).get("returnable").asDouble();
    }

    /** The return's outflow rows at the receiving location (the rejected quantity). */
    List<Map<String, Object>> rejectRows(String returnId) {
        return jdbc.sql("SELECT l.\"reversesLedgerId\", l.\"unitCost\", l.\"quantityChange\", s.\"serialNumber\","
                + " r.\"referenceType\" AS \"reversedType\", r.\"referenceId\" AS \"reversedId\", r.\"unitCost\" AS"
                + " \"reversedCost\" FROM \"InventoryLedger\" l LEFT JOIN \"InventorySerial\" s ON s.id = l.\"serialId\""
                + " LEFT JOIN \"InventoryLedger\" r ON r.id = l.\"reversesLedgerId\" WHERE l.\"organizationId\" = ? AND"
                + " l.\"referenceType\" = 'sales_return' AND l.\"referenceId\" = ? AND l.\"quantityChange\" < 0 AND"
                + " l.type::text <> 'transfer_out' AND l.type::text <> 'waste'").params(demoOrg, returnId).query()
                .listOfRows();
    }

    IntegrityReport report() {
        return TenantContext.run(TenantStore.organization(demoOrg), () -> integrity.run(null));
    }

    IntegrityCheck check(String key) {
        IntegrityReport r = report();
        return Stream.concat(r.checks().stream(), r.reportOnlyChecks().stream()).filter(c -> key.equals(c.key()))
                .findFirst().orElseThrow();
    }

    /** No failing integrity check (DEMO may carry other suites' findings) lists any of {@code productIds}. */
    void assertIntegrityCleanFor(String... productIds) {
        IntegrityReport r = report();
        for (IntegrityCheck c : Stream.concat(r.checks().stream(), r.reportOnlyChecks().stream())
                .filter(c -> !c.ok()).toList()) {
            String rows = String.valueOf(c.rows());
            for (String p : productIds) {
                assertThat(rows).as("integrity check " + c.key() + " lists " + p).doesNotContain(p);
            }
        }
    }

    /** {@code unlinked_restocks}: rows of {@code sales_return} inflows written after the type was first linked. */
    long salesReturnInflowsAfterLinked() {
        return check(InventoryIntegrityService.UNLINKED_RESTOCKS).rows().stream()
                .filter(r -> "sales_return".equals(r.get("referenceType")) && "inflow".equals(r.get("direction")))
                .mapToLong(r -> ((Number) r.get("afterLinked")).longValue()).sum();
    }

    // ------------------------------------------------------------------ S1

    @Test
    @DisplayName("S1 serial (policy required): scrap at inspection issues the serial unit that came back, not the"
            + " oldest unit at the receiving location")
    void scrapMovesTheReturnedSerial() {
        String p = product("J2S-", Map.of("serialTracking", true));
        productSetting(p, "inventory.serialPolicy", "\"required\"");
        receive(p, returns, 1, 300, m -> m.serials(List.of("J2OLD-" + sfx)));
        List<String> sold = List.of("J2S-" + sfx + "-1", "J2S-" + sfx + "-2");
        receive(p, yard, 2, 300, m -> m.serials(sold));
        String so = order(p, 2);
        String loadLine = deliver(so, lineId(so, 0), 2, sold);

        String r = approvedReturn(so, lineId(so, 0), 1, loadLine);
        receiveReturn(r, List.of(sold.get(1)));
        assertThat(serial(p, sold.get(1))).containsEntry("status", "in_stock").containsEntry("locationId", returns);
        money("/sales/returns/" + r + "/inspect", Map.of("lines", List.of(Map.of("lineId", returnLineId(r),
                "disposition", "scrap"))));

        assertThat(serial(p, sold.get(1)).get("status")).as("the returned unit is scrapped").isEqualTo("issued");
        assertThat(serial(p, "J2OLD-" + sfx)).as("the older unit stays").containsEntry("status", "in_stock")
                .containsEntry("locationId", returns);
        assertIntegrityCleanFor(p);
    }

    @Test
    @DisplayName("S1 lot: quarantine at inspection moves the lot the return came back on, not the oldest lot at the"
            + " receiving location")
    void quarantineMovesTheReturnedLot() {
        String p = product("J2L-", Map.of("batchTracking", true));
        receive(p, returns, 5, 30, m -> m.batch("J2X-" + sfx));
        receive(p, yard, 5, 30, m -> m.batch("J2A-" + sfx));
        String so = order(p, 3);
        String loadLine = deliver(so, lineId(so, 0), 3, List.of());

        String r = approvedReturn(so, lineId(so, 0), 2, loadLine);
        long before = salesReturnInflowsAfterLinked();
        receiveReturn(r, List.of());
        money("/sales/returns/" + r + "/inspect", Map.of("lines", List.of(Map.of("lineId", returnLineId(r),
                "disposition", "quarantine", "locationId", quarantine))));

        assertThat(lots(p, quarantine)).as("the returned lot is quarantined").containsExactly(
                Map.entry("J2A-" + sfx, "2"));
        assertThat(lots(p, returns)).as("the older lot stays").containsExactly(
                Map.entry("J2X-" + sfx, "5"));
        // S2: the quarantine transfer is not an unlinked restock
        assertThat(salesReturnInflowsAfterLinked()).as("unlinked sales_return inflows").isEqualTo(before);
        assertIntegrityCleanFor(p);
    }

    @Test
    @DisplayName("S1 serial + lot: damaged goods go to quarantine with their own serials and lot; the rejected unit is"
            + " the one named, issued as a linked reversal of its receipt, and can come back again")
    void serialLotDamagedWithReject() {
        String p = product("J2SL-", Map.of("serialTracking", true, "batchTracking", true));
        receive(p, returns, 1, 300, m -> m.batch("J2LX-" + sfx).serials(List.of("J2LX-" + sfx + "-1")));
        List<String> sold = List.of("J2L1-" + sfx + "-1", "J2L1-" + sfx + "-2", "J2L1-" + sfx + "-3");
        receive(p, yard, 3, 300, m -> m.batch("J2L1-" + sfx).serials(sold));
        String so = order(p, 3);
        String loadLine = deliver(so, lineId(so, 0), 3, sold);

        String r = approvedReturn(so, lineId(so, 0), 3, loadLine);
        receiveReturn(r, sold);
        assertThat(returnable(so, 0)).isZero();
        money("/sales/returns/" + r + "/inspect", Map.of("lines", List.of(Map.of("lineId", returnLineId(r),
                "disposition", "damaged", "locationId", quarantine, "rejectedQty", 1, "rejectReason", "not ours",
                "rejectedSerialNumbers", List.of(sold.get(1))))));

        assertThat(serial(p, sold.get(1)).get("status")).as("the rejected unit leaves").isEqualTo("issued");
        assertThat(serial(p, sold.get(0))).containsEntry("status", "in_stock").containsEntry("locationId", quarantine);
        assertThat(serial(p, sold.get(2))).containsEntry("status", "in_stock").containsEntry("locationId", quarantine);
        assertThat(serial(p, "J2LX-" + sfx + "-1")).containsEntry("status", "in_stock").containsEntry("locationId",
                returns);
        assertThat(lots(p, quarantine)).containsExactly(Map.entry("J2L1-" + sfx, "2"));
        List<Map<String, Object>> rejected = rejectRows(r);
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0)).containsEntry("serialNumber", sold.get(1)).containsEntry("reversedType",
                "sales_return").containsEntry("reversedId", r);
        // the rejected unit went back to the customer: it can come back on another return
        assertThat(returnable(so, 0)).isEqualTo(1);
        assertIntegrityCleanFor(p);
    }

    @Test
    @DisplayName("S1 reject: a rejected quantity reverses the return's receipt at receipt cost (not the receiving"
            + " location's average) and stays returnable")
    void rejectIsALinkedReversalAtReceiptCost() {
        String p = product("J2R-", Map.of());
        receive(p, returns, 10, 90, m -> { });
        receive(p, yard, 100, 30, m -> { });
        String so = order(p, 3);
        String loadLine = deliver(so, lineId(so, 0), 3, List.of());

        String r = approvedReturn(so, lineId(so, 0), 2, loadLine);
        receiveReturn(r, List.of());
        assertThat(returnable(so, 0)).isEqualTo(1);
        money("/sales/returns/" + r + "/inspect", Map.of("lines", List.of(Map.of("lineId", returnLineId(r),
                "disposition", "restock", "rejectedQty", 1, "rejectReason", "not ours"))));

        List<Map<String, Object>> rejected = rejectRows(r);
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0)).containsEntry("reversedType", "sales_return").containsEntry("reversedId", r);
        assertThat((BigDecimal) rejected.get(0).get("unitCost")).as("at receipt cost").isEqualByComparingTo("30");
        assertThat(onHand(p, returns)).isEqualByComparingTo("11");
        assertThat(returnable(so, 0)).as("1 kept back, 2 still with the customer").isEqualTo(2);
        assertIntegrityCleanFor(p);
    }

    // ------------------------------------------------------------------ N1

    @Test
    @DisplayName("N1 a return of one variant of a product sold in several variants is credited on that variant")
    void multiVariantReturnIsCredited() {
        String p = product("J2V-", Map.of());
        JsonNode attr = ok(201, "POST", "/variant-attributes", Map.of("name", "J2 shade " + sfx, "values",
                List.of(Map.of("name", "Red"), Map.of("name", "Blue"))));
        JsonNode cfg = ok(200, "PUT", "/products/" + p + "/attribute-lines", Map.of("lines", List.of(Map.of(
                "attributeId", attr.get("id").asString(), "valueIds", List.of(attr.get("values").get(0).get("id")
                        .asString(), attr.get("values").get(1).get("id").asString())))));
        Map<String, String> v = new LinkedHashMap<>();
        for (JsonNode x : cfg.get("variants")) {
            v.put(x.get("name").asString(), x.get("id").asString());
        }
        receive(p, yard, 10, 30, m -> m.variant(v.get("Red")));
        receive(p, yard, 10, 30, m -> m.variant(v.get("Blue")));
        String so = order(List.of(Map.of("productId", p, "variantId", v.get("Red"), "quantity", 2),
                Map.of("productId", p, "variantId", v.get("Blue"), "quantity", 2)));
        JsonNode ls = lines(so);
        String blue = null;
        String red = null;
        for (JsonNode l : ls) {
            if (v.get("Blue").equals(l.get("variantId").asString())) {
                blue = l.get("id").asString();
            } else {
                red = l.get("id").asString();
            }
        }
        deliver(so, red, 2, List.of());
        String blueLoad = deliver(so, blue, 2, List.of());
        String inv = money("/sales/orders/" + so + "/invoices", Map.of("mode", "regular")).get("id").asString();
        money("/invoices/" + inv + "/post", null);
        drainOutboxFully();

        String r = approvedReturn(so, blue, 1, blueLoad);
        money("/sales/returns/" + r + "/receive", Map.of());
        money("/sales/returns/" + r + "/inspect", Map.of());
        JsonNode closed = money("/sales/returns/" + r + "/close", Map.of("outcome", "credit_note"));
        String cn = closed.get("creditNoteId").asString();
        assertThat(jdbc.sql("SELECT \"variantId\" FROM \"DocumentLine\" WHERE \"documentId\" = ?").param(cn)
                .query(String.class).list()).containsExactly(v.get("Blue"));
        assertIntegrityCleanFor(p);
    }

    // ------------------------------------------------------------------ SO credit link

    @Test
    @DisplayName("J2 a credit note from the invoicing routes cannot restock goods of a sales-order invoice (no sale"
            + " link, no return); as a value credit (disposition scrap) it posts and leaves stock and the order's"
            + " quantities alone")
    void genericCreditOnASaleInvoiceCannotRestock() {
        String p = product("J2CN-", Map.of());
        receive(p, yard, 10, 30, m -> { });
        String so = order(p, 4);
        deliver(so, lineId(so, 0), 4, List.of());
        String inv = money("/sales/orders/" + so + "/invoices", Map.of("mode", "regular")).get("id").asString();
        money("/invoices/" + inv + "/post", null);
        drainOutboxFully();
        String cn = ok(200, "POST", "/credit-notes", Map.of("partnerId", customer, "issueDate", java.time.LocalDate.now(
                java.time.ZoneId.of("Africa/Kampala")).toString(), "reversedDocumentId", inv, "lines", List.of(Map.of(
                        "productId", p, "quantity", 1, "unitPrice", 100)))).get("id").asString();

        Res restock = call("POST", "/credit-notes/" + cn + "/post", null, key(adminToken));
        assertThat(restock.status()).as(restock.raw().body()).isEqualTo(400);
        assertThat(restock.body().get("message").asString()).isEqualTo("Goods sold on a sales order come back on a"
                + " sales return: record the return on the sale, or post this credit note with disposition scrap if no"
                + " goods come back");
        assertThat(onHand(p, yard)).isEqualByComparingTo("6");

        money("/credit-notes/" + cn + "/post?disposition=scrap", null);
        drainOutboxFully();
        assertThat(onHand(p, yard)).isEqualByComparingTo("6");
        assertThat(lines(so).get(0).get("qtyCredited").asDouble()).as("a value credit").isZero();
        assertThat(returnable(so, 0)).isEqualTo(4);
        assertIntegrityCleanFor(p);
    }

    // ------------------------------------------------------------------ N2

    @Test
    @DisplayName("N2 a branch-restricted user cannot receive a return into, or quarantine it at, a location outside"
            + " their data access")
    void receiveAndInspectNeedTheLocationInScope() {
        String p = product("J2N-", Map.of());
        receive(p, yard, 10, 30, m -> { });
        String so = order(p, 2);
        String loadLine = deliver(so, lineId(so, 0), 2, List.of());
        String r = approvedReturn(so, lineId(so, 0), 2, loadLine);

        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "J2 yard keeper " + sfx,
                        everyPermissionBut(List.of(Permissions.SALES__BRANCH_OVERRIDE))).update();
        String email = "j2-keeper-" + sfx + "@demo.test";
        String userId = createUser(demoOrg, email, "Keeper@12345", role);
        ok(200, "PUT", "/user-data-scopes/" + userId, Map.of("branchIds", List.of(), "locationIds", List.of(yard)));
        String token = login("DEMO", email, "Keeper@12345");
        jdbc.sql("UPDATE \"SalesOrder\" SET \"ownerId\" = ?, \"branchId\" = NULL WHERE id = ?").params(userId, so)
                .update();

        Res outside = call("POST", "/sales/returns/" + r + "/receive", Map.of("locationId", returns), key(token));
        assertThat(outside.status()).as(outside.raw().body()).isEqualTo(403);
        assertThat(outside.body().get("message").asString()).isEqualTo("This location is outside your data access");
        assertThat(onHand(p, returns)).isEqualByComparingTo("0");

        Res inScope = call("POST", "/sales/returns/" + r + "/receive", Map.of("locationId", yard), key(token));
        assertThat(inScope.status()).as(inScope.raw().body()).isLessThan(300);
        Res quarantined = call("POST", "/sales/returns/" + r + "/inspect", Map.of("lines", List.of(Map.of("lineId",
                returnLineId(r), "disposition", "quarantine", "locationId", quarantine))), key(token));
        assertThat(quarantined.status()).as(quarantined.raw().body()).isEqualTo(403);
        assertThat(onHand(p, quarantine)).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------ S3

    @Test
    @DisplayName("S3 a fleet proof of delivery that puts goods back races a return receive of the same order and"
            + " product: both succeed, no deadlock")
    void podRacesReturnReceive() throws Exception {
        String p = product("J2RC-", Map.of());
        receive(p, yard, 200, 30, m -> { });
        for (int round = 0; round < 3; round++) {
            String so = order(p, 10);
            String first = deliver(so, lineId(so, 0), 5, List.of());
            String r = approvedReturn(so, lineId(so, 0), 2, first);
            JsonNode trip = dispatched(so, lineId(so, 0), 5, List.of());
            String tripId = trip.get("id").asString();
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("loadLineId", trip.get("lines").get(0).get("id").asString());
            line.put("deliveredQty", 3);
            line.put("returnedQty", 2);
            line.put("reason", "other");
            Map<String, Object> pod = Map.of("receiverName", "Site agent", "latitude", 0.3137, "longitude", 32.5812,
                    "signature", PNG, "lines", List.of(line));
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch go = new CountDownLatch(1);
                Future<Res> a = pool.submit(() -> {
                    go.await();
                    return call("POST", "/fleet/trips/" + tripId + "/proof-of-delivery", pod, key(adminToken));
                });
                Future<Res> b = pool.submit(() -> {
                    go.await();
                    return call("POST", "/sales/returns/" + r + "/receive", Map.of("locationId", yard),
                            key(adminToken));
                });
                go.countDown();
                Res podRes = a.get(60, TimeUnit.SECONDS);
                Res recRes = b.get(60, TimeUnit.SECONDS);
                assertThat(podRes.status()).as("round " + round + " POD " + podRes.raw().body()).isLessThan(300);
                assertThat(recRes.status()).as("round " + round + " receive " + recRes.raw().body()).isLessThan(300);
            } finally {
                pool.shutdownNow();
            }
            drainOutboxFully();
        }
        assertThat(jdbc.sql("SELECT COALESCE(sum(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ?").param(p)
                .query(BigDecimal.class).single()).as("200 − 3 × (5 + 5) + 3 × (2 + 2), every location")
                .isEqualByComparingTo("182");
        assertIntegrityCleanFor(p);
    }
}
