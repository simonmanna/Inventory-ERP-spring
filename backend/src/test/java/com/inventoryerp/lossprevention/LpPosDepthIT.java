package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * AI-1 (ADR-S102): split bills, transfers and PIN sign-ins reach the ledger from the audit log; the investigation
 * priority compares rates per sale against peers, refuses to score a thin sample, links its evidence and stays inside
 * the organization; rule precision counts adjudicated cases only.
 */
class LpPosDepthIT extends ApiTestSupport {

    final String tag = UUID.randomUUID().toString().substring(0, 8);
    /** A past day nobody else uses: the DEMO organization is shared between suites. */
    // Own day window: LP ITs share DEMO's first branch, so windows must not overlap (docs/TESTING.md).
    final LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(660 + (long) (Math.random() * 30));

    String branch() {
        return jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY id"
                + " LIMIT 1").param(demoOrg).query(String.class).single();
    }

    Map<String, Object> event(String type, String actor, String id, Map<String, Object> payload, String level) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", UUID.randomUUID().toString());
        e.put("source", "ai1-" + tag);
        e.put("sourceEventId", id);
        e.put("branchId", branch());
        e.put("actorId", actor);
        e.put("businessDate", day.toString());
        e.put("occurredAt", day + "T12:00:00Z");
        e.put("schemaVersion", 1);
        e.put("type", type);
        if ("item".equals(level)) {
            e.put("lineId", "line-" + id);
            e.put("orderId", "order-" + id);
        } else {
            e.put("transactionId", "tx-" + id);
        }
        e.put("payload", payload);
        e.put("evidenceLevel", level);
        e.put("evidenceSource", "pos");
        e.put("observationStatus", "observed");
        return e;
    }

    @Test
    @DisplayName("investigation priority: rates against peers, thin samples unscored, evidence linked, tenant-scoped")
    void riskProfile() {
        List<Map<String, Object>> events = new ArrayList<>();
        String[] cashiers = {"ann-" + tag, "bob-" + tag, "cy-" + tag, "dee-" + tag};
        for (String c : cashiers) {
            for (int i = 0; i < 40; i++) {
                events.add(event("sale.completed", c, c + "-s" + i, Map.of("total", 10), "order"));
            }
            events.add(event("sale.line_voided", c, c + "-v0", Map.of("quantity", 1, "firedQuantity", 1), "item"));
        }
        // Ann voids ten times more than her peers; two approved voids never count.
        for (int i = 1; i < 10; i++) {
            events.add(event("sale.line_voided", cashiers[0], cashiers[0] + "-v" + i, Map.of("quantity", 1,
                    "firedQuantity", 1), "item"));
        }
        for (int i = 0; i < 2; i++) {
            events.add(event("sale.line_voided", cashiers[1], cashiers[1] + "-av" + i, Map.of("quantity", 1,
                    "firedQuantity", 1, "approvedById", "mgr"), "item"));
        }
        String thin = "eve-" + tag;
        for (int i = 0; i < 5; i++) {
            events.add(event("sale.completed", thin, thin + "-s" + i, Map.of("total", 10), "order"));
        }
        events.add(event("sale.line_voided", thin, thin + "-v", Map.of("quantity", 1, "firedQuantity", 1), "item"));
        JsonNode r = ok(201, "POST", "/loss-prevention/events", Map.of("events", events));
        assertThat(r.get("accepted").asInt()).as(r.toString()).isEqualTo(events.size());

        Map<String, Object> period = Map.of("from", day.toString(), "to", day.toString(), "branchId", branch());
        JsonNode computed = ok(201, "POST", "/loss-prevention/risk/compute", period);
        assertThat(computed.get("assessed").asInt()).isGreaterThanOrEqualTo(5);
        JsonNode list = ok(200, "GET", "/loss-prevention/risk?from=" + day + "&to=" + day + "&branchId=" + branch(),
                null);
        Map<String, JsonNode> bySubject = new LinkedHashMap<>();
        list.get("rows").forEach(row -> bySubject.put(row.get("subjectId").asString(), row));
        JsonNode ann = bySubject.get(cashiers[0]);
        assertThat(ann.get("level").asString()).isEqualTo("high");
        JsonNode voids = ann.get("contributions").get(0);
        assertThat(voids.get("metric").asString()).isEqualTo("voids");
        assertThat(voids.get("incidents").asInt()).isEqualTo(10);
        assertThat(voids.get("eventIds").size()).as("every contribution links its records").isEqualTo(10);
        assertThat(bySubject.get(cashiers[1]).get("level").asString()).as("approved voids are left out")
                .isEqualTo("low");
        JsonNode eve = bySubject.get(thin);
        assertThat(eve.get("level").asString()).isEqualTo("insufficient_data");
        assertThat(eve.get("score").isNull()).isTrue();
        assertThat(list.get("note").asString()).contains("not proof of wrongdoing");

        // Recomputing adds rows (append-only); the list shows the latest one per person.
        ok(201, "POST", "/loss-prevention/risk/compute", period);
        JsonNode again = ok(200, "GET", "/loss-prevention/risk?from=" + day + "&to=" + day + "&branchId=" + branch(),
                null);
        assertThat(again.get("rows").size()).isEqualTo(list.get("rows").size());

        // lp:view alone may not see figures per person; another organization sees none of them.
        String viewer = tokenHolding(Permissions.LOSS_PREVENTION__VIEW);
        assertThat(call("GET", "/loss-prevention/risk", null, viewer).status()).isEqualTo(403);
        assertThat(call("POST", "/loss-prevention/risk/compute", Map.of(), viewer).status()).isEqualTo(403);
        JsonNode other = call("GET", "/loss-prevention/risk?from=" + day + "&to=" + day, null, otherToken).body();
        other.get("rows").forEach(row -> assertThat(row.get("subjectId").asString()).doesNotEndWith(tag));
    }

    void insertCase(String rule, String outcome, int seq) {
        String state = outcome == null ? "open" : "closed";
        jdbc.sql("INSERT INTO \"LpCase\" (id, \"organizationId\", \"caseSeq\", \"caseNumber\", fingerprint, engine,"
                + " \"ruleCode\", \"branchId\", \"businessDate\", title, severity, state, outcome, \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, ?, 'cashier_context', ?, ?, ?, 't', 'warning', ?, ?, now())")
                .params(UUID.randomUUID().toString(), demoOrg, seq, "LPT-" + seq, "fp-" + tag + "-" + seq, rule,
                        branch(), java.sql.Date.valueOf(day), state, outcome).update();
    }

    @Test
    @DisplayName("rule precision counts confirmed and false alarms only, and advises on a noisy rule")
    void rulePerformance() {
        int base = 900_000_000 + (int) (Math.random() * 90_000_000);
        int n = 0;
        // C14: 2 confirmed, 9 false alarms, 3 explained, 2 inconclusive, 1 open.
        for (int i = 0; i < 2; i++) {
            insertCase("C14", "confirmed_variance", base + n++);
        }
        for (int i = 0; i < 9; i++) {
            insertCase("C14", "false_alarm", base + n++);
        }
        for (int i = 0; i < 3; i++) {
            insertCase("C14", "explained", base + n++);
        }
        for (int i = 0; i < 2; i++) {
            insertCase("C14", "inconclusive", base + n++);
        }
        insertCase("C14", null, base + n);
        JsonNode p = ok(200, "GET", "/loss-prevention/rules/performance?from=" + day + "&to=" + day + "&branchId="
                + branch(), null);
        JsonNode c14 = null;
        for (JsonNode row : p.get("rows")) {
            if ("C14".equals(row.get("ruleCode").asString())) {
                c14 = row;
            }
        }
        assertThat(c14).isNotNull();
        assertThat(c14.get("adjudicated").asInt()).isEqualTo(11);
        assertThat(new java.math.BigDecimal(c14.get("precision").asString())).isEqualByComparingTo("0.1818");
        assertThat(c14.get("inconclusive").asInt()).isEqualTo(2);
        assertThat(c14.get("unreviewed").asInt()).isEqualTo(1);
        assertThat(c14.get("noisy").asBoolean()).isTrue();
        assertThat(call("GET", "/loss-prevention/rules/performance", null, tokenHolding(Permissions.ALERTS__READ))
                .status()).isEqualTo(403);
    }

    @Test
    @DisplayName("split bills, transfers and PIN sign-ins in the audit log become ledger events")
    void auditProjection() {
        String userId = createUser(demoOrg, "ai1-" + tag + "@demo.test", "Ai1@12345", null);
        jdbc.sql("UPDATE \"User\" SET \"defaultBranchId\" = ? WHERE id = ?").params(branch(), userId).update();
        String order = "order-" + tag;
        insertAudit("SplitBill", order, "create", "{\"tableId\": \"T1\", \"added\": 2}", userId);
        insertAudit("Order", order, "transfer", "{\"from\": \"T1\", \"to\": \"T2\"}", userId);
        insertAudit("User", userId, "login", "{\"posLogin\": true}", userId);
        insertAudit("User", userId, "login", "{\"webLogin\": true}", userId);
        ok(201, "POST", "/loss-prevention/projection/run", null);
        List<Map<String, Object>> rows = jdbc.sql("SELECT type, \"orderId\", \"branchId\", payload::text AS p FROM"
                + " \"LpEvent\" WHERE \"organizationId\" = ? AND source = 'erp-pos' AND \"actorId\" = ? ORDER BY type")
                .params(demoOrg, userId).query().listOfRows();
        assertThat(rows).extracting(r -> r.get("type")).containsExactly("bill.split", "order.transferred",
                "staff.session");
        assertThat(rows.get(0).get("orderId")).isEqualTo(order);
        assertThat(rows.get(1).get("p").toString()).contains("\"toTableId\": \"T2\"");
        assertThat(rows.get(2).get("branchId")).isEqualTo(branch());
    }

    void insertAudit(String entity, String entityId, String action, String values, String actor) {
        jdbc.sql("INSERT INTO \"AuditLog\" (id, \"organizationId\", entity, \"entityId\", action, \"newValues\","
                + " \"actorId\") VALUES (?, ?, ?, ?, ?::\"AuditAction\", ?::jsonb, ?)").params(UUID.randomUUID()
                        .toString(), demoOrg, entity, entityId, action, values, actor).update();
    }
}
