package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S083 O7 end to end: this suite's server is HQ; a second application context on its own database runs as a
 * branch node ({@code erp.sync.mode=branch}) relaying to it. A till syncs to the branch only. Covers: master data
 * mirrored to the till, inline pass-through while HQ answers, store-and-forward while HQ is unreachable, a money op
 * HQ rejects blocking the shift close at the branch until resolved at HQ, a branch restored from an older backup
 * (HQ's relay watermark, no sequence reuse, no duplicate posting), a till revoked at HQ, and the boundaries.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SyncBranchRelayIT extends SyncBranchNodeSupport {

    @Override
    String branchDatabase() {
        return "erp_branch_it";
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @Order(1)
    @DisplayName("the till pulls HQ master data from the branch (no token rotation) and HQ answers its push inline")
    void mirrorAndPassThrough() {
        Res pull = branch("GET", "/sync/pull", null);
        assertThat(pull.status()).as(pull.raw().body()).isEqualTo(200);
        List<String> products = new ArrayList<>();
        pull.body().get("data").get("products").forEach(p -> products.add(p.get("id").asString()));
        assertThat(products).contains(product);
        assertThat(pull.body().has("deviceToken")).as("tokens are HQ's; the branch never rotates them").isFalse();
        assertThat(pull.body().get("serverId").asString()).isEqualTo("branch-it");
        assertThat(pull.body().get("relay").get("mode").asString()).isEqualTo("branch");
        assertThat(pull.body().get("currency").isObject()).as("HQ's currency, mirrored").isTrue();
        assertThat(pull.body().get("data").get("messages").size()).isZero();
        // #112 review: a till behind a branch server also gets its HQ-issued receipt prefix.
        String issued = jdbc.sql("SELECT prefix FROM \"PosDevice\" WHERE id = ?").param(tillId).query(String.class)
                .single();
        assertThat(pull.body().path("devicePrefix").asString("")).as("devicePrefix via the branch").isEqualTo(issued);

        session = UUID.randomUUID().toString();
        sale1Op = UUID.randomUUID().toString();
        sale1 = sale(sale1Op, null, 1);
        JsonNode results = pushToBranch(List.of(
                op(session, "cash_session.open", Map.of("clientId", session, "cashRegisterId", register, "openingFloat", 0)),
                op(sale1Op, "sale.checkout", sale1)));
        assertThat(results.get(0).get("status").asString()).as(results.toString()).isEqualTo("applied");
        assertThat(results.get(1).get("status").asString()).as(results.toString()).isEqualTo("applied");
        String invoice = results.get(1).get("mapping").get("invoiceId").asString();
        assertThat(results.get(1).get("relayState").asString()).isEqualTo("hq_posted");
        assertThat(jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(invoice)
                .query(java.math.BigDecimal.class).single()).isEqualByComparingTo("60");
        assertThat(outboxState(sale1Op)).isEqualTo("hq_posted");
        assertThat(jdbc.sql("SELECT \"originChain\"::text FROM \"SyncAppliedOp\" WHERE \"opId\" = ?").param(sale1Op)
                .query(String.class).single()).contains("device:" + tillId, "server:branch-it",
                        "device:" + branchDeviceId);
    }

    @Test
    @Order(2)
    @DisplayName("HQ unreachable: the branch holds the ops (accepted_local), reports them pending, relays on reconnect")
    void storeAndForward() {
        branchCfg.retargetHq("http://127.0.0.1:9/api/v1");
        try {
            offline();
        } finally {
            branchCfg.retargetHq("http://localhost:" + port + "/api/v1");
        }
        relay.cycle();
        assertThat(status().get("pendingHqPosting").asLong()).isZero();
        assertThat(outboxState(sale2Op)).isEqualTo("hq_posted");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ?").param(custOp).query(Long.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"cashSessionId\" = (SELECT id FROM \"CashSession\""
                + " WHERE \"cashRegisterId\" = ? AND status = 'open')").param(register).query(Long.class).single())
                .isEqualTo(2);
        assertThat(branch("GET", "/sync/branch/shift-report?cashSessionId=" + session, null).body().get("note")
                .asString()).isEqualTo("All operations posted at HQ");
    }

    String custOp;
    String sale2Op;

    void offline() {
        String cust = UUID.randomUUID().toString();
        String sale2 = UUID.randomUUID().toString();
        String move = UUID.randomUUID().toString();
        JsonNode results = pushToBranch(List.of(
                op(cust, "customer.upsert", Map.of("clientId", cust, "id", cust, "name", "Branch customer " + cust
                        .substring(0, 6), "phone", "+255700000002")),
                op(sale2, "sale.checkout", sale(sale2, cust, 2)),
                op(move, "cash_session.movement", Map.of("sessionId", session, "movementType", "pay_in", "amount", 10,
                        "reason", "Branch top-up", "counterpartAccountId", jdbc.sql("SELECT id FROM \"Account\" WHERE"
                                + " \"organizationId\" = ? AND code = '3100'").param(demoOrg).query(String.class).single()))));
        for (JsonNode r : results) {
            assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
            assertThat(r.get("relayState").asString()).isIn("accepted_local", "pending_hq");
            assertThat(r.has("mapping")).isFalse();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ?").param(cust).query(Long.class).single())
                .as("nothing reached HQ yet").isZero();
        JsonNode st = status();
        assertThat(st.get("pendingHqPosting").asLong()).isEqualTo(3);
        assertThat(st.get("lastError").isNull()).isFalse();
        JsonNode report = branch("GET", "/sync/branch/shift-report?cashSessionId=" + session, null).body();
        assertThat(report.get("expectedCash").asString()).isEqualTo("190");
        // The customer op belongs to no shift: the shift's own two are pending.
        assertThat(report.get("note").asString()).isEqualTo("Includes 2 operation(s) pending HQ posting");
        custOp = cust;
        sale2Op = sale2;
    }

    @Test
    @Order(3)
    @DisplayName("a money op HQ rejects blocks the shift close at the branch until it is resolved at HQ")
    void rejectedMoneyBlocksClose() {
        String bad = UUID.randomUUID().toString();
        JsonNode r = pushToBranch(List.of(op(bad, "cash_session.movement", Map.of("sessionId", session, "movementType",
                "pay_out", "amount", 5, "reason", "No account")))).get(0);
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("failed");
        assertThat(r.get("retryable").asBoolean()).isFalse();
        assertThat(outboxState(bad)).isEqualTo("hq_rejected");

        Map<String, Object> closePayload = withUncountedTenders(Map.of("sessionId", session, "closingCounted", 190));
        JsonNode refused = pushToBranch(List.of(op(UUID.randomUUID().toString(), "cash_session.close", closePayload)))
                .get(0);
        assertThat(refused.get("code").asString()).as(refused.toString()).isEqualTo("SYNC_DEAD_LETTERS_OPEN");

        String dl = jdbc.sql("SELECT id FROM \"SyncOpDeadLetter\" WHERE \"opId\" = ?").param(bad).query(String.class)
                .single();
        ok(201, "POST", "/sync/dead-letters/" + dl + "/resolve", Map.of("status", "discarded", "note",
                "Entered by mistake"));
        relay.feed();
        JsonNode closed = pushToBranch(List.of(op(UUID.randomUUID().toString(), "cash_session.close", closePayload)))
                .get(0);
        assertThat(closed.get("status").asString()).as(closed.toString()).isEqualTo("applied");
        Map<String, Object> shift = jdbc.sql("SELECT status::text AS status, \"closingExpected\" FROM \"CashSession\""
                + " WHERE id = ?").param(closed.get("mapping") != null && closed.get("mapping").get(session) != null
                        ? closed.get("mapping").get(session).asString()
                        : jdbc.sql("SELECT id FROM \"CashSession\" WHERE \"cashRegisterId\" = ? ORDER BY \"openedAt\" DESC"
                                + " LIMIT 1").param(register).query(String.class).single()).query().singleRow();
        assertThat(shift.get("status")).isEqualTo("closed");
        assertThat((java.math.BigDecimal) shift.get("closingExpected")).isEqualByComparingTo("190");
    }

    @Test
    @Order(4)
    @DisplayName("a branch restored from an older backup: HQ's watermark is read first, no sequence reuse, no double posting")
    void restoredBranch() {
        long invoicesBefore = jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"organizationId\" = ?").param(demoOrg)
                .query(Long.class).single();
        // The backup predates every op: outbox, counters and cursors are back to empty.
        branchDb.sql("DELETE FROM \"SyncRelayOutbox\"").update();
        branchDb.sql("UPDATE \"SyncBranchState\" SET \"relaySeq\" = 0, \"hqSeqHighWater\" = 0, \"feedCursor\" = NULL")
                .update();
        relay.markRestored();

        String cust = UUID.randomUUID().toString();
        Map<String, Object> resent = new LinkedHashMap<>();
        resent.put("opId", sale1Op);
        resent.put("deviceSeq", 2);
        resent.put("type", "sale.checkout");
        resent.put("actorUserId", admin);
        resent.put("occurredAt", Instant.now().toString());
        resent.put("payload", sale1);
        JsonNode results = pushToBranch(List.of(resent, op(cust, "customer.upsert", Map.of("clientId", cust, "id", cust,
                "name", "After restore " + cust.substring(0, 6)))));
        assertThat(results.get(0).get("status").asString()).as(results.toString()).isIn("applied", "replayed");
        assertThat(results.get(0).get("mapping").get("invoiceId").isString()).as("HQ's original result").isTrue();
        assertThat(results.get(1).get("status").asString()).as(results.toString()).isEqualTo("applied");
        assertThat(results.get(1).get("relayState").asString()).isEqualTo("hq_posted");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"organizationId\" = ?").param(demoOrg)
                .query(Long.class).single()).as("the re-relayed sale replayed at HQ").isEqualTo(invoicesBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM \"SyncOpDeadLetter\" WHERE \"deviceId\" = ? AND \"failureCode\" ="
                + " 'SEQ_REUSED'").param(branchDeviceId).query(Long.class).single()).isZero();
    }

    @Test
    @Order(5)
    @DisplayName("a till revoked at HQ: the branch learns it from the feed, holds its ops, HQ dead-letters them")
    void revokedTill() {
        ok(201, "POST", "/sync/devices/" + tillId + "/revoke", Map.of());
        relay.feed();
        String opId = UUID.randomUUID().toString();
        JsonNode r = pushToBranch(List.of(op(opId, "customer.upsert", Map.of("clientId", opId, "id", opId, "name",
                "Revoked " + opId.substring(0, 6))))).get(0);
        assertThat(r.get("code").asString()).as(r.toString()).isEqualTo("DEVICE_REVOKED");
        assertThat(jdbc.sql("SELECT \"failureCode\" FROM \"SyncOpDeadLetter\" WHERE \"opId\" = ? AND \"deviceId\" = ?")
                .params(opId, branchDeviceId).query(String.class).single()).isEqualTo("DEVICE_REVOKED");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ?").param(opId).query(Long.class).single())
                .isZero();
        assertThat(branch("GET", "/sync/pull", null).status()).isEqualTo(401);
    }

    @Test
    @Order(6)
    @DisplayName("boundaries: feed only for branch devices, branch bound to a branch, relayed ops name a till, 503 for back office")
    void boundaries() {
        JsonNode other = ok(201, "POST", "/sync/devices/register", Map.of("name", "Plain till " + UUID.randomUUID()
                .toString().substring(0, 6), "platform", "web"));
        devices.add(other.get("id").asString());
        assertThat(call("GET", "/sync/relay/feed", null, Map.of("X-Device-Token", other.get("deviceToken").asString()))
                .status()).isEqualTo(403);
        assertThat(call("GET", "/sync/relay/feed", null, Map.of()).status()).isEqualTo(401);
        assertThat(as("POST", "/sync/devices/register", Map.of("name", "No branch", "platform", "branch")).status())
                .isEqualTo(400);
        assertThat(call("GET", "/sync/branch/status", null, Map.of("X-Device-Token", other.get("deviceToken")
                .asString())).status()).as("HQ is not a branch node").isEqualTo(404);

        String opId = UUID.randomUUID().toString();
        Map<String, Object> o = op(opId, "customer.upsert", Map.of("clientId", opId, "id", opId, "name", "Orphan"));
        o.put("deviceSeq", 900_000);
        Res r = call("POST", "/sync/push", Map.of("deviceId", branchDeviceId, "ops", List.of(o)), Map.of(
                "X-Device-Token", branchToken, "X-Sync-Protocol", "2.0"));
        assertThat(r.body().get("results").get(0).get("code").asString()).isEqualTo("ORIGIN_NOT_ALLOWED");

        Res backOffice = branch("GET", "/products", null);
        assertThat(backOffice.status()).isEqualTo(503);
    }
}
