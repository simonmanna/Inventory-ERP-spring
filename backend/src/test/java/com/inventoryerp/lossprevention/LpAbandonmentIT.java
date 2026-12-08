package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * AI-5 (ADR-S102), owner review 2026-12-01: queue abandonment on real ledger rows. A queue zone of a box is linked to
 * a till of this run only; the agent sends what it saw and the ERP the sales at that till, in scrambled order. Served,
 * abandoned, one sale for two people, a wait and a sale each sent twice, a wait that is only inferred, one in a camera
 * gap, and malformed waits the ledger refuses.
 */
class LpAbandonmentIT extends LpVisionSupport {

    /** A past day within the ledger's retention; the till and zone are this run's own, so the day may be shared. */
    // Own day window: LP ITs share DEMO's first branch, so windows must not overlap (docs/TESTING.md).
    final LocalDate day = LocalDate.now(java.time.ZoneOffset.UTC).minusDays(500 + (long) (Math.random() * 40));
    String cameraId;
    String zoneId;
    String myTill;

    String at(String time) {
        return day + "T" + time + "Z";
    }

    Map<String, Object> seen(String type, String time, String status, Map<String, Object> payload) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", UUID.randomUUID().toString());
        e.put("source", "edge-" + tag);
        e.put("sourceEventId", "obs-" + UUID.randomUUID());
        e.put("branchId", branch);
        e.put("deviceId", zoneId);
        e.put("occurredAt", at(time));
        e.put("schemaVersion", 1);
        e.put("type", type);
        Map<String, Object> p = new LinkedHashMap<>(payload);
        p.put("cameraId", cameraId);
        e.put("payload", p);
        e.put("evidenceLevel", "zone");
        e.put("evidenceSource", "camera");
        e.put("observationStatus", status);
        e.put("confidence", 0.9);
        return e;
    }

    Map<String, Object> waited(String from, String to, String... trackId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("class", "person");
        p.put("startedAt", at(from));
        p.put("endedAt", at(to));
        if (trackId.length > 0) {
            p.put("trackId", trackId[0]);
        }
        return seen("vision.dwell", to, "observed", p);
    }

    Map<String, Object> sale(String time, String transactionId) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", UUID.randomUUID().toString());
        e.put("source", "ai5q-" + tag);
        e.put("sourceEventId", "sale-" + UUID.randomUUID());
        e.put("branchId", branch);
        e.put("actorId", "cashier-" + tag);
        e.put("businessDate", day.toString());
        e.put("occurredAt", at(time));
        e.put("schemaVersion", 1);
        e.put("type", "sale.completed");
        e.put("transactionId", transactionId);
        e.put("payload", Map.of("total", "12.00", "tillId", myTill));
        e.put("evidenceLevel", "order");
        e.put("evidenceSource", "pos");
        e.put("observationStatus", "observed");
        return e;
    }

    void setUp() throws Exception {
        Enrolled box = createAndEnrol("Queue box " + tag);
        agentToken = box.token();
        String account = jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? ORDER BY code LIMIT 1")
                .param(demoOrg).query(String.class).single();
        myTill = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CashRegister\" (id, \"organizationId\", code, name, \"branchId\", \"defaultAccountId\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?, now())")
                .params(myTill, demoOrg, "ZZ-Q-" + tag, "Queue till " + tag, branch, account).update();
        cameraId = ok(201, "POST", "/loss-prevention/cameras", Map.of("agentId", box.agentId(), "name", "Queue cam "
                + tag, "streamAlias", "queue-1")).get("id").asString();
        zoneId = ok(201, "POST", "/loss-prevention/zones", Map.of("cameraId", cameraId, "name", "Queue " + tag,
                "zoneType", "queue", "polygon", square(), "linkedType", "till", "linkedId", myTill)).get("id")
                .asString();
        jdbc.sql("UPDATE \"LpZone\" SET \"createdAt\" = ? WHERE id = ?").params(java.sql.Timestamp.valueOf(
                day.minusDays(2).atStartOfDay()), zoneId).update();
        JsonNode config = agentOk(200, "GET", "/loss-prevention/agents/config", null);
        String mark = Instant.now().minusSeconds(5).toString();
        agentOk(200, "POST", "/loss-prevention/agents/heartbeat", Map.of("configVersion", config.get("configVersion")
                .asInt(), "observedThrough", mark, "cameras", List.of(Map.of("cameraId", cameraId, "streamState", "ok",
                        "observedThrough", mark))));
    }

    JsonNode row() {
        JsonNode r = ok(200, "GET", "/loss-prevention/operations/abandonment?from=" + day + "&to=" + day
                + "&branchId=" + branch, null);
        for (JsonNode z : r.get("rows")) {
            if (zoneId.equals(z.get("zoneId").asString())) {
                return z;
            }
        }
        throw new AssertionError("zone missing: " + r);
    }

    @Test
    @DisplayName("served, abandoned, one sale per wait, duplicates once, any arrival order, incomplete left out")
    void abandonment() throws Exception {
        setUp();
        List<Map<String, Object>> waits = new ArrayList<>();
        // Served: a sale one minute after leaving.
        waits.add(waited("10:00:00", "10:04:00"));
        // Abandoned: the next sale is 18 minutes after leaving.
        waits.add(waited("10:20:00", "10:22:00"));
        // Two people in the queue together, one sale: one served, one abandoned.
        waits.add(waited("11:00:00", "11:03:00"));
        waits.add(waited("11:00:30", "11:03:30"));
        // The same wait sent twice under two ids (a resend): one wait, served.
        Map<String, Object> resent = waited("12:00:00", "12:02:00");
        waits.add(resent);
        Map<String, Object> copy = new LinkedHashMap<>(resent);
        copy.put("eventId", UUID.randomUUID().toString());
        copy.put("sourceEventId", "obs-" + UUID.randomUUID());
        waits.add(copy);
        // One track reported twice with a later end: kept once with its longest extent, so the sale 5.5 minutes
        // after the first end (5 after the second) serves it.
        waits.add(waited("12:30:00", "12:32:00", "track-9"));
        waits.add(waited("12:30:00", "12:32:30", "track-9"));
        // Two waits, one sale sent twice under the same transaction: one served, one abandoned.
        waits.add(waited("13:00:00", "13:02:00"));
        waits.add(waited("13:01:00", "13:03:00"));
        // Incomplete: only inferred, and inside a camera gap.
        waits.add(seen("vision.dwell", "13:40:00", "inferred", Map.of("class", "person", "startedAt",
                at("13:38:00"), "endedAt", at("13:40:00"))));
        waits.add(seen("vision.gap", "14:05:00", "unavailable", Map.of("from", at("14:00:00"), "to", at("14:05:00"),
                "reason", "stream_lost")));
        waits.add(waited("14:01:00", "14:03:00"));

        List<Map<String, Object>> sales = new ArrayList<>(List.of(sale("10:05:00", "tq1-" + tag),
                sale("10:40:00", "tq2-" + tag), sale("11:04:00", "tq3-" + tag), sale("12:03:00", "tq4-" + tag),
                sale("12:37:30", "tq5-" + tag), sale("13:04:00", "tq6-" + tag)));
        Map<String, Object> twice = new LinkedHashMap<>(sales.get(5));
        twice.put("eventId", UUID.randomUUID().toString());
        twice.put("sourceEventId", "sale-" + UUID.randomUUID());
        sales.add(twice);

        // Out of order: the sales arrive first, and the camera's events in reverse.
        Collections.reverse(sales);
        JsonNode s = ok(201, "POST", "/loss-prevention/events", Map.of("events", sales));
        assertThat(s.get("accepted").asInt()).as(s.toString()).isEqualTo(sales.size());
        Collections.reverse(waits);
        JsonNode w = agentOk(201, "POST", "/loss-prevention/events", Map.of("events", waits));
        assertThat(w.get("accepted").asInt()).as(w.toString()).isEqualTo(waits.size());

        JsonNode r = row();
        assertThat(r.get("waits").asInt()).as(r.toString()).isEqualTo(8);
        assertThat(r.get("served").asInt()).as(r.toString()).isEqualTo(5);
        assertThat(r.get("abandoned").asInt()).as(r.toString()).isEqualTo(3);
        assertThat(r.get("duplicates").asInt()).as(r.toString()).isEqualTo(2);
        assertThat(r.get("incomplete").asInt()).as(r.toString()).isEqualTo(2);
        assertThat(new java.math.BigDecimal(r.get("abandonmentRate").asString())).isEqualByComparingTo("0.375");
        assertThat(new java.math.BigDecimal(r.get("coverage").asString())).isEqualByComparingTo("0.8");

        // The ledger itself refuses a wait with no end, or one that ends before it starts: they never count.
        JsonNode bad = agentOk(201, "POST", "/loss-prevention/events", Map.of("events", List.of(
                seen("vision.dwell", "15:00:00", "observed", Map.of("class", "person", "startedAt", at("14:58:00"))),
                seen("vision.dwell", "15:10:00", "observed", Map.of("class", "person", "startedAt", at("15:10:00"),
                        "endedAt", at("15:09:00"))))));
        assertThat(bad.get("rejected").asInt()).as(bad.toString()).isEqualTo(2);
        // Sending everything again changes nothing: the ledger answers duplicates.
        JsonNode again = agentOk(201, "POST", "/loss-prevention/events", Map.of("events", waits));
        assertThat(again.get("duplicates").asInt()).isEqualTo(waits.size());
        assertThat(row().toString()).isEqualTo(r.toString());
    }
}
