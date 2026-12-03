package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The dashboard's freshness block (AI-0, ADR-S102): a source that just reported is live, one silent for days is stale,
 * one whose events were stored long after they happened is a replay, a configured demo source is a replay, and
 * another organization sees none of it.
 */
class LpFreshnessIT extends ApiTestSupport {

    final String tag = UUID.randomUUID().toString().substring(0, 8);

    String branch() {
        return jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY id"
                + " LIMIT 1").param(demoOrg).query(String.class).single();
    }

    Map<String, Object> event(String source, String sourceEventId, Instant at) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", UUID.randomUUID().toString());
        e.put("source", source);
        e.put("sourceEventId", sourceEventId);
        e.put("branchId", branch());
        e.put("actorId", "user-" + tag);
        e.put("businessDate", at.atZone(ZoneOffset.UTC).toLocalDate().toString());
        e.put("occurredAt", at.truncatedTo(ChronoUnit.MILLIS).toString());
        e.put("schemaVersion", 1);
        // staff.session is in the contract but no rule reads it: these events open no case.
        e.put("type", "staff.session");
        e.put("payload", Map.of("kind", "login"));
        e.put("evidenceLevel", "session");
        e.put("evidenceSource", "pos");
        e.put("observationStatus", "observed");
        return e;
    }

    JsonNode source(JsonNode freshness, String name) {
        for (JsonNode s : freshness.get("sources")) {
            if (name.equals(s.get("source").asString())) {
                return s;
            }
        }
        return null;
    }

    @Test
    @DisplayName("live, stale, back-filled and configured replay sources are told apart; other tenants see none")
    void freshness() {
        Instant now = Instant.now();
        String live = "fr-live-" + tag;
        String stale = "fr-stale-" + tag;
        String backfill = "fr-back-" + tag;
        List<Map<String, Object>> events = new ArrayList<>();
        events.add(event(live, "1", now.minus(2, ChronoUnit.MINUTES)));
        events.add(event(stale, "1", now.minus(3, ChronoUnit.DAYS)));
        events.add(event(stale, "2", now.minus(2, ChronoUnit.HOURS).minus(3, ChronoUnit.DAYS)));
        // Mostly stored long after they happened: a replay, whatever the source is called.
        for (int i = 0; i < 25; i++) {
            events.add(event(backfill, String.valueOf(i), now.minus(2, ChronoUnit.DAYS).plus(i, ChronoUnit.MINUTES)));
        }
        events.add(event("demo-pilot", "fr-" + tag, now.minus(5, ChronoUnit.MINUTES)));
        JsonNode r = ok(201, "POST", "/loss-prevention/events", Map.of("events", events));
        assertThat(r.get("accepted").asInt()).as(r.toString()).isEqualTo(events.size());

        JsonNode f = ok(200, "GET", "/loss-prevention/dashboard", null).get("freshness");
        assertThat(f).isNotNull();
        assertThat(f.get("state").asString()).isEqualTo("live");
        assertThat(f.has("lastRunAt")).isTrue();
        assertThat(f.get("agents").get("active").isNumber()).isTrue();

        JsonNode l = source(f, live);
        assertThat(l.get("status").asString()).isEqualTo("live");
        assertThat(l.get("replay").asBoolean()).isFalse();
        assertThat(l.get("kind").asString()).isEqualTo("external");
        assertThat(l.get("ingested24h").asLong()).isEqualTo(1);

        JsonNode s = source(f, stale);
        assertThat(s.get("status").asString()).isEqualTo("stale");
        assertThat(s.get("events").asLong()).isEqualTo(2);
        // Two events back-filled out of two is below the minimum sample: stale, not a replay.
        assertThat(s.get("replay").asBoolean()).isFalse();

        JsonNode b = source(f, backfill);
        assertThat(b.get("replay").asBoolean()).isTrue();
        assertThat(b.get("status").asString()).isEqualTo("replay");
        assertThat(b.get("backfilled").asLong()).isEqualTo(25);

        JsonNode demo = source(f, "demo-pilot");
        assertThat(demo.get("replay").asBoolean()).isTrue();
        assertThat(demo.get("status").asString()).isEqualTo("replay");

        // Tenant isolation: another organization's dashboard lists none of these sources.
        JsonNode other = call("GET", "/loss-prevention/dashboard", null, otherToken).body().get("freshness");
        assertThat(source(other, live)).isNull();
        assertThat(source(other, backfill)).isNull();
    }

    @Test
    @DisplayName("the dashboard, freshness included, needs lp:view")
    void needsPermission() {
        String noLp = tokenHolding(com.inventoryerp.kernel.security.Permissions.ALERTS__READ);
        assertThat(call("GET", "/loss-prevention/dashboard", null, noLp).status()).isEqualTo(403);
        String viewer = tokenHolding(com.inventoryerp.kernel.security.Permissions.LOSS_PREVENTION__VIEW);
        assertThat(call("GET", "/loss-prevention/dashboard", null, viewer).body().has("freshness")).isTrue();
    }
}
