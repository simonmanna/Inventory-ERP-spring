package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.lossprevention.web.LossPreventionCorrelationController;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * AI-4 replay regression (ADR-S102 §8) over the real schema: a period without vision data has no verdict to give, a
 * stored correlation the ledger no longer supports fails the replay, each run is recorded and stays in its
 * organization, and every route needs its permission.
 */
class LpCorrelationReplayIT extends ApiTestSupport {

    // A far-past day no other test writes to, so the replay of it sees only this test's rows.
    // Own day window: LP ITs share DEMO's first branch, so windows must not overlap (docs/TESTING.md).
    final LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(695 + (long) (Math.random() * 31));

    String branch() {
        return jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY id"
                + " LIMIT 1").param(demoOrg).query(String.class).single();
    }

    Map<String, Object> period(LocalDate from, LocalDate to) {
        return Map.of("from", from.toString(), "to", to.toString(), "branchId", branch());
    }

    @Test
    @DisplayName("no vision day in the period: no_data, recorded, listed and readable; too long a period is refused")
    void noData() {
        JsonNode run = ok(201, "POST", "/loss-prevention/correlation/replay", period(day.minusDays(3),
                day.minusDays(1)));
        assertThat(run.get("verdict").asString()).isEqualTo("no_data");
        assertThat(run.get("days").asInt()).isZero();
        assertThat(run.get("mode").asString()).isEqualTo("shadow");
        String id = run.get("id").asString();
        assertThat(ok(200, "GET", "/loss-prevention/correlation/replay/" + id, null).get("verdict").asString())
                .isEqualTo("no_data");
        JsonNode list = ok(200, "GET", "/loss-prevention/correlation/replay", null).get("rows");
        assertThat(list.findValuesAsString("id")).contains(id);

        Res tooLong = as("POST", "/loss-prevention/correlation/replay", period(day.minusDays(92), day));
        assertThat(tooLong.status()).isEqualTo(400);
        assertThat(tooLong.body().get("message").asString()).isEqualTo("A replay covers at most 92 days");
        assertThat(as("POST", "/loss-prevention/correlation/replay", Map.of("from", "last week")).status())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("a stored correlation the ledger no longer supports: the day differs and the replay fails")
    void storedDriftFails() {
        String branch = branch();
        jdbc.sql("INSERT INTO \"LpWindow\" (id, \"organizationId\", engine, \"branchId\", \"businessDate\") VALUES (?,"
                + " ?, 'cashier_vision', ?, ?) ON CONFLICT DO NOTHING").params(UUID.randomUUID().toString(), demoOrg,
                        branch, java.sql.Date.valueOf(day)).update();
        String key = "ghost-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO \"LpCorrelation\" (id, \"organizationId\", \"branchId\", \"businessDate\", type, status,"
                + " \"matchScore\", \"keyEventId\", \"occurredAt\", explanation, \"policyVersion\") VALUES (?, ?, ?, ?,"
                + " 'drawer_open', 'unmatched', 0, ?, ?, 'Drawer seen open with nothing recorded near it', '1')")
                .params(UUID.randomUUID().toString(), demoOrg, branch, java.sql.Date.valueOf(day), key,
                        java.sql.Timestamp.valueOf(day.atTime(10, 0)))
                .update();

        JsonNode run = ok(201, "POST", "/loss-prevention/correlation/replay", period(day, day));
        assertThat(run.get("verdict").asString()).as(run.toString()).isEqualTo("fail");
        assertThat(run.get("days").asInt()).isEqualTo(1);
        assertThat(run.get("differingDays").asInt()).isEqualTo(1);
        JsonNode d = run.get("result").get(0);
        assertThat(d.get("status").asString()).isEqualTo("differs");
        assertThat(d.get("storedDrift").asBoolean()).isTrue();
        assertThat(d.get("onlyCorrelation").get(0).asString()).isEqualTo("V-C1|" + key);
        assertThat(run.get("note").asString()).contains("Engines do not read correlations");

        // Another organization sees neither the run nor the list entry.
        String id = run.get("id").asString();
        assertThat(call("GET", "/loss-prevention/correlation/replay/" + id, null, otherToken).status())
                .isEqualTo(404);
        assertThat(call("GET", "/loss-prevention/correlation/replay", null, otherToken).body().get("rows")
                .findValuesAsString("id")).doesNotContain(id);
        // A run is evidence: it cannot be rewritten.
        assertThat(jdbc.sql("SELECT count(*) FROM \"LpReplayRun\" WHERE id = ?").param(id).query(Long.class).single())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("replaying needs lp:configure, reading runs lp:view; every route refuses a caller without them")
    void authorization() {
        String viewer = tokenHolding(Permissions.LOSS_PREVENTION__VIEW);
        assertThat(call("POST", "/loss-prevention/correlation/replay", period(day, day), viewer).status())
                .isEqualTo(403);
        assertThat(call("GET", "/loss-prevention/correlation/replay", null, viewer).status()).isEqualTo(200);
        assertThat(assertAuthorizationMatrix(LossPreventionCorrelationController.class)).isEqualTo(7);
    }
}
