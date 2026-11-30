package com.inventoryerp.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.audit.InventoryAuditSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosInvoiceService;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * IIP stage J3 (docs/audits/2026-11-30-inventory-integration-audit.md): bottle counts drain and late-correct POS sale
 * postings (P1-C), strict negative stock on adjustments (C-4), lot-level adjustment lines (S6), a count's adjustment
 * cannot be reversed (S10), pending stock-out cancel (S8), count DTO limits (S12) and undated draft receipts dated at
 * post (N15). The offline stock-out under strict negative stock (N3) is in {@code NegativeStockPolicyIT}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IipCountsEngineIT extends InventoryAuditSupport {

    static final String LATE = "inventory_count_late_correction";

    @Autowired
    PosInvoiceService billing;

    String deviceToken;
    String deviceId;
    String sessionClient;
    int seq;

    @BeforeAll
    void till() {
        JsonNode d = okA(201, "POST", "/sync/devices/register", Map.of("name", "Bar tablet", "platform", "web"));
        deviceToken = d.get("deviceToken").asString();
        deviceId = d.get("id").asString();
        String register = okA(201, "POST", "/cash-registers", Map.of("code", "IIP-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "Bar till")).get("id").asString();
        sessionClient = "sess-" + UUID.randomUUID();
        JsonNode open = push(op("cash_session.open", Map.of("clientId", sessionClient, "cashRegisterId", register,
                "openingFloat", 0), Instant.now()));
        assertThat(open.get("status").asString()).as(open.toString()).isEqualTo("applied");
    }

    @AfterEach
    void permissive() {
        orgSetting("inventory.allowNegativeStock", "true");
        asOrgRun(() -> {
            jdbc.sql("UPDATE \"InventoryCountSession\" SET status = 'cancelled' WHERE \"organizationId\" = ?"
                    + " AND status = 'draft'").param(org).update();
            jdbc.sql("UPDATE \"BottleCountSession\" SET status = 'cancelled' WHERE \"organizationId\" = ?"
                    + " AND status = 'draft'").param(org).update();
        });
    }

    // ------------------------------------------------------------------ helpers

    Map<String, Object> op(String type, Map<String, Object> payload, Instant occurredAt) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("opId", "op-" + UUID.randomUUID());
        o.put("deviceSeq", ++seq);
        o.put("type", type);
        o.put("actorUserId", auditUserId);
        o.put("occurredAt", occurredAt.toString());
        o.put("payload", payload);
        return o;
    }

    JsonNode push(Map<String, Object> op) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(op)),
                Map.of("X-Device-Token", deviceToken));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    /** An offline sale of {@code qty} (ml) of {@code product} made at {@code at}; returns its pending stock job. */
    String sale(String product, int qty, Instant at) {
        JsonNode r = push(op("sale.checkout", Map.of("clientId", "sale-" + UUID.randomUUID(), "cashSessionId",
                sessionClient, "lines", List.of(Map.of("productId", product, "description", "Shot", "quantity", qty,
                        "unitPrice", 1)), "tenders", List.of(Map.of("method", "cash", "amount", qty))), at));
        assertThat(r.get("status").asString()).as(r.toString()).isIn("applied", "replayed");
        String invoiceId = r.get("mapping").get("invoiceId").asString();
        return asOrg(() -> jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND \"invoiceId\" = ?")
                .params(org, invoiceId).query(String.class).single());
    }

    void runJob(String job) {
        TenantContext.run(TenantStore.user(org, auditUserId), () -> billing.processStockPostingJob(job));
    }

    String jobStatus(String job) {
        return asOrg(() -> jdbc.sql("SELECT status FROM \"StockPostingJob\" WHERE id = ?").param(job)
                .query(String.class).single());
    }

    /** A 700 ml digital-weight bottle (500 g empty, 1 ml/g), 100 g tolerance so a one-shot variance is GOOD. */
    String bottle(String code) {
        return product(code, Map.of("salesPrice", 1, "costPrice", 0.05, "measurementMethod", "digital_weight",
                "containerVolumeMl", 700, "emptyBottleWeightG", 500, "fullBottleWeightG", 1200, "liquidWeightG", 700,
                "conversionFactorMlPerG", 1, "standardPourMl", 30, "varianceToleranceG", 100));
    }

    JsonNode startBottleCount() {
        return okA(201, "POST", "/beverage/counts/start", Map.of("locationId", main, "countType", "closing"));
    }

    /** Weigh the open bottle of {@code product} at {@code remainingMl}. */
    void weigh(JsonNode count, String product, int remainingMl) {
        String lineId = null;
        for (JsonNode l : count.get("lines")) {
            if (product.equals(l.get("productId").asString())) {
                lineId = l.get("id").asString();
            }
        }
        assertThat(lineId).as("bottle line of " + product).isNotNull();
        okA(200, "PATCH", "/beverage/counts/" + count.get("id").asString() + "/draft", Map.of("lines",
                List.of(Map.of("lineId", lineId, "readings", List.of(Map.of("measuredWeightG", 500 + remainingMl))))));
    }

    long corrections(String product) {
        return asOrg(() -> jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND"
                + " \"productId\" = ? AND \"referenceType\" = ?").params(org, product, LATE).query(Long.class).single());
    }

    static void pause() {
        try {
            Thread.sleep(30);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void assertBooksGreen() {
        assertThat(quantInvariantBreaks()).isEmpty();
        assertIntegrityGreen();
        assertGlTieOut();
    }

    // ------------------------------------------------------------------ P1-C

    @Test
    @DisplayName("P1-C: a shot sold before the bottle was weighed, still queued, is drained by the bottle count submit")
    void bottleCountDrainsQueuedShot() {
        String p = bottle("IIP-WHISKY-Q");
        receive(p, 700, 0.05);
        JsonNode count = startBottleCount();
        pause();
        String job = sale(p, 30, Instant.now()); // poured before the weighing; its stock job is still queued
        pause();
        weigh(count, p, 670);
        JsonNode submitted = okA(201, "POST", "/beverage/counts/" + count.get("id").asString() + "/submit", Map.of());
        assertThat(submitted.get("status").asString()).isEqualTo("submitted");
        assertThat(jobStatus(job)).as("drained by the submit").isEqualTo("done");
        runJob(job); // the worker coming later finds nothing to do
        assertThat(onHand(p, main)).as("670 ml in the bottle, 670 ml in the book").isEqualByComparingTo("670");
        assertBooksGreen();
    }

    @Test
    @DisplayName("P1-C: a shot sold before the weighing but synced after the bottle count gets one late correction")
    void bottleCountLateShotCorrected() {
        String p = bottle("IIP-WHISKY-L");
        receive(p, 700, 0.05);
        Instant soldAt = Instant.now();
        pause();
        JsonNode count = startBottleCount();
        pause();
        weigh(count, p, 670);
        okA(201, "POST", "/beverage/counts/" + count.get("id").asString() + "/submit", Map.of());
        assertThat(onHand(p, main)).isEqualByComparingTo("670");
        String job = sale(p, 30, soldAt); // the offline till syncs the shot after the count
        runJob(job);
        runJob(job);
        assertThat(jobStatus(job)).isEqualTo("done");
        assertThat(onHand(p, main)).as("shot −30, correction +30: the weighed 670 stands").isEqualByComparingTo("670");
        assertThat(corrections(p)).as("exactly one correction").isEqualTo(1);
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ C-4

    @Test
    @DisplayName("C-4: strict negative stock refuses an adjustment below zero; a count's posting is not refused")
    void strictAdjustmentBelowZero() {
        String p = product("IIP-C4", Map.of("costPrice", 4));
        receive(p, 2, 4);
        orgSetting("inventory.allowNegativeStock", "false");
        StockMove down = StockMove.of(p, main, null).source("stock_adjust", "c4-" + UUID.randomUUID());
        down.deltaQuantity = new BigDecimal("-5");
        assertThatThrownBy(() -> asOrg(() -> stock.adjust(down))).isInstanceOf(ApiException.class)
                .hasMessage("Insufficient stock for IIP-C4: on hand 2, requested 5.");
        assertThat(onHand(p, main)).isEqualByComparingTo("2");
        // A count records what is physically there (D1): it sets the quantity even when the book goes below zero.
        StockMove count = StockMove.of(p, main, null).source("stock_adjustment", "c4-count-" + UUID.randomUUID());
        count.deltaQuantity = new BigDecimal("-5");
        count.countPosting = true;
        asOrg(() -> stock.adjust(count));
        assertThat(onHand(p, main)).isEqualByComparingTo("-3");
        orgSetting("inventory.allowNegativeStock", "true");
        StockMove permissive = StockMove.of(p, main, null).source("stock_adjust", "c4-p-" + UUID.randomUUID());
        permissive.deltaQuantity = new BigDecimal("-1");
        asOrg(() -> stock.adjust(permissive));
        assertThat(onHand(p, main)).isEqualByComparingTo("-4");
        receive(p, 4, 4);
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ S6

    BigDecimal lot(String product, String number) {
        return asOrg(() -> jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"InventoryBatch\" WHERE \"organizationId\""
                + " = ? AND \"productId\" = ? AND \"locationId\" = ? AND \"batchNumber\" = ?").params(org, product, main,
                number).query(BigDecimal.class).single());
    }

    @Test
    @DisplayName("S6: an adjustment line naming a lot is counted against that lot and moves only that lot")
    void lotAdjustmentLine() {
        String p = product("IIP-S6", Map.of("batchTracking", true, "costPrice", 6));
        receive(p, main, 5, 6, m -> m.batch("S6-A"));
        receive(p, main, 3, 6, m -> m.batch("S6-B"));
        JsonNode adj = okA(200, "POST", "/inventory/adjustments", Map.of("locationId", main, "reason", "cycle_count",
                "responsibleById", auditUserId, "approvedById", auditUserId, "items", List.of(Map.of("productId", p,
                        "batchNumber", "S6-A", "qtyActual", 4))));
        assertThat(num(adj.get("items").get(0).get("qtySystem"))).as("the lot's quantity").isEqualByComparingTo("5");
        okA(200, "POST", "/inventory/adjustments/" + adj.get("id").asString() + "/approve", Map.of());
        assertThat(lot(p, "S6-A")).isEqualByComparingTo("4");
        assertThat(lot(p, "S6-B")).isEqualByComparingTo("3");
        assertThat(onHand(p, main)).isEqualByComparingTo("7");
        assertBooksGreen();
    }

    @Test
    @DisplayName("IIP R1 P3-4: a lot adjustment drafted before S6 (system quantity = the whole quant) is refused at"
            + " approval, even forced: it must be drafted again")
    void preUpgradeLotAdjustmentRefused() {
        String p = product("IIP-S6OLD", Map.of("batchTracking", true, "costPrice", 6));
        receive(p, main, 5, 6, m -> m.batch("S6O-A"));
        receive(p, main, 3, 6, m -> m.batch("S6O-B"));
        String id = UUID.randomUUID().toString();
        String code = "ADJ-OLD-" + id.substring(0, 6);
        // the row as the pre-S6 code wrote it: qtySystem = the whole quant (8), the count of lot S6O-A = 4
        asOrgRun(() -> {
            jdbc.sql("INSERT INTO \"StockAdjustment\" (id, \"organizationId\", \"adjCode\", \"locationId\", reason,"
                    + " status, \"performedById\", \"responsibleById\", \"approvedById\", \"createdBy\", \"createdAt\","
                    + " \"updatedAt\") VALUES (?, ?, ?, ?, 'cycle_count', 'pending', ?, ?, ?, ?, now(), now())")
                    .params(id, org, code, main, auditUserId, auditUserId, auditUserId, auditUserId).update();
            jdbc.sql("INSERT INTO \"StockAdjustmentItem\" (id, \"organizationId\", \"adjId\", \"productId\","
                    + " \"productName\", \"qtySystem\", \"qtyActual\", \"qtyDiff\", \"batchNumber\") VALUES (?, ?, ?,"
                    + " ?, 'IIP-S6OLD', 8, 4, -4, 'S6O-A')").params(UUID.randomUUID().toString(), org, id, p).update();
        });
        Res refused = api("POST", "/inventory/adjustments/" + id + "/approve", Map.of("force", true, "forceReason",
                "approve anyway"));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.body().get("message").asString()).isEqualTo("Adjustment " + code + " was drafted before"
                + " lot lines were counted per lot; cancel it and draft it again");
        assertThat(lot(p, "S6O-A")).isEqualByComparingTo("5");
        assertThat(onHand(p, main)).isEqualByComparingTo("8");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ S10

    @Test
    @DisplayName("S10: the adjustment a submitted count posted cannot be reversed while the count stays submitted")
    void countAdjustmentNotReversible() {
        String p = product("IIP-S10", Map.of("costPrice", 3));
        receive(p, 5, 3);
        JsonNode session = okA(201, "POST", "/inventory/counts/start", Map.of("locationId", main, "countType", "cycle",
                "scopeProductIds", List.of(p)));
        String lineId = null;
        for (JsonNode l : session.get("lines")) {
            if (p.equals(l.get("productId").asString())) {
                lineId = l.get("id").asString();
            }
        }
        String id = session.get("id").asString();
        okA(200, "PATCH", "/inventory/counts/" + id + "/draft", Map.of("lines", List.of(Map.of("lineId", lineId,
                "countedQty", 4, "reason", "broken"))));
        okA(200, "POST", "/inventory/counts/" + id + "/submit", Map.of());
        assertThat(onHand(p, main)).isEqualByComparingTo("4");
        Map<String, Object> adj = asOrg(() -> jdbc.sql("SELECT a.id, a.\"adjCode\", s.\"countCode\" FROM"
                + " \"InventoryCountSession\" s JOIN \"StockAdjustment\" a ON a.id = s.\"adjustmentId\" WHERE s.id = ?")
                .param(id).query().singleRow());
        Res refused = api("POST", "/inventory/adjustments/" + adj.get("id") + "/reverse", Map.of("reason", "undo"));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.body().get("message").asString()).isEqualTo("Adjustment " + adj.get("adjCode")
                + " was posted by count " + adj.get("countCode") + ", which is submitted; it cannot be reversed. Count"
                + " the stock again to correct it");
        assertThat(onHand(p, main)).isEqualByComparingTo("4");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ S8

    @Test
    @DisplayName("S8: a pending stock-out can be cancelled; a cancelled one cannot be approved or cancelled again")
    void cancelPendingStockOut() {
        String p = product("IIP-S8", Map.of("costPrice", 2));
        receive(p, 4, 2);
        JsonNode so = okA(200, "POST", "/inventory/stock-outs", Map.of("locationId", main, "responsibleById",
                auditUserId, "approvedById", auditUserId, "category", "sample", "items", List.of(Map.of("productId", p,
                        "qty", 3))));
        String id = so.get("id").asString();
        JsonNode cancelled = okA(200, "POST", "/inventory/stock-outs/" + id + "/cancel", null);
        assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");
        assertThat(cancelled.get("items")).hasSize(1);
        Res approve = api("POST", "/inventory/stock-outs/" + id + "/approve", null);
        assertThat(approve.status()).isEqualTo(400);
        assertThat(approve.body().get("message").asString()).isEqualTo("Cannot approve a cancelled document");
        Res again = api("POST", "/inventory/stock-outs/" + id + "/cancel", null);
        assertThat(again.status()).isEqualTo(400);
        assertThat(onHand(p, main)).isEqualByComparingTo("4");
        assertBooksGreen();
    }

    // ------------------------------------------------------------------ S12

    @Test
    @DisplayName("S12: count requests have size limits")
    void countRequestLimits() {
        Res notes = api("POST", "/inventory/counts/start", Map.of("locationId", main, "countType", "cycle", "notes",
                "x".repeat(2001)));
        assertThat(notes.status()).as(notes.raw().body()).isEqualTo(400);
        assertThat(notes.raw().body()).contains("must be shorter than or equal to 2000 characters");
        Res reason = api("PATCH", "/inventory/counts/any/draft", Map.of("lines", List.of(Map.of("lineId", "l",
                "reason", "y".repeat(1001)))));
        assertThat(reason.status()).as(reason.raw().body()).isEqualTo(400);
        assertThat(reason.raw().body()).contains("must be shorter than or equal to 1000 characters");
    }

    // ------------------------------------------------------------------ N15 / M-17

    @Test
    @DisplayName("N15: a draft receipt without a date, created weeks ago, is received when posted (no backdate refusal)")
    void undatedDraftReceiptDatedAtPost() {
        String p = product("IIP-N15", Map.of("costPrice", 10));
        String supplier = insert("Partner", Map.of("organizationId", org, "code", "N15-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", "N15 Supplier", "isSupplier", true, "updatedAt", now()));
        String undated = okA(201, "POST", "/procurement/goods-receipts", Map.of("warehouseId", main, "partnerId",
                supplier, "lines",
                List.of(Map.of("productId", p, "description", "Cement", "quantity", 2, "unitCost", 10))))
                .get("id").asString();
        Instant explicitAt = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String dated = okA(201, "POST", "/procurement/goods-receipts", Map.of("warehouseId", main, "partnerId",
                supplier, "receivedAt",
                explicitAt.toString(), "lines", List.of(Map.of("productId", p, "description", "Cement", "quantity", 1,
                        "unitCost", 10)))).get("id").asString();
        // The undated draft was keyed in 30 days ago (past inventory.maxBackdateDays = 7).
        asOrgRun(() -> jdbc.sql("UPDATE \"GoodsReceiptNote\" SET \"createdAt\" = \"createdAt\" - interval '30 days',"
                + " \"receivedAt\" = \"receivedAt\" - interval '30 days' WHERE id = ?").param(undated).update());
        Instant before = Instant.now().minusSeconds(1);
        postReceipt(undated);
        postReceipt(dated);
        Instant undatedAt = asOrg(() -> jdbc.sql("SELECT \"receivedAt\" FROM \"GoodsReceiptNote\" WHERE id = ?")
                .param(undated).query(java.sql.Timestamp.class).single()).toLocalDateTime()
                .toInstant(java.time.ZoneOffset.UTC);
        Instant datedAt = asOrg(() -> jdbc.sql("SELECT \"receivedAt\" FROM \"GoodsReceiptNote\" WHERE id = ?")
                .param(dated).query(java.sql.Timestamp.class).single()).toLocalDateTime()
                .toInstant(java.time.ZoneOffset.UTC);
        assertThat(undatedAt).as("dated at the post").isAfter(before);
        assertThat(datedAt).as("an explicit receipt date is kept").isEqualTo(explicitAt);
        assertThat(onHand(p, main)).isEqualByComparingTo("3");
        assertBooksGreen();
    }

    /** PATCH {@code /procurement/goods-receipts/{id}/post} (a money route: Idempotency-Key required). */
    void postReceipt(String id) {
        Res r = call("PATCH", "/procurement/goods-receipts/" + id + "/post", null, Map.of("Authorization", "Bearer "
                + auditToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
    }
}
