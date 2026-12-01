package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpCaseService;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * AI-2 (ADR-S102): acknowledgement stops the SLA clock, an overdue case is marked once and its owner told, an assignee
 * must investigate and reach the branch, assigning and closing take their own permissions, and the loss recorded on a
 * case is checked and audited. The live stream opens with a ticket only.
 */
class LpCaseWorkflowIT extends ApiTestSupport {

    @Autowired
    LpCaseService cases;

    final String tag = UUID.randomUUID().toString().substring(0, 8);

    List<String> branches() {
        return jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY id"
                + " LIMIT 2").param(demoOrg).query(String.class).list();
    }

    String insertCase(String severity, String dueSql) {
        String id = UUID.randomUUID().toString();
        int seq = 800_000_000 + (int) (Math.random() * 99_000_000);
        jdbc.sql("INSERT INTO \"LpCase\" (id, \"organizationId\", \"caseSeq\", \"caseNumber\", fingerprint, engine,"
                + " \"ruleCode\", \"branchId\", \"businessDate\", title, severity, state, \"dueAt\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, ?, 'cashier', 'C01', ?, ?, 'Voids above peers', ?, 'open', " + dueSql
                + ", now())").params(id, demoOrg, seq, "LPW-" + seq, "fp-ai2-" + tag + "-" + seq, branches().get(0),
                        java.sql.Date.valueOf(LocalDate.now()), severity).update();
        return id;
    }

    String role(String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "Ai2-" + role, permissions).update();
        return role;
    }

    List<String> kinds(String caseId) {
        return jdbc.sql("SELECT kind FROM \"LpCaseEvent\" WHERE \"caseId\" = ? ORDER BY \"createdAt\", id")
                .param(caseId).query(String.class).list();
    }

    @Test
    @DisplayName("acknowledge once; an overdue case is marked once, listed as overdue, and its assignee told")
    void acknowledgeAndSla() {
        String fresh = insertCase("warning", "now() + interval '1 day'");
        JsonNode acked = ok(201, "POST", "/loss-prevention/cases/" + fresh + "/acknowledge", null);
        assertThat(acked.get("acknowledgedAt").isNull()).isFalse();
        var again = as("POST", "/loss-prevention/cases/" + fresh + "/acknowledge", null);
        assertThat(again.status()).isEqualTo(400);
        assertThat(again.body().get("message").asString()).isEqualTo("The case is already acknowledged");
        assertThat(kinds(fresh)).contains("acknowledged");

        String assignee = createUser(demoOrg, "ai2-sla-" + tag + "@demo.test", "Ai2@12345",
                role(Permissions.LOSS_PREVENTION__VIEW, Permissions.LOSS_PREVENTION__INVESTIGATE));
        String late = insertCase("critical", "now() - interval '1 minute'");
        ok(201, "POST", "/loss-prevention/cases/" + late + "/assign", Map.of("assigneeId", assignee));
        JsonNode overdue = ok(200, "GET", "/loss-prevention/cases?overdue=true&pageSize=200", null);
        assertThat(overdue.get("data").findValuesAsString("id")).contains(late).doesNotContain(fresh);

        int[] marked = new int[1];
        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> marked[0] = cases.markSlaBreaches());
        assertThat(marked[0]).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT \"slaBreachedAt\" IS NOT NULL FROM \"LpCase\" WHERE id = ?").param(late)
                .query(Boolean.class).single()).isTrue();
        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), cases::markSlaBreaches);
        assertThat(kinds(late).stream().filter("sla_breached"::equals)).hasSize(1);

        drainOutboxFully();
        List<String> titles = jdbc.sql("SELECT title FROM \"Notification\" WHERE \"userId\" = ? AND channel = 'in_app'"
                + " ORDER BY \"createdAt\"").param(assignee).query(String.class).list();
        assertThat(titles).anyMatch(t -> t.endsWith("assigned to you"))
                .anyMatch(t -> t.endsWith("not acknowledged in time"));
        assertThat(kinds(late)).contains("notified");
        // A case opened with a due time: the default SLA of its severity.
        assertThat(jdbc.sql("SELECT \"dueAt\" IS NOT NULL FROM \"LpCase\" WHERE id = ?").param(late)
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    @DisplayName("an assignee must investigate and reach the branch; assign and close need lp:assign and lp:close")
    void assignAndClose() {
        String c = insertCase("warning", "NULL");
        String viewerOnly = createUser(demoOrg, "ai2-v-" + tag + "@demo.test", "Ai2@12345",
                role(Permissions.LOSS_PREVENTION__VIEW));
        var refused = as("POST", "/loss-prevention/cases/" + c + "/assign", Map.of("assigneeId", viewerOnly));
        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body().get("message").asString())
                .isEqualTo("The assignee must hold the lp:investigate permission");

        List<String> b = branches();
        if (b.size() > 1) {
            String elsewhere = createUser(demoOrg, "ai2-o-" + tag + "@demo.test", "Ai2@12345",
                    role(Permissions.LOSS_PREVENTION__INVESTIGATE));
            jdbc.sql("INSERT INTO \"UserDataScope\" (id, \"organizationId\", \"userId\", \"branchId\") VALUES (?, ?, ?,"
                    + " ?)").params(UUID.randomUUID().toString(), demoOrg, elsewhere, b.get(1)).update();
            var outOfScope = as("POST", "/loss-prevention/cases/" + c + "/assign", Map.of("assigneeId", elsewhere));
            assertThat(outOfScope.status()).isEqualTo(400);
            assertThat(outOfScope.body().get("message").asString())
                    .isEqualTo("The case's branch is outside the assignee's data scope");
        }

        String investigatorOnly = tokenHolding(Permissions.LOSS_PREVENTION__VIEW,
                Permissions.LOSS_PREVENTION__INVESTIGATE);
        assertThat(call("POST", "/loss-prevention/cases/" + c + "/assign", Map.of("assigneeId", ""), investigatorOnly)
                .status()).isEqualTo(403);
        assertThat(call("POST", "/loss-prevention/cases/" + c + "/close", Map.of("outcome", "false_alarm"),
                investigatorOnly).status()).isEqualTo(403);
        assertThat(call("POST", "/loss-prevention/cases/" + c + "/acknowledge", null, investigatorOnly).status())
                .isEqualTo(201);

        var tooMuch = as("POST", "/loss-prevention/cases/" + c + "/close", Map.of("outcome", "confirmed_variance",
                "confirmedLoss", 40, "recoveredAmount", 50));
        assertThat(tooMuch.status()).isEqualTo(400);
        assertThat(tooMuch.body().get("message").asString()).isEqualTo("recoveredAmount cannot exceed confirmedLoss");
        JsonNode closed = ok(201, "POST", "/loss-prevention/cases/" + c + "/close", Map.of("outcome",
                "confirmed_variance", "confirmedLoss", 40));
        assertThat(closed.get("state").asString()).isEqualTo("closed");
        assertThat(new java.math.BigDecimal(closed.get("confirmedLoss").asString())).isEqualByComparingTo("40");
        // Recovery often comes after closing.
        JsonNode recovered = ok(201, "POST", "/loss-prevention/cases/" + c + "/loss", Map.of("recoveredAmount", 25,
                "note", "Repaid from tips"));
        assertThat(new java.math.BigDecimal(recovered.get("recoveredAmount").asString())).isEqualByComparingTo("25");
        assertThat(kinds(c).stream().filter("loss_recorded"::equals)).hasSize(2);
        var negative = as("POST", "/loss-prevention/cases/" + c + "/loss", Map.of("confirmedLoss", -1));
        assertThat(negative.status()).isEqualTo(400);
        // Another organization cannot touch it.
        assertThat(call("POST", "/loss-prevention/cases/" + c + "/acknowledge", null, otherToken).status())
                .isIn(403, 404);
    }

    @Test
    @DisplayName("the live stream needs a ticket from a holder of lp:view; investigators keep assign and close")
    void streamAndGrants() {
        JsonNode t = ok(201, "POST", "/loss-prevention/stream-ticket", null);
        assertThat(t.get("ticket").asString()).isNotBlank();
        assertThat(call("POST", "/loss-prevention/stream-ticket", null, tokenHolding(Permissions.ALERTS__READ))
                .status()).isEqualTo(403);
        // V812 granted lp:assign and lp:close to every role that held lp:investigate when it ran.
        long missing = jdbc.sql("SELECT count(*) FROM \"Role\" WHERE \"organizationId\" = ? AND \"isSystem\" AND"
                + " 'lp:investigate' = ANY(permissions) AND NOT ('lp:assign' = ANY(permissions) AND 'lp:close' ="
                + " ANY(permissions))").param(demoOrg).query(Long.class).single();
        assertThat(missing).isZero();
    }
}
