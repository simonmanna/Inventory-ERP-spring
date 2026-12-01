package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * K4 (inventory last mile): X-11, a reserved repair part holds its stock (an inventory reservation that other issuers
 * respect, consumed by the issue, released by delete / order cancel / close); S11, the integrity report finds bin
 * sub-ledger drift and orphan pick orders, and the existing cancel route clears an orphan. Each scenario runs in its
 * own organisation and ends with integrity (report-only checks included) and the GL tie-out green.
 */
class K4RepairBinsIT extends InventoryAuditSupport {

    void use(AuditOrg o) {
        org = o.id();
        orgCode = o.code();
        auditUserId = o.userId();
        auditToken = o.token();
        main = o.main();
        alt = o.alt();
        categoryId = o.categoryId();
        uomId = o.uomId();
    }

    void fresh() {
        use(newOrg());
    }

    String repairOrder() {
        return okA(201, "POST", "/repair/orders", Map.of("itemType", "Phone", "brand", "Acme", "serialNumber",
                "SN-" + UUID.randomUUID().toString().substring(0, 8))).get("id").asString();
    }

    Res reserve(String orderId, String productId, int qty) {
        return api("POST", "/repair/orders/" + orderId + "/parts", Map.of("productId", productId, "quantity", qty,
                "locationId", main));
    }

    JsonNode atp(String productId) {
        return okA(200, "GET", "/inventory/reservations/atp?productId=" + productId + "&locationId=" + main, null);
    }

    String reservationStatus(String partId) {
        return asOrg(() -> jdbc.sql("SELECT string_agg(status::text, ',' ORDER BY \"createdAt\") FROM"
                + " \"StockReservation\" WHERE \"organizationId\" = ? AND \"sourceType\" = 'repair_part'"
                + " AND \"sourceId\" = ?").params(org, partId).query(String.class).optional().orElse(null));
    }

    void transition(String orderId, String... statuses) {
        for (String s : statuses) {
            okA(201, "POST", "/repair/orders/" + orderId + "/transition", Map.of("status", s));
        }
    }

