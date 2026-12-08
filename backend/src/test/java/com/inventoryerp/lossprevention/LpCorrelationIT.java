package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * AI-4 (ADR-S102): the shadow correlation routes run over the real schema and scope, the compliance figure is withheld
 * without coverage, the envelope takes correlation and causation ids, and each route needs its permission.
 */
class LpCorrelationIT extends ApiTestSupport {

    final String tag = UUID.randomUUID().toString().substring(0, 8);
    // Own day window: LP ITs share DEMO's first branch, so windows must not overlap (docs/TESTING.md).
    final LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(400 + (long) (Math.random() * 50));

    String branch() {
        return jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY id"
                + " LIMIT 1").param(demoOrg).query(String.class).single();
    }

    @Test
    @DisplayName("run, list, compare and compliance (withheld without coverage); bad input refused")
    void shadowRoutes() {
        JsonNode run = ok(201, "POST", "/loss-prevention/correlation/run", Map.of("branchId", branch(),
                "businessDate", day.toString()));
        assertThat(run.get("policyVersion").asString()).isEqualTo("1");
        assertThat(run.get("correlations").asInt()).isZero();
        assertThat(as("POST", "/loss-prevention/correlation/run", Map.of("branchId", branch(), "businessDate",
                "yesterday")).status()).isEqualTo(400);
        String q = "?from=" + day + "&to=" + day + "&branchId=" + branch();
        assertThat(ok(200, "GET", "/loss-prevention/correlation" + q, null).get("mode").asString())
                .isEqualTo("shadow");
        JsonNode cmp = ok(200, "GET", "/loss-prevention/correlation/compare" + q, null);
        assertThat(cmp.get("agree").asInt()).isZero();
        JsonNode kpi = ok(200, "GET", "/loss-prevention/correlation/compliance" + q, null);
        assertThat(kpi.get("status").asString()).isEqualTo("insufficient_coverage");
        assertThat(kpi.get("compliance").isNull()).isTrue();

        String viewer = tokenHolding(Permissions.LOSS_PREVENTION__VIEW);
        assertThat(call("GET", "/loss-prevention/correlation" + q, null, viewer).status()).isEqualTo(403);
        assertThat(call("POST", "/loss-prevention/correlation/run", Map.of("branchId", branch(), "businessDate",
                day.toString()), viewer).status()).isEqualTo(403);
        assertThat(call("GET", "/loss-prevention/correlation/compliance" + q, null, viewer).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("the envelope takes an optional correlationId and causationId and stores them")
    void envelopeIds() {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", UUID.randomUUID().toString());
        e.put("source", "ai4-" + tag);
        e.put("sourceEventId", "s1");
        e.put("branchId", branch());
        e.put("businessDate", day.toString());
        e.put("occurredAt", day + "T12:00:00Z");
        e.put("schemaVersion", 1);
        e.put("type", "sale.completed");
        e.put("transactionId", "tx-" + tag);
        e.put("payload", Map.of("total", 10));
        e.put("evidenceLevel", "order");
        e.put("evidenceSource", "pos");
        e.put("observationStatus", "observed");
        e.put("correlationId", "corr-" + tag);
        e.put("causationId", "cause-" + tag);
        JsonNode r = ok(201, "POST", "/loss-prevention/events", Map.of("events", List.of(e)));
        assertThat(r.get("accepted").asInt()).as(r.toString()).isEqualTo(1);
        Map<String, Object> row = jdbc.sql("SELECT \"correlationId\", \"causationId\" FROM \"LpEvent\" WHERE source = ?")
                .param("ai4-" + tag).query().singleRow();
        assertThat(row.get("correlationId")).isEqualTo("corr-" + tag);
        assertThat(row.get("causationId")).isEqualTo("cause-" + tag);
    }
}
