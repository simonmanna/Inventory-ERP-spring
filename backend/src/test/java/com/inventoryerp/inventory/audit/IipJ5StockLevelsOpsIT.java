package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * IIP J5 (web and ops): the Stock Levels universe (D6), the single-aggregate {@code /inventory/stats} (D9 / S-9) and
 * the ledger trace indexes of V750 (D8).
 *
 * <ul>
 *   <li>D9: the stats are one SQL aggregate now; the counts must equal the old per-product Java count (the Nest rule)
 *       for an unrestricted and a branch-restricted user.</li>
 *   <li>D6: {@code stockOnly=true} (post-parity, opt-in) lists and counts stock-tracked goods only; a product that is no
 *       longer tracked but still holds stock stays listed. Without the flag the route lists every product, as Nest.</li>
 *   <li>D8: the lot and serial ledger reads use the new indexes; the redundant reference index is gone.</li>
 * </ul>
 */
class IipJ5StockLevelsOpsIT extends InventoryAuditSupport {

    private static final String PASSWORD = "IipJ5@12345";

    String tag;
    String low;
    String plenty;
    String empty;
    String service;
    String consumableLow;
    String untrackedHolding;
    String feeTracked;

    @BeforeAll
    void fixtures() {
        tag = "J5" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        low = product(tag + "-LOW", Map.of("minQuantity", 10));
        plenty = product(tag + "-PLENTY");
        empty = product(tag + "-EMPTY");
        service = product(tag + "-SERVICE", Map.of("productType", "service", "trackInventory", false));
        consumableLow = product(tag + "-CONS", Map.of("productType", "consumable", "minQuantity", 3));
        untrackedHolding = product(tag + "-LEGACY");
        feeTracked = product(tag + "-FEE", Map.of("productType", "fee"));
        okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(item(low, 5, 2), item(plenty, 20, 1),
                item(untrackedHolding, 4, 3))));
        okA(200, "POST", "/inventory/direct-stock/in", direct(alt, List.of(item(consumableLow, 2, 1))));
        // A product switched off tracking while it still holds stock (legacy data): it must stay visible.
        jdbc.sql("UPDATE \"Product\" SET \"trackInventory\" = false WHERE id = ?").param(untrackedHolding).update();
    }

    // ------------------------------------------------------------------ D9 / S-9

    @Test
    @DisplayName("D9: /inventory/stats (one SQL aggregate) equals the per-product count of Nest, unrestricted and"
            + " branch-restricted; the JSON keys are unchanged")
    void statsMatchPerProductCount() {
        JsonNode all = okA(200, "GET", "/inventory/stats", null);
        assertThat(fieldNames(all)).containsExactly("totalItems", "lowStockCount", "totalLocations", "totalProducts");
        Map<String, Long> expected = legacyStats(null, false);
        assertThat(all.get("totalItems").asLong()).isEqualTo(expected.get("totalItems"));
        assertThat(all.get("lowStockCount").asLong()).isEqualTo(expected.get("lowStockCount"));
        assertThat(all.get("totalProducts").asLong()).isEqualTo(expected.get("totalProducts"));
        long activeLocations = asOrg(() -> jdbc.sql("SELECT count(*) FROM \"InventoryLocation\" WHERE"
                + " \"organizationId\" = ? AND \"isActive\" = true AND \"deletedAt\" IS NULL").param(org)
                .query(Long.class).single());
        assertThat(all.get("totalLocations").asLong()).isEqualTo(activeLocations);
        // Our fixtures alone: low (5 ≤ 10) and the consumable (2 ≤ 3) are low; four of them hold stock.
        assertThat(expected.get("lowStockCount")).isGreaterThanOrEqualTo(2);

        String mainOnly = scopedUser(List.of(main));
        JsonNode scoped = call("GET", "/inventory/stats", null, mainOnly).body();
        Map<String, Long> expectedScoped = legacyStats(List.of(main), false);
        assertThat(scoped.get("totalItems").asLong()).isEqualTo(expectedScoped.get("totalItems"));
        assertThat(scoped.get("lowStockCount").asLong()).isEqualTo(expectedScoped.get("lowStockCount"));
        assertThat(scoped.get("totalProducts").asLong()).isEqualTo(expectedScoped.get("totalProducts"));
        assertThat(scoped.get("totalLocations").asLong()).isEqualTo(1);
        // The consumable's stock is in ALT: outside the main-only scope it neither counts in stock nor low.
        assertThat(expectedScoped.get("lowStockCount")).isEqualTo(expected.get("lowStockCount") - 1);
    }

    @Test
    @DisplayName("D6: stats?stockOnly=true counts the Stock Levels universe (stock-tracked goods + anything holding"
            + " stock)")
    void statsStockOnly() {
        JsonNode stockOnly = okA(200, "GET", "/inventory/stats?stockOnly=true", null);
        Map<String, Long> expected = legacyStats(null, true);
        assertThat(stockOnly.get("totalProducts").asLong()).isEqualTo(expected.get("totalProducts"));
        assertThat(stockOnly.get("totalItems").asLong()).isEqualTo(expected.get("totalItems"));
        assertThat(stockOnly.get("lowStockCount").asLong()).isEqualTo(expected.get("lowStockCount"));
        JsonNode all = okA(200, "GET", "/inventory/stats", null);
        // At least the service and the fee of the fixtures are left out.
        assertThat(stockOnly.get("totalProducts").asLong()).isLessThanOrEqualTo(all.get("totalProducts").asLong() - 2);
    }

    // ------------------------------------------------------------------ D6

    @Test
    @DisplayName("D6: product-stock-levels?stockOnly=true leaves out services and fees, keeps a product still holding"
            + " stock; without the flag every product is listed (Nest)")
    void stockLevelsStockOnly() {
        Set<String> stockOnly = listedIds("&stockOnly=true");
        assertThat(stockOnly).contains(low, plenty, empty, consumableLow, untrackedHolding)
                .doesNotContain(service, feeTracked);
        Set<String> every = listedIds("");
        assertThat(every).contains(low, plenty, empty, consumableLow, untrackedHolding, service, feeTracked);
        // The low / out filters (SQL CTE branch) honour the flag too.
        Set<String> out = listedIds("&stockOnly=true&outOfStock=true");
        assertThat(out).contains(empty).doesNotContain(service, feeTracked, low);
        Set<String> outAll = listedIds("&outOfStock=true");
        assertThat(outAll).contains(empty, service, feeTracked);
        // Paging: one per page, totals agree with the unpaged list.
        JsonNode page2 = okA(200, "GET", "/inventory/product-stock-levels?search=" + tag
                + "&stockOnly=true&page=2&pageSize=1", null);
        assertThat(page2.get("meta").get("total").asInt()).isEqualTo(stockOnly.size());
        assertThat(page2.get("meta").get("totalPages").asInt()).isEqualTo(stockOnly.size());
        assertThat(page2.get("data").size()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ D8

    @Test
    @DisplayName("D8: V750 indexes the ledger lot and serial reads; the redundant reference index is dropped")
    void ledgerTraceIndexes() {
        Map<String, String> defs = new HashMap<>();
        jdbc.sql("SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'InventoryLedger'").query()
                .listOfRows().forEach(r -> defs.put((String) r.get("indexname"), (String) r.get("indexdef")));
        assertThat(defs).containsKeys("InventoryLedger_organizationId_batchId_idx", "InventoryLedger_serialId_idx",
                "InventoryLedger_reference_seq_idx")
                .doesNotContainKey("InventoryLedger_organizationId_referenceType_referenceId_idx");
        assertThat(defs.get("InventoryLedger_organizationId_batchId_idx")).contains("WHERE (\"batchId\" IS NOT NULL)");

        String lotProduct = product(tag + "-LOT", Map.of("batchTracking", true));
        Map<String, Object> line = item(lotProduct, 3, 2);
        line.put("batchNumber", tag + "-B1");
        okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(line)));
        String batchId = asOrg(() -> jdbc.sql("SELECT \"batchId\" FROM \"InventoryLedger\" WHERE \"organizationId\" = ?"
                + " AND \"productId\" = ? AND \"batchId\" IS NOT NULL LIMIT 1").params(org, lotProduct)
                .query(String.class).single());
        // The trace reads (lot recall joins the ledger on batchId within the org; serial history by serialId).
        List<String> lotPlan = plan("EXPLAIN SELECT g.id FROM \"InventoryLedger\" g WHERE g.\"organizationId\" = ?"
                + " AND g.\"batchId\" = ?", org, batchId);
        assertThat(String.join("\n", lotPlan)).contains("InventoryLedger_organizationId_batchId_idx");
        List<String> serialPlan = plan("EXPLAIN SELECT g.id FROM \"InventoryLedger\" g WHERE g.\"serialId\" = ?",
                "no-such-serial");
        assertThat(String.join("\n", serialPlan)).contains("InventoryLedger_serialId_idx");
        // The (org, referenceType, referenceId) lookups keep InventoryLedger_reference_seq_idx (asserted present above);
        // which index the planner picks on a tiny test table is not stable, so it is not asserted.
    }

    // ------------------------------------------------------------------ helpers

    /** The plan of {@code sql} with sequential scans priced out (the test tables are tiny), in the tenant scope. */
    List<String> plan(String sql, Object... params) {
        return asOrg(() -> {
            jdbc.sql("SET LOCAL enable_seqscan = off").update();
            jdbc.sql("SET LOCAL enable_bitmapscan = on").update();
            List<String> rows = jdbc.sql(sql).params(params).query(String.class).list();
            System.out.println("IIP J5 plan: " + sql + "\n  " + String.join("\n  ", rows));
            return rows;
        });
    }

    Set<String> listedIds(String query) {
        JsonNode page = okA(200, "GET", "/inventory/product-stock-levels?search=" + tag + "&pageSize=200" + query, null);
        Set<String> ids = new HashSet<>();
        page.get("data").forEach(r -> ids.add(r.get("id").asString()));
        return ids;
    }

    static List<String> fieldNames(JsonNode n) {
        List<String> names = new ArrayList<>();
        n.properties().forEach(e -> names.add(e.getKey()));
        return names;
    }

    /**
     * The pre-J5 count, row by row in Java (the Nest rule): in stock = a quant above zero (restricted: the in-scope
     * sum above zero); low = a minimum is set and 0 &lt; qty &lt;= minimum. {@code stockOnly}: stock-tracked goods plus
     * any product holding non-zero stock.
     */
    Map<String, Long> legacyStats(List<String> locations, boolean stockOnly) {
        List<Map<String, Object>> products = asOrg(() -> jdbc.sql("SELECT id, \"minQuantity\", \"trackInventory\","
                + " \"productType\"::text AS t FROM \"Product\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .param(org).query().listOfRows());
        List<Map<String, Object>> quants = asOrg(() -> jdbc.sql("SELECT \"productId\", \"locationId\", quantity FROM"
                + " \"StockItem\" WHERE \"organizationId\" = ?").param(org).query().listOfRows());
        Map<String, List<Map<String, Object>>> byProduct = new LinkedHashMap<>();
        quants.forEach(q -> byProduct.computeIfAbsent((String) q.get("productId"), k -> new ArrayList<>()).add(q));
        long total = 0;
        long items = 0;
        long lowCount = 0;
        for (Map<String, Object> p : products) {
            List<Map<String, Object>> rows = byProduct.getOrDefault((String) p.get("id"), List.of()).stream()
                    .filter(q -> locations == null || locations.contains((String) q.get("locationId"))).toList();
            BigDecimal qty = rows.stream().map(q -> dec(q.get("quantity"))).reduce(BigDecimal.ZERO, BigDecimal::add);
            boolean nonZero = rows.stream().anyMatch(q -> dec(q.get("quantity")).signum() != 0);
            boolean tracked = Boolean.TRUE.equals(p.get("trackInventory"))
                    && List.of("stockable", "consumable").contains((String) p.get("t"));
            if (stockOnly && !tracked && !nonZero) {
                continue;
            }
            total++;
            boolean has = locations == null ? rows.stream().anyMatch(q -> dec(q.get("quantity")).signum() > 0)
                    : qty.signum() > 0;
            if (has) {
                items++;
            }
            BigDecimal min = p.get("minQuantity") == null ? BigDecimal.ZERO : dec(p.get("minQuantity"));
            if (min.signum() > 0 && qty.signum() > 0 && qty.compareTo(min) <= 0) {
                lowCount++;
            }
        }
        return Map.of("totalItems", items, "lowStockCount", lowCount, "totalProducts", total);
    }

    /** A user of the audit org with every permission, restricted to {@code locations}. */
    String scopedUser(List<String> locations) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, org, "J5 " + role, Permissions.ALL.toArray(
                        String[]::new)).update();
        String email = "j5-" + UUID.randomUUID().toString().substring(0, 8) + "@audit.test";
        String userId = createUser(org, email, PASSWORD, role);
        okA(200, "PUT", "/user-data-scopes/" + userId, Map.of("branchIds", List.of(), "locationIds", locations));
        return login(orgCode, email, PASSWORD);
    }
}