    @Test
    @DisplayName("X-11: a reserved repair part holds stock; issue consumes it, delete / cancel / close release it")
    void repairReserveHoldsStock() {
        fresh();
        String screen = product("SCREEN");
        okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(item(screen, 10, 5))));
        String order = repairOrder();

        Res reserved = reserve(order, screen, 4);
        assertThat(reserved.status()).as(reserved.raw().body()).isEqualTo(201);
        String part = reserved.body().get("id").asString();
        // another issuer sees less free stock: ATP, and the engine refuses to take the held units
        assertThat(num(atp(screen).get("reserved"))).isEqualByComparingTo("4");
        assertThat(num(atp(screen).get("available"))).isEqualByComparingTo("6");
        assertThat(reservationStatus(part)).isEqualTo("active");
        Res taken = api("POST", "/inventory/direct-stock/out", direct(main, List.of(item(screen, 7, null))));
        assertThat(taken.status()).as(taken.raw().body()).isEqualTo(400);
        assertThat(taken.body().get("message").asString()).isEqualTo("Insufficient unreserved stock for SCREEN: on"
                + " hand 10, reserved for repair orders 4, requested 7.");
        okA(200, "POST", "/inventory/direct-stock/out", direct(main, List.of(item(screen, 2, null))));
        assertThat(onHand(screen, main)).isEqualByComparingTo("8");

        // a reserve beyond the free stock is refused and leaves nothing behind
        Res over = reserve(order, screen, 5);
        assertThat(over.status()).as(over.raw().body()).isEqualTo(400);
        assertThat(over.body().get("message").asString()).isEqualTo("Insufficient unreserved stock for SCREEN: on"
                + " hand 8, already reserved 4, requested 5.");
        assertThat(okA(200, "GET", "/repair/parts?repairOrderId=" + order, null)).hasSize(1);

        // the issue consumes the part's own reservation (it is not refused by it)
        JsonNode issued = okA(201, "POST", "/repair/parts/" + part + "/issue", Map.of());
        assertThat(issued.get("status").asString()).isEqualTo("issued");
        assertThat(onHand(screen, main)).isEqualByComparingTo("4");
        assertThat(reservationStatus(part)).isEqualTo("consumed");
        assertThat(num(atp(screen).get("reserved"))).isEqualByComparingTo("0");

        // delete releases
        String deleted = reserve(order, screen, 2).body().get("id").asString();
        assertThat(num(atp(screen).get("available"))).isEqualByComparingTo("2");
        okA(200, "DELETE", "/repair/parts/" + deleted, null);
        assertThat(reservationStatus(deleted)).isEqualTo("released");
        assertThat(num(atp(screen).get("available"))).isEqualByComparingTo("4");

        // cancelling the order releases what its parts hold; a cancelled order takes no new part
        String held = reserve(order, screen, 3).body().get("id").asString();
        assertThat(num(atp(screen).get("available"))).isEqualByComparingTo("1");
        transition(order, "cancelled");
        assertThat(reservationStatus(held)).isEqualTo("released");
        assertThat(num(atp(screen).get("available"))).isEqualByComparingTo("4");
        Res late = reserve(order, screen, 1);
        assertThat(late.status()).isEqualTo(400);
        assertThat(late.body().get("message").asString())
                .isEqualTo("Repair order is closed/cancelled — parts cannot be reserved");

        // closing an order releases too
        String closing = repairOrder();
        String kept = reserve(closing, screen, 2).body().get("id").asString();
        transition(closing, "diagnosis", "waiting_approval", "approved", "repairing", "testing", "ready_pickup",
                "delivered", "closed");
        assertThat(reservationStatus(kept)).isEqualTo("released");
        assertThat(num(atp(screen).get("reserved"))).isEqualByComparingTo("0");

        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    // ------------------------------------------------------------------ S11

    String bin(String code) {
        return okA(201, "POST", "/warehouse/bins", Map.of("locationId", main, "code", code + "-"
                + UUID.randomUUID().toString().substring(0, 4))).get("id").asString();
    }

    void putaway(String productId, int qty, String binId) {
        JsonNode t = okA(201, "POST", "/warehouse/tasks", Map.of("locationId", main, "type", "putaway", "productId",
                productId, "quantity", qty, "toBinId", binId));
        okA(200, "POST", "/warehouse/tasks/" + t.get("id").asString() + "/complete", Map.of());
    }

    void completeAll(JsonNode tasks) {
        for (JsonNode t : tasks) {
            if ("open".equals(t.get("status").asString())) {
                okA(200, "POST", "/warehouse/tasks/" + t.get("id").asString() + "/complete", Map.of());
            }
        }
    }

    JsonNode stockOutDoc(String productId, int qty) {
        return okA(200, "POST", "/inventory/stock-outs", Map.of("locationId", main, "responsibleById", auditUserId,
                "approvedById", auditUserId, "category", "sample", "items", List.of(Map.of("productId", productId,
                        "qty", qty))));
    }

    JsonNode sourcedPick(String outCode, String productId, int qty) {
        return okA(201, "POST", "/warehouse/pick-orders", Map.of("locationId", main, "steps", 2, "sourceType",
                "stock_out", "sourceRef", outCode, "lines", List.of(Map.of("productId", productId, "quantity", qty))));
    }

    JsonNode check(String key) {
        return integrityCheck(integrityReport(), key);
    }

    /** The failing rows of {@code key} that name {@code field} = {@code value}. */
    List<JsonNode> rowsOf(String key, String field, String value) {
        JsonNode c = check(key);
        List<JsonNode> out = new ArrayList<>();
        c.get("rows").forEach(r -> {
            if (value.equals(r.path(field).asString())) {
                out.add(r);
            }
        });
        return out;
    }

    @Test
    @DisplayName("S11: bin_drift reports bins holding more than the ledger (stock-out bypass and a direct tweak)")
    void binDriftIsReported() {
        fresh();
        String rope = product("ROPE");
        okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(item(rope, 10, 5))));
        String b1 = bin("D1");
        putaway(rope, 10, b1);
        assertThat(check("bin_drift").get("ok").asBoolean()).as(check("bin_drift").toString()).isTrue();

        // an issue outside the pick orders leaves the bins holding 4 more than the ledger
        okA(200, "POST", "/inventory/direct-stock/out", direct(main, List.of(item(rope, 4, null))));
        // and a direct change of the sub-ledger (inside the tenant's transaction) adds 1 more
        asOrgRun(() -> jdbc.sql("UPDATE \"WarehouseBinStock\" SET quantity = quantity + 1 WHERE \"organizationId\" = ?"
                + " AND \"binId\" = ? AND \"productId\" = ?").params(org, b1, rope).update());
        JsonNode drift = check("bin_drift");
        assertThat(drift.get("ok").asBoolean()).isFalse();
        assertThat(drift.get("failures").asLong()).isEqualTo(1);
        JsonNode row = drift.get("rows").get(0);
        assertThat(row.get("productId").asString()).isEqualTo(rope);
        assertThat(row.get("locationId").asString()).isEqualTo(main);
        assertThat(num(row.get("locationQty"))).isEqualByComparingTo("6");
        assertThat(num(row.get("binnedQty"))).isEqualByComparingTo("11");
        assertThat(num(row.get("excessQty"))).isEqualByComparingTo("5");
        // a location filter keeps it; another location's report does not show it
        JsonNode scoped = okA(200, "GET", "/inventory/reports/integrity?locationId=" + main, null);
        assertThat(integrityCheck(scoped, "bin_drift").get("ok").asBoolean()).isFalse();
        JsonNode other = okA(200, "GET", "/inventory/reports/integrity?locationId=" + alt, null);
        assertThat(integrityCheck(other, "bin_drift").get("ok").asBoolean()).isTrue();
        // report-only: the gating checks stay green
        assertIntegrityGreen();

        // the existing reconcile (an explicit user action) trims the bins: the check clears
        okA(200, "POST", "/warehouse/locations/" + main + "/reconcile", Map.of());
        assertThat(check("bin_drift").get("ok").asBoolean()).isTrue();
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    @Test
    @DisplayName("S11: pick orders whose document is cancelled, gone or fulfilled are reported; cancel clears them")
    void orphanPickOrders() {
        fresh();
        String nuts = product("NUTS");
        okA(200, "POST", "/inventory/direct-stock/in", direct(main, List.of(item(nuts, 10, 5))));
        String b1 = bin("R1");
        putaway(nuts, 10, b1);

        // cancelled: a pending stock-out with a released, picked order; the document is then cancelled
        JsonNode doc = stockOutDoc(nuts, 2);
        JsonNode pick = sourcedPick(doc.get("outCode").asString(), nuts, 2);
        String pickId = pick.get("id").asString();
        completeAll(okA(200, "POST", "/warehouse/pick-orders/" + pickId + "/release", null).get("tasks"));
        assertThat(check("pick_orders_orphaned").get("ok").asBoolean()).isTrue();
        okA(200, "POST", "/inventory/stock-outs/" + doc.get("id").asString() + "/cancel", null);
        List<JsonNode> rows = rowsOf("pick_orders_orphaned", "pickOrderId", pickId);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().get("kind").asString()).isEqualTo("source_cancelled");
        assertThat(rows.getFirst().get("sourceStatus").asString()).isEqualTo("cancelled");
        assertThat(num(rows.getFirst().get("stagedQty"))).isEqualByComparingTo("2");
        // the existing cancel route releases what it holds: the picked units go back into a bin
        okA(200, "POST", "/warehouse/pick-orders/" + pickId + "/cancel", Map.of("returnBinId", b1));
        assertThat(rowsOf("pick_orders_orphaned", "pickOrderId", pickId)).isEmpty();
        assertThat(asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"WarehouseBinStock\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ?").params(org, nuts).query(BigDecimal.class).single()))
                .isEqualByComparingTo("10");

        // gone: the order's document cannot be found any more (released, its tasks hold 3 in the bin)
        JsonNode doc2 = stockOutDoc(nuts, 3);
        String gone = sourcedPick(doc2.get("outCode").asString(), nuts, 3).get("id").asString();
        okA(200, "POST", "/warehouse/pick-orders/" + gone + "/release", null);
        asOrgRun(() -> jdbc.sql("UPDATE \"WarehousePickOrder\" SET \"sourceId\" = ?, \"sourceRef\" = ? WHERE id = ?")
                .params(UUID.randomUUID().toString(), "GONE-" + UUID.randomUUID().toString().substring(0, 6), gone)
                .update());
        List<JsonNode> goneRows = rowsOf("pick_orders_orphaned", "pickOrderId", gone);
        assertThat(goneRows).hasSize(1);
        assertThat(goneRows.getFirst().get("kind").asString()).isEqualTo("source_missing");
        assertThat(num(goneRows.getFirst().get("openPickQty"))).isEqualByComparingTo("3");
        okA(200, "POST", "/warehouse/pick-orders/" + gone + "/cancel", Map.of());
        assertThat(rowsOf("pick_orders_orphaned", "pickOrderId", gone)).isEmpty();
        okA(200, "POST", "/inventory/stock-outs/" + doc2.get("id").asString() + "/cancel", null);

        // fulfilled: the stock-out posted and its first pick order shipped all of it; a second one has nothing left
        JsonNode doc3 = stockOutDoc(nuts, 2);
        String outCode = doc3.get("outCode").asString();
        okA(200, "POST", "/inventory/stock-outs/" + doc3.get("id").asString() + "/approve", null);
        String first = sourcedPick(outCode, nuts, 2).get("id").asString();
        completeAll(okA(200, "POST", "/warehouse/pick-orders/" + first + "/release", null).get("tasks"));
        assertThat(rowsOf("pick_orders_orphaned", "pickOrderId", first)).as("a posted document's pick is live")
                .isEmpty();
        okA(200, "POST", "/warehouse/pick-orders/" + first + "/ship", Map.of());
        String second = sourcedPick(outCode, nuts, 1).get("id").asString();
        List<JsonNode> done = rowsOf("pick_orders_orphaned", "pickOrderId", second);
        assertThat(done).hasSize(1);
        assertThat(done.getFirst().get("kind").asString()).isEqualTo("source_fulfilled");
        assertThat(check("pick_orders_orphaned").get("failures").asLong()).isEqualTo(1);
        okA(200, "POST", "/warehouse/pick-orders/" + second + "/cancel", Map.of());

        assertThat(check("pick_orders_orphaned").get("ok").asBoolean()).isTrue();
        assertThat(check("bin_drift").get("ok").asBoolean()).isTrue();
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }
}
