package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.KitchenWaste;
import com.inventoryerp.pos.application.PosInvoiceService;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * K-review, second review: only reservations checked against free stock when they were made refuse other documents
 * (sales orders, processing jobs, repair parts, manual); production-order and POS-bill reservations are accepted over
 * and flagged (K-1). A flag sets aside only the reservations it ate into that are still active (K-2). Kitchen waste
 * holds its bill's reservation (K-3). A repair part's variant is checked at reserve time (N-3). Each scenario runs in its
 * own organisation and ends with integrity (report-only checks too) and the GL tie-out green.
 */
class KReview2IT extends InventoryAuditSupport {

    static final String FLAG = "reservation_overdrawn";
    static final String PO = "/manufacturing/production-orders/";

    @Autowired
    PosInvoiceService billing;

    @Autowired
    KitchenWaste kitchenWaste;

    String sessionId;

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
        sessionId = null;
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

    BigDecimal reserved(String product, String sourceType) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"StockReservation\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"locationId\" = ? AND status = 'active' AND"
                + " \"sourceType\" = ?").params(org, product, main, sourceType).query(BigDecimal.class).single());
    }

    Res directOut(String productId, int qty) {
        return api("POST", "/inventory/direct-stock/out", direct(main, List.of(item(productId, qty, null))));
    }

    Res manual(String productId, int qty) {
        return api("POST", "/inventory/reservations", Map.of("productId", productId, "locationId", main, "quantity",
                qty, "sourceType", "manual", "sourceId", "M-" + UUID.randomUUID()));
    }

    List<Map<String, Object>> flags(String product) {
        return asOrg(() -> jdbc.sql("SELECT quantity, reason, status FROM \"InventoryException\" WHERE"
                + " \"organizationId\" = ? AND kind = ? AND \"productId\" = ? ORDER BY \"createdAt\"")
                .params(org, FLAG, product).query().listOfRows());
    }

    static String msg(Res r) {
        JsonNode m = r.body().get("message");
        return m.isArray() ? m.get(0).asString() : m.asString();
    }

    void green() {
        assertIntegrityGreen(true, "feature_risk");
        assertGlTieOut();
    }

    /** {@link #green()} while a paid bill still waits for its drain (its posting job is run later in the test). */
    void greenAwaitingDrain() {
        assertIntegrityGreen(true, "feature_risk", "pos_invoice_unposted");
        assertGlTieOut();
    }

    void till() {
        String register = okA(201, "POST", "/cash-registers", Map.of("code", "KR2-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "KR2 till")).get("id").asString();
        sessionId = keyed(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0))
                .get("id").asString();
        orgSetting("inventory.stockPostingTiming", "\"at_fulfillment_complete\"");
        orgSetting("inventory.reservationMode", "\"invoice\"");
    }

    /** A POS order of {@code qty} × {@code product}, billed and paid; its stock not yet drained. {orderId, invoiceId}. */
    String[] billedSale(String product, int qty) {
        String orderId = okA(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(new LinkedHashMap<>(Map.of("productId", product,
                        "description", "Item", "quantity", qty, "unitPrice", 100))))).get("id").asString();
        keyed(200, "POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", qty * 100))));
        String invoiceId = asOrg(() -> jdbc.sql("SELECT \"invoiceId\" FROM \"Order\" WHERE id = ? AND"
                + " \"organizationId\" = ?").params(orderId, org).query(String.class).single());
        assertThat(invoiceId).as("the order is billed").isNotNull();
        return new String[] {orderId, invoiceId};
    }

    /** Drain the bill's stock (its posting job, with the bill as holder). */
    void drain(String orderId, String invoiceId) {
        String number = asOrg(() -> jdbc.sql("SELECT \"invoiceNumber\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(String.class).single());
        asOrgRun(() -> billing.enqueueStockPosting(orderId, invoiceId, number, "at_fulfillment_complete"));
        String job = asOrg(() -> jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                + " \"orderId\" = ?").params(org, orderId).query(String.class).single());
        TenantContext.run(TenantStore.user(org, auditUserId), () -> billing.processStockPostingJob(job));
        assertThat(asOrg(() -> jdbc.sql("SELECT status FROM \"StockPostingJob\" WHERE id = ?").param(job)
                .query(String.class).single())).isEqualTo("done");
    }

    String bom(String output, String component, int qty) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "Recipe " + UUID.randomUUID(), "outputProductId",
                output, "outputQuantity", 1, "lines", List.of(Map.of("componentProductId", component, "quantity",
                        qty))));
        String id = okA(201, "POST", "/manufacturing/boms", body).get("id").asString();
        okA(201, "POST", "/manufacturing/boms/" + id + "/activate", null);
        return id;
    }

    String confirmedOrder(String bomId) {
        String id = okA(201, "POST", "/manufacturing/production-orders", Map.of("bomId", bomId, "runs", 1,
                "locationId", main, "outputLocationId", alt)).get("id").asString();
        okA(201, "POST", PO + id + "/confirm", null);
        return id;
    }

    String materialLine(String orderId) {
        return okA(200, "GET", PO + orderId, null).get("materials").get(0).get("id").asString();
    }

    // ------------------------------------------------------------------ K-1

    @Test
    @DisplayName("K-1: production order A soft-reserves 100 with 60 on hand; order B consumes its 20 (accepted,"
            + " flagged) and A still consumes the 40 left")
    void productionReservationsDoNotBlockEachOther() {
        fresh();
        okA(201, "POST", "/inventory/posting-rules/restore-defaults", null);
        String flour = product("KR2-FLOUR", Map.of("costPrice", 2));
        String bread = product("KR2-BREAD", Map.of("manufacturingRole", "finished", "salesPrice", 15));
        String cake = product("KR2-CAKE", Map.of("manufacturingRole", "finished", "salesPrice", 15));
        receive(flour, main, 60, 2, null);
        String a = confirmedOrder(bom(bread, flour, 100));
        String b = confirmedOrder(bom(cake, flour, 20));
        assertThat(reserved(flour, "production_order")).as("confirm reserves without checking stock")
                .isEqualByComparingTo("120");

        Res startB = api("POST", PO + b + "/start", Map.of());
        assertThat(startB.status()).as("order B is not refused by A's unchecked reservation: " + startB.raw().body())
                .isEqualTo(201);
        assertThat(onHand(flour, main)).isEqualByComparingTo("40");
        List<Map<String, Object>> flags = flags(flour);
        assertThat(flags).as("B's consumption over A's reservation is flagged").hasSize(1);
        assertThat((BigDecimal) flags.get(0).get("quantity")).isEqualByComparingTo("20");
        assertThat((String) flags.get(0).get("reason")).startsWith("Issued 20 of KR2-FLOUR")
                .contains("reserved for other documents");
        green();

        Res startA = api("POST", PO + a + "/start", Map.of("materials", List.of(Map.of("lineId", materialLine(a),
                "qtyConsumed", 40))));
        assertThat(startA.status()).as("A consumes what is on hand: " + startA.raw().body()).isEqualTo(201);
        assertThat(onHand(flour, main)).isEqualByComparingTo("0");
        assertThat(reserved(flour, "production_order")).isEqualByComparingTo("0");
        assertThat(flags(flour)).as("A's own reservation is its holder").hasSize(1);
        green();
    }

    @Test
    @DisplayName("K-1: a manual reservation beyond free stock is refused at creation; within it, it is made")
    void manualReservationBeyondFreeStockIsRefused() {
        fresh();
        String p = product("KR2-MAN", Map.of("costPrice", 5));
        receive(p, main, 5, 5, null);
        assertThat(manual(p, 3).status()).isEqualTo(201);
        Res beyond = manual(p, 3);
        assertThat(beyond.status()).as(beyond.raw().body()).isEqualTo(400);
        assertThat(msg(beyond)).isEqualTo("Insufficient unreserved stock for KR2-MAN: on hand 5, already reserved 3,"
                + " requested 3.");
        assertThat(reserved(p, "manual")).as("nothing of the refused reservation stays").isEqualByComparingTo("3");
        assertThat(manual(p, 2).status()).isEqualTo(201);
        assertThat(reserved(p, "manual")).isEqualByComparingTo("5");
        green();
    }

    @Test
    @DisplayName("K-1: a manual reservation within stock blocks a back-office issue")
    void manualReservationBlocksBackOffice() {
        fresh();
        String p = product("KR2-MBLK", Map.of("costPrice", 5));
        receive(p, main, 5, 5, null);
        assertThat(manual(p, 4).status()).isEqualTo(201);
        Res out = directOut(p, 2);
        assertThat(out.status()).as(out.raw().body()).isEqualTo(400);
        assertThat(msg(out)).isEqualTo("Insufficient unreserved stock for KR2-MBLK: on hand 5, reserved for other"
                + " documents 4, requested 2.");
        assertThat(directOut(p, 1).status()).isEqualTo(200);
        assertThat(onHand(p, main)).isEqualByComparingTo("4");
        assertThat(flags(p)).isEmpty();
        green();
    }

    @Test
    @DisplayName("K-1: a POS bill's reservation does not refuse a back-office issue; the issue is flagged, and the"
            + " bill still drains without flagging itself")
    void posBillReservationOnlyFlags() {
        fresh();
        till();
        String p = product("KR2-BILL", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 5, 5, null);
        String[] sale = billedSale(p, 5);
        assertThat(reserved(p, "invoice")).as("the bill reserves its units").isEqualByComparingTo("5");

        Res out = directOut(p, 2);
        assertThat(out.status()).as("not refused by the bill: " + out.raw().body()).isEqualTo(200);
        assertThat(onHand(p, main)).isEqualByComparingTo("3");
        List<Map<String, Object>> flags = flags(p);
        assertThat(flags).as("flagged").hasSize(1);
        assertThat((BigDecimal) flags.get(0).get("quantity")).isEqualByComparingTo("2");
        greenAwaitingDrain();

        receive(p, main, 2, 5, null);
        drain(sale[0], sale[1]);
        assertThat(onHand(p, main)).isEqualByComparingTo("0");
        assertThat(reserved(p, "invoice")).as("consumed by its drain").isEqualByComparingTo("0");
        assertThat(flags(p)).as("the drain holds its own bill").hasSize(1);
        green();
    }

    // ------------------------------------------------------------------ K-2

    @Test
    @DisplayName("K-2: a flag whose reservation was since released no longer masks a new over-reservation of the"
            + " same cell")
    void oldFlagDoesNotMaskNewOverReservation() {
        fresh();
        till();
        String p = product("KR2-MASK", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 5, 5, null);
        String order = okA(201, "POST", "/repair/orders", Map.of("itemType", "Phone", "brand", "Acme",
                "serialNumber", "SN-" + UUID.randomUUID().toString().substring(0, 8))).get("id").asString();
        Res part = call("POST", "/repair/orders/" + order + "/parts", Map.of("productId", p, "quantity", 5,
                "locationId", main), auditToken);
        assertThat(part.status()).as(part.raw().body()).isEqualTo(201);
        String[] sale = billedSale(p, 5);
        drain(sale[0], sale[1]);
        assertThat(onHand(p, main)).isEqualByComparingTo("0");
        assertThat(flags(p)).as("the sale over the repair part is flagged").hasSize(1);
        assertIntegrityGreen(true, "feature_risk", "reservations_overdrawn");
        assertGlTieOut();

        okA(200, "DELETE", "/repair/parts/" + part.body().get("id").asString(), null);
        assertThat(reserved(p, "repair_part")).isEqualByComparingTo("0");
        green();

        // a new over-reservation of the cell (as a transfer that ignores reservations would leave): 3 held, 0 on hand
        String rid = UUID.randomUUID().toString();
        asOrgRun(() -> jdbc.sql("INSERT INTO \"StockReservation\" (id, \"organizationId\", \"productId\","
                + " \"variantKey\", \"locationId\", quantity, status, \"sourceType\", \"sourceId\", \"updatedAt\")"
                + " VALUES (?, ?, ?, '', ?, 3, 'active', 'manual', ?, now())").params(rid, org, p, main,
                        "LATE-" + rid).update());
        JsonNode reservations = integrityCheck(integrityReport(), "reservations");
        assertThat(reservations.get("ok").asBoolean()).as("the old flag must not mask it: " + reservations).isFalse();
        assertThat(reservations.get("rows").get(0).get("kind").asString()).isEqualTo("over_reserved");

        asOrgRun(() -> jdbc.sql("UPDATE \"StockReservation\" SET status = 'released' WHERE id = ?").param(rid)
                .update());
        green();
    }

    // ------------------------------------------------------------------ K-3

    @Test
    @DisplayName("K-3: kitchen waste of a billed order holds its bill's reservation (no false flag)")
    void kitchenWasteHoldsItsBill() {
        fresh();
        till();
        String p = product("KR2-KW", Map.of("salesPrice", 100, "costPrice", 5));
        receive(p, main, 5, 5, null);
        String[] sale = billedSale(p, 5);
        assertThat(reserved(p, "invoice")).isEqualByComparingTo("5");
        String itemId = asOrg(() -> jdbc.sql("SELECT id FROM \"OrderItem\" WHERE \"orderId\" = ? AND"
                + " \"organizationId\" = ?").params(sale[0], org).query(String.class).single());
        // the retry path of a waste line that failed before the order was billed
        asOrgRun(() -> kitchenWaste.record(org, sale[0], List.of(new KitchenWaste.Line(itemId, BigDecimal.ONE,
                BigDecimal.ONE)), "Dropped", auditUserId));
        assertThat(onHand(p, main)).as("wasted").isEqualByComparingTo("4");
        assertThat(flags(p)).as("the waste does not flag its own bill's reservation").isEmpty();
        greenAwaitingDrain();

        receive(p, main, 1, 5, null);
        drain(sale[0], sale[1]);
        assertThat(onHand(p, main)).isEqualByComparingTo("0");
        assertThat(flags(p)).isEmpty();
        green();
    }

    // ------------------------------------------------------------------ N-3

    @Test
    @DisplayName("N-3: a repair part's variant must be the product's (404); a product with variants needs one unless"
            + " the location holds stock without one")
    void repairPartVariantIsChecked() {
        fresh();
        String p = product("KR2-VAR", Map.of("costPrice", 5));
        receive(p, main, 5, 5, null);
        String variant = UUID.randomUUID().toString();
        asOrgRun(() -> {
            jdbc.sql("UPDATE \"Product\" SET \"hasVariants\" = true WHERE id = ?").param(p).update();
            jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"combinationKey\","
                    + " \"updatedAt\") VALUES (?, ?, ?, ?, ?, now())").params(variant, org, p, "KR2 V", variant)
                    .update();
        });
        String fresh = product("KR2-VAR2", Map.of("costPrice", 5, "hasVariants", true));
        String order = okA(201, "POST", "/repair/orders", Map.of("itemType", "Phone", "brand", "Acme",
                "serialNumber", "SN-" + UUID.randomUUID().toString().substring(0, 8))).get("id").asString();

        Res foreign = call("POST", "/repair/orders/" + order + "/parts", Map.of("productId", p, "variantId",
                UUID.randomUUID().toString(), "quantity", 1, "locationId", main), auditToken);
        assertThat(foreign.status()).as(foreign.raw().body()).isEqualTo(404);
        assertThat(msg(foreign)).isEqualTo("Variant not found");

        Res none = call("POST", "/repair/orders/" + order + "/parts", Map.of("productId", fresh, "quantity", 1,
                "locationId", main), auditToken);
        assertThat(none.status()).as(none.raw().body()).isEqualTo(400);
        assertThat(msg(none)).isEqualTo("Choose a variant for KR2-VAR2");
        assertThat(okA(200, "GET", "/repair/parts?repairOrderId=" + order, null)).as("no part row left").isEmpty();

        Res legacy = call("POST", "/repair/orders/" + order + "/parts", Map.of("productId", p, "quantity", 2,
                "locationId", main), auditToken);
        assertThat(legacy.status()).as("stock held without a variant can be reserved: " + legacy.raw().body())
                .isEqualTo(201);
        JsonNode issued = okA(201, "POST", "/repair/parts/" + legacy.body().get("id").asString() + "/issue", Map.of());
        assertThat(issued.get("status").asString()).isEqualTo("issued");
        assertThat(onHand(p, main)).isEqualByComparingTo("3");
        green();
    }
}
