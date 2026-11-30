package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.common.FaultPoints;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.pos.application.PosStockPostingService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Release-checklist gap "offline partial-save recovery" (docs/runbooks/pos-restaurant-pilot.md, docs/spec/pos.md W5
 * point 3), end to end through {@code POST /sync/push}: an offline {@code sale.checkout} (a SERVICE_TRANSACTIONS op:
 * order, invoice, payment in separate commits) fails after its invoice committed, before its payment. The test-only
 * {@link FaultPoints} hook makes that happen; it is armed for this test's opId only.
 *
 * <p>ADR-S083 C1: the op is reported as {@code PARTIAL_COMMIT}, the ledger row stays {@code committed} and the op is
 * never run again automatically: a re-push (with the fault still armed, then disarmed) answers
 * {@code OPERATION_INCOMPLETE} and writes nothing. The supervisor recovers it: the dead letter cannot be retried or
 * "recovered" (that path is for revoked devices), so the supervisor investigates, collects the payment against the
 * sale's existing invoice once ({@code POST /pos/invoices/{id}/payments}, idempotent) and resolves the dead letter.
 * The recovered sale then has exactly the footprint of an uninterrupted offline sale of the same cart (one order, one
 * invoice, one payment, the same journal entries, one stock posting), and the post-restore reconciliation no longer
 * reports its ledger row.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncPartialCommitIT extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    PosStockPostingService postings;

    String token;
    String deviceId;
    String adminId;
    String productId;
    String registerId;
    String sessionId;
    String warehouseId;
    int seq;

    @BeforeAll
    void fixtures() {
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Partial-save till", "platform",
                "web"));
        token = device.get("deviceToken").asString();
        deviceId = device.get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        warehouseId = pinPosWarehouse();
        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "PC-" + suffix, "name", "Partial-save beans " + suffix,
                "productType", "stockable", "trackInventory", true, "costingMethod", "AVCO", "costPrice", 0,
                "salesPrice", 100)).get("id").asString();
        TenantContext.run(TenantStore.organization(demoOrg), () -> stock.receive(StockMove.of(productId, warehouseId,
                BigDecimal.valueOf(100)).unitCost(BigDecimal.TEN)));
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "PCR-" + suffix, "name", "Partial-save till "
                + suffix)).get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterEach
    void disarm() {
        FaultPoints.disarmAll();
    }

    /** Open dead letters block every later shift close in the shared DEMO org: discard ours. */
    @AfterAll
    void cleanup() {
        jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'discarded' WHERE \"deviceId\" = ? AND status IN ('open',"
                + " 'investigating')").param(deviceId).update();
        forceCloseSessions(List.of(registerId));
    }

    Map<String, Object> saleOp(String opId) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("opId", opId);
        o.put("deviceSeq", ++seq);
        o.put("type", "sale.checkout");
        o.put("actorUserId", adminId);
        o.put("occurredAt", Instant.now().toString());
        o.put("payload", Map.of("clientId", opId, "provisionalNumber", "OFF-PC-" + seq, "cashSessionId", sessionId,
                "lines", List.of(Map.of("productId", productId, "description", "Beans", "quantity", 2, "unitPrice",
                        100)), "tenders", List.of(Map.of("method", "cash", "amount", 200)), "amountTendered", 200));
        return o;
    }

    JsonNode push(Map<String, Object> op) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(op)),
                Map.of("X-Device-Token", token));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    String orderOf(String opId) {
        return jdbc.sql("SELECT id FROM \"Order\" WHERE \"organizationId\" = ? AND \"clientOperationKey\" = ?")
                .params(demoOrg, opId).query(String.class).single();
    }

    String ledgerState(String opId) {
        return jdbc.sql("SELECT state FROM \"SyncAppliedOp\" WHERE \"organizationId\" = ? AND \"opId\" = ?")
                .params(demoOrg, opId).query(String.class).optional().orElse(null);
    }

    Map<String, Object> deadLetter(String opId) {
        return jdbc.sql("SELECT id, status, \"failureCode\", retryable FROM \"SyncOpDeadLetter\" WHERE"
                + " \"organizationId\" = ? AND \"opId\" = ?").params(demoOrg, opId).query().singleRow();
    }

    /** Posts the sale's queued stock (the shift-close drain does the same). */
    void drainStock() {
        TenantContext.run(TenantStore.organization(demoOrg), () -> postings.drainSession(sessionId));
    }

    /**
     * What one sale left in the books, keyed so two sales of the same cart compare equal: orders, invoices, payments,
     * the source types of its posted journal entries, unbalanced entries, stock postings and the stock moved.
     */
    Map<String, Object> footprint(String opId) {
        String orderId = orderOf(opId);
        List<String> invoices = jdbc.sql("SELECT id FROM \"Invoice\" WHERE \"organizationId\" = ? AND \"orderId\" = ?")
                .params(demoOrg, orderId).query(String.class).list();
        assertThat(invoices).as("invoices of " + opId).hasSize(1);
        String invoiceId = invoices.getFirst();
        List<String> payments = jdbc.sql("SELECT DISTINCT a.\"paymentId\" FROM \"PaymentAllocation\" a WHERE"
                + " a.\"invoiceId\" = ?").param(invoiceId).query(String.class).list();
        List<String> sources = new ArrayList<>(List.of(orderId, invoiceId));
        sources.addAll(payments);
        String in = String.join(", ", sources.stream().map(s -> "?").toList());
        List<Object> params = new ArrayList<>(List.of(demoOrg));
        params.addAll(sources);
        List<String> journals = jdbc.sql("SELECT e.\"sourceType\" FROM \"JournalEntry\" e"
                + " WHERE e.\"organizationId\" = ?"
                + " AND e.\"sourceId\" IN (" + in + ") AND e.status::text <> 'draft' ORDER BY 1").params(params)
                .query(String.class).list();
        long unbalanced = jdbc.sql("SELECT count(*) FROM (SELECT e.id FROM \"JournalEntry\" e JOIN \"JournalLine\" l"
                + " ON l.\"journalEntryId\" = e.id WHERE e.\"organizationId\" = ? AND e.\"sourceId\" IN (" + in + ")"
                + " GROUP BY e.id HAVING abs(sum(l.debit) - sum(l.credit)) > 0.005) x").params(params)
                .query(Long.class).single();
        Map<String, Object> invoice = jdbc.sql("SELECT \"totalAmount\", \"amountPaid\", \"amountResidual\","
                + " \"paymentStatus\"::text AS \"paymentStatus\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query().singleRow();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orders", count("SELECT count(*) FROM \"Order\" WHERE \"organizationId\" = ? AND"
                + " \"clientOperationKey\" = ?", demoOrg, opId));
        out.put("invoices", invoices.size());
        out.put("payments", payments.size());
        out.put("paymentTotal", jdbc.sql("SELECT coalesce(sum(amount), 0) FROM \"Payment\" WHERE id IN (SELECT"
                + " a.\"paymentId\" FROM \"PaymentAllocation\" a WHERE a.\"invoiceId\" = ?)").param(invoiceId)
                .query(BigDecimal.class).single().stripTrailingZeros().toPlainString());
        out.put("totalAmount", ((BigDecimal) invoice.get("totalAmount")).stripTrailingZeros().toPlainString());
        out.put("amountResidual", ((BigDecimal) invoice.get("amountResidual")).stripTrailingZeros().toPlainString());
        out.put("paymentStatus", invoice.get("paymentStatus"));
        out.put("journals", journals);
        out.put("unbalancedJournals", unbalanced);
        out.put("stockJobs", count("SELECT count(*) FROM \"StockPostingJob\" WHERE \"organizationId\" = ? AND"
                + " \"orderId\" = ?", demoOrg, orderId));
        out.put("stockMoved", jdbc.sql("SELECT coalesce(sum(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE"
                + " \"organizationId\" = ? AND \"productId\" = ? AND \"referenceId\" IN (?, ?)")
                .params(demoOrg, productId, orderId, invoiceId).query(BigDecimal.class).single().stripTrailingZeros()
                .toPlainString());
        return out;
    }

    BigDecimal onHand() {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM \"StockItem\" WHERE \"organizationId\" = ? AND"
                + " \"productId\" = ?").params(demoOrg, productId).query(BigDecimal.class).single();
    }

    static List<String> column(JsonNode check, String field) {
        List<String> out = new ArrayList<>();
        check.get("rows").forEach(r -> out.add(r.get(field).asString()));
        return out;
    }

    List<String> committedOpsReported() {
        JsonNode report = ok(201, "POST", "/sync/reconciliation/run", Map.of());
        for (JsonNode c : report.get("checks")) {
            if ("committedOps".equals(c.get("key").asString())) {
                return column(c, "opId");
            }
        }
        throw new AssertionError("no committedOps check in " + report);
    }

    @Test
    @DisplayName("a sale.checkout that fails after its invoice committed is PARTIAL_COMMIT, never re-run, and a"
            + " supervisor completes it exactly once")
    void partialCommitRecovery() {
        // Control: the same cart, uninterrupted.
        String controlOp = "pc-control-" + UUID.randomUUID();
        JsonNode control = push(saleOp(controlOp));
        assertThat(control.get("status").asString()).as(control.toString()).isEqualTo("applied");
        assertThat(ledgerState(controlOp)).isEqualTo("applied");
        drainStock();
        Map<String, Object> expected = footprint(controlOp);
        assertThat(expected.get("payments")).isEqualTo(1);
        assertThat(expected.get("paymentStatus")).isEqualTo("paid");
        assertThat(expected.get("stockMoved")).isEqualTo("-2");
        assertThat((List<?>) expected.get("journals")).isNotEmpty();
        assertThat(expected.get("unbalancedJournals")).isEqualTo(0L);
        BigDecimal stockBefore = onHand();

        // 1. The fault fires after the invoice committed, before the payment.
        String opId = "pc-" + UUID.randomUUID();
        Map<String, Object> op = saleOp(opId);
        FaultPoints.arm(FaultPoints.Point.POS_CHECKOUT_AFTER_INVOICE, opId);
        JsonNode partial = push(op);
        assertThat(partial.get("status").asString()).as(partial.toString()).isEqualTo("failed");
        assertThat(partial.get("code").asString()).isEqualTo("PARTIAL_COMMIT");
        assertThat(partial.get("retryable").asBoolean()).as("never re-sent automatically").isFalse();
        assertThat(partial.get("httpStatus").asInt()).isEqualTo(500);
        assertThat(ledgerState(opId)).as("anchored on the first business commit").isEqualTo("committed");
        Map<String, Object> letter = deadLetter(opId);
        assertThat(letter.get("status")).isEqualTo("open");
        assertThat(letter.get("failureCode")).isEqualTo("PARTIAL_COMMIT");
        assertThat(letter.get("retryable")).isEqualTo(false);
        String orderId = orderOf(opId);
        String invoiceId = jdbc.sql("SELECT id FROM \"Invoice\" WHERE \"organizationId\" = ? AND \"orderId\" = ?")
                .params(demoOrg, orderId).query(String.class).single();
        Map<String, Object> saved = footprint(opId);
        assertThat(saved.get("invoices")).isEqualTo(1);
        assertThat(saved.get("payments")).as("the payment step never ran").isEqualTo(0);
        assertThat(saved.get("paymentStatus")).isEqualTo("not_paid");
        assertThat(saved.get("amountResidual")).isEqualTo("200");
        assertThat(saved.get("stockJobs")).as("the invoice queued its stock posting once").isEqualTo(1L);

        // 2. A re-push while the fault is still armed never runs the op again: no second order or invoice.
        JsonNode stillFailing = push(op);
        assertThat(stillFailing.get("status").asString()).as(stillFailing.toString()).isEqualTo("failed");
        assertThat(stillFailing.get("code").asString()).isEqualTo("OPERATION_INCOMPLETE");
        assertThat(footprint(opId)).isEqualTo(saved);

        // 3. Disarmed, a re-push of the same opId still does not run it again (ADR-S083: never automatically).
        FaultPoints.disarmAll();
        JsonNode replay = push(op);
        assertThat(replay.get("code").asString()).as(replay.toString()).isEqualTo("OPERATION_INCOMPLETE");
        assertThat(footprint(opId)).isEqualTo(saved);
        assertThat(ledgerState(opId)).isEqualTo("committed");
        assertThat(count("SELECT count(*) FROM \"SyncOpDeadLetter\" WHERE \"organizationId\" = ? AND \"opId\" = ?",
                demoOrg, opId)).isEqualTo(1);

        // 4. Supervisor: the dead letter is listed; retry and revocation recovery refuse it (it would run nothing).
        String letterId = (String) letter.get("id");
        JsonNode open = ok(200, "GET", "/sync/dead-letters", null);
        assertThat(open.toString()).contains(opId);
        Res retry = as("POST", "/sync/dead-letters/" + letterId + "/retry", Map.of("note", "Try again"));
        assertThat(retry.status()).as(retry.raw().body()).isEqualTo(400);
        Res recover = as("POST", "/sync/dead-letters/" + letterId + "/recover", Map.of("note", "Recover"));
        assertThat(recover.status()).as(recover.raw().body()).isEqualTo(400);
        assertThat(footprint(opId)).isEqualTo(saved);
        ok(201, "POST", "/sync/dead-letters/" + letterId + "/investigate", Map.of("note", "Sale saved without its"
                + " payment; collecting it against the invoice"));
        // The post-restore reconciliation lists the committed-but-incomplete op while it is unresolved.
        jdbc.sql("UPDATE \"SyncAppliedOp\" SET \"committedAt\" = now() - interval '10 minutes' WHERE"
                + " \"organizationId\" = ? AND \"opId\" = ?").params(demoOrg, opId).update();
        assertThat(committedOpsReported()).contains(opId);

        // 5. The supervisor collects the payment against the existing invoice, once (a replayed key pays nothing).
        String key = "pc-pay-" + UUID.randomUUID();
        Map<String, Object> pay = Map.of("tenders", List.of(Map.of("method", "cash", "amount", 200)),
                "amountTendered", 200, "cashSessionId", sessionId);
        Map<String, String> headers = new HashMap<>(Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                key));
        Res paid = call("POST", "/pos/invoices/" + invoiceId + "/payments", pay, headers);
        assertThat(paid.status()).as(paid.raw().body()).isBetween(200, 201);
        Res paidAgain = call("POST", "/pos/invoices/" + invoiceId + "/payments", pay, headers);
        assertThat(paidAgain.status()).as(paidAgain.raw().body()).isBetween(200, 201);
        assertThat(paidAgain.body().get("paymentIds")).isEqualTo(paid.body().get("paymentIds"));
        ok(201, "POST", "/sync/dead-letters/" + letterId + "/resolve", Map.of("status", "resolved", "note",
                "Payment collected against " + invoiceId + " (key " + key + ")"));

        // 6. The recovered sale is exactly an uninterrupted sale of the same cart.
        drainStock();
        assertThat(footprint(opId)).isEqualTo(expected);
        assertThat(onHand()).isEqualByComparingTo(stockBefore.subtract(BigDecimal.valueOf(2)));

        // 7. The device still re-pushes it: nothing runs, the resolved dead letter stays resolved.
        JsonNode late = push(op);
        assertThat(late.get("code").asString()).as(late.toString()).isEqualTo("OPERATION_INCOMPLETE");
        assertThat(footprint(opId)).isEqualTo(expected);
        assertThat(deadLetter(opId).get("status")).isEqualTo("resolved");
        assertThat(ledgerState(opId)).isEqualTo("committed");

        // 8. Once the supervisor resolved it, the reconciliation no longer reports the op.
        assertThat(committedOpsReported()).doesNotContain(opId);
    }

    @Test
    @DisplayName("the fault point only fires for the opId it was armed for")
    void armedForOneOpOnly() {
        FaultPoints.arm(FaultPoints.Point.POS_CHECKOUT_AFTER_INVOICE, "pc-other-" + UUID.randomUUID());
        String opId = "pc-unarmed-" + UUID.randomUUID();
        JsonNode r = push(saleOp(opId));
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        assertThat(ledgerState(opId)).isEqualTo("applied");
    }
}
