package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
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
 * AI-5 (ADR-S102): service times per station (P50/P90), the branch comparison, staffing withheld on thin history,
 * the rule-built briefing, and the permission on every route.
 */
class LpOperationsIT extends ApiTestSupport {

    final String tag = UUID.randomUUID().toString().substring(0, 8);
    // Own day window: LP ITs share DEMO's first branch, so windows must not overlap (docs/TESTING.md).
    final LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(310 + (long) (Math.random() * 60));

    String branch() {
        return jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY id"
                + " LIMIT 1").param(demoOrg).query(String.class).single();
    }

    Map<String, Object> event(String type, String id, String time, String level, Map<String, Object> ids,
            Map<String, Object> payload) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventId", UUID.randomUUID().toString());
        e.put("source", "ai5-" + tag);
        e.put("sourceEventId", id);
        e.put("branchId", branch());
        e.put("actorId", "cashier-" + tag);
        e.put("businessDate", day.toString());
        e.put("occurredAt", day + "T" + time + "Z");
        e.put("schemaVersion", 1);
        e.put("type", type);
        e.putAll(ids);
        e.put("payload", payload);
        e.put("evidenceLevel", level);
        e.put("evidenceSource", "ticket".equals(level) ? "kds" : "pos");
        e.put("observationStatus", "observed");
        return e;
    }

    @Test
    @DisplayName("service times, branches, staffing (insufficient data), briefing; lp:view on every route")
    void operations() {
        String station = "grill-" + tag;
        List<Map<String, Object>> events = new ArrayList<>();
        // Ticket 1 prepared after 300 s, ticket 2 after 600 s.
        for (int[] t : new int[][] {{1, 5}, {2, 10}}) {
            String ticket = "t" + t[0] + "-" + tag;
            events.add(event("kitchen.ticket_created", ticket + "-c", "10:0" + t[0] + ":00", "ticket",
                    Map.of("ticketId", ticket), Map.of("station", station)));
            events.add(event("kitchen.stage", ticket + "-p", String.format("10:%02d:00", t[0] + t[1]), "ticket",
                    Map.of("ticketId", ticket), Map.of("stage", "prepared", "station", station)));
        }
        for (int i = 0; i < 4; i++) {
            events.add(event("sale.completed", "s" + i, "12:0" + i + ":00", "order", Map.of("transactionId", "tx-" + i
                    + tag), Map.of("total", "25.00")));
        }
        events.add(event("sale.line_voided", "v1", "12:30:00", "item", Map.of("lineId", "l1-" + tag, "orderId",
                "o1-" + tag), Map.of("quantity", "1", "firedQuantity", "0", "amount", "5")));
        JsonNode r = ok(201, "POST", "/loss-prevention/events", Map.of("events", events));
        assertThat(r.get("accepted").asInt()).as(r.toString()).isEqualTo(events.size());
        String q = "?from=" + day + "&to=" + day + "&branchId=" + branch();

        JsonNode times = ok(200, "GET", "/loss-prevention/operations/service-times" + q, null);
        JsonNode whole = null;
        for (JsonNode row : times.get("rows")) {
            if (station.equals(row.get("station").asString()) && row.get("hour").isNull()) {
                whole = row;
            }
        }
        assertThat(whole).as(times.toString()).isNotNull();
        assertThat(whole.get("tickets").asInt()).isEqualTo(2);
        assertThat(new BigDecimal(whole.get("prepP50Seconds").asString())).isEqualByComparingTo("450");
        assertThat(new BigDecimal(whole.get("prepP90Seconds").asString())).isEqualByComparingTo("570");

        JsonNode branches = ok(200, "GET", "/loss-prevention/operations/branches?from=" + day + "&to=" + day, null);
        JsonNode mine = null;
        for (JsonNode row : branches.get("rows")) {
            if (branch().equals(row.get("branchId").asString())) {
                mine = row;
            }
        }
        assertThat(mine).isNotNull();
        assertThat(mine.get("sales").asInt()).isGreaterThanOrEqualTo(4);

        JsonNode staffing = ok(200, "GET", "/loss-prevention/operations/staffing" + q, null);
        assertThat(staffing.get("status").asString()).isEqualTo("insufficient_data");
        staffing.get("rows").forEach(row -> assertThat(row.get("advice").isNull()).isTrue());

        assertThat(ok(200, "GET", "/loss-prevention/operations/abandonment" + q, null).get("abandonMinutes").asInt())
                .isEqualTo(5);

        JsonNode brief = ok(200, "GET", "/loss-prevention/operations/briefing?date=" + day + "&branchId=" + branch(),
                null);
        assertThat(brief.get("items").findValuesAsString("kind")).contains("sales", "kitchen");
        assertThat(brief.toString()).doesNotContain("cashier-" + tag);
        assertThat(as("GET", "/loss-prevention/operations/briefing?date=yesterday", null).status()).isEqualTo(400);

        String none = tokenHolding(Permissions.ALERTS__READ);
        for (String path : List.of("service-times", "abandonment", "staffing", "branches", "briefing")) {
            assertThat(call("GET", "/loss-prevention/operations/" + path, null, none).status()).as(path)
                    .isEqualTo(403);
        }
    }
}
