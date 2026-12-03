package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import com.inventoryerp.shared.web.ApiException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The dashboard and the reports. Every figure is a count of cases or a stated quantity; a confirmed variance is a
 * difference between records and a count, not a finding of loss or of anyone's conduct, and the report says so.
 */
@Service
public class LpReportService {

    public static final String DISCLAIMER = "A confirmed variance means the recorded and the physical quantities"
            + " differ. It is not a finding of financial loss or of misconduct. Exposure figures are estimates; each"
            + " is shown with the method used to calculate it.";

    /** How far back the freshness block looks for events, agents' heartbeats aside. */
    static final Duration FRESHNESS_LOOKBACK = Duration.ofDays(90);
    /** An event stored this long after it happened was back-filled (replayed or sent late), not seen live. */
    static final Duration BACKFILL_LAG = Duration.ofHours(6);
    /** A source whose stored events are mostly back-filled is treated as a replay (needs this many events). */
    static final int BACKFILL_MIN_EVENTS = 20;
    static final double BACKFILL_SHARE = 0.8;
    /** Last event less than this ago: live; less than {@link #RECENT}: recent; otherwise stale. */
    static final Duration LIVE = Duration.ofHours(1);
    static final Duration RECENT = Duration.ofHours(24);

    private final JdbcClient jdbc;
    private final LpScope scope;
    private final Set<String> replaySources;

    public LpReportService(JdbcClient jdbc, LpScope scope,
            @Value("${app.lossprevention.replay-sources:demo-pilot,krd-edge}") String replaySources) {
        this.jdbc = jdbc;
        this.scope = scope;
        this.replaySources = Arrays.stream(replaySources.split(",")).map(String::trim).filter(v -> !v.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** A period of business dates, both ends included. */
    record Period(LocalDate from, LocalDate to) {}

    /** The period of a query: the last 30 days unless from and to say otherwise. */
    static Period period(ReportQuery q) {
        LocalDate today = LocalDate.now(BusinessZone.get());
        LocalDate to = LpScope.has(q.to()) ? day(q.to(), "to") : today;
        LocalDate from = LpScope.has(q.from()) ? day(q.from(), "from") : to.minusDays(29);
        if (to.isBefore(from)) {
            throw ApiException.badRequest("to must not be before from");
        }
        return new Period(from, to);
    }

    private static LocalDate day(String v, String field) {
        LocalDate d = v.length() == 10 ? LpEventValidator.date(v) : null;
        if (d == null) {
            throw ApiException.badRequest(field + " must be an ISO date (YYYY-MM-DD)");
        }
        return d;
    }

    /** {@code WHERE} over {@code LpCase c} for a period of business dates and an optional branch. */
    private String where(Period p, String branchId, List<Object> params) {
        scope.assertBranch(branchId);
        StringBuilder w = new StringBuilder(scope.caseWhere("c", params))
                .append(" AND c.\"businessDate\" >= ? AND c.\"businessDate\" <= ?");
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        if (LpScope.has(branchId)) {
            w.append(" AND c.\"branchId\" = ?");
            params.add(branchId);
        }
        return w.toString();
    }

    private List<Map<String, Object>> group(String select, String where, List<Object> params, String tail) {
        return SqlRows.list(jdbc.sql("SELECT " + select + " FROM \"LpCase\" c" + where + " " + tail).params(params));
    }

    /** What is open now, and how many cases each of the last 30 days produced. */
    @Transactional(readOnly = true)
    public Map<String, Object> dashboard() {
        List<Object> params = new ArrayList<>();
        String open = scope.caseWhere("c", params) + " AND c.state <> 'closed'";
        Map<String, Object> totals = SqlRows.one(jdbc.sql("SELECT count(*) AS open, count(*) FILTER (WHERE c.state ="
                + " 'open') AS \"notStarted\", count(*) FILTER (WHERE c.state = 'reviewing') AS reviewing, count(*)"
                + " FILTER (WHERE c.state = 'escalated') AS escalated, count(*) FILTER (WHERE c.severity = 'critical')"
                + " AS critical, coalesce(sum(c.\"exposureAmount\"), 0) AS exposure, min(c.\"openedAt\") AS"
                + " \"oldestOpenedAt\" FROM \"LpCase\" c" + open).params(params));
        List<Object> trendParams = new ArrayList<>();
        String trendWhere = scope.caseWhere("c", trendParams) + " AND c.\"businessDate\" >= ?";
        trendParams.add(java.sql.Date.valueOf(LocalDate.now(BusinessZone.get()).minusDays(29)));
        return Obj.of("totals", totals,
                "byEngine", group("c.engine, count(*) AS cases", open, params, "GROUP BY c.engine ORDER BY cases DESC"),
                "bySeverity", group("c.severity, count(*) AS cases", open, params,
                        "GROUP BY c.severity ORDER BY cases DESC"),
                "byRule", group("c.\"ruleCode\", min(c.title) AS title, count(*) AS cases", open, params,
                        "GROUP BY c.\"ruleCode\" ORDER BY cases DESC"),
                "byBranch", branches(open, params),
                "trend", group("c.\"businessDate\" AS day, count(*) AS cases, count(*) FILTER (WHERE c.outcome ="
                        + " 'confirmed_variance') AS confirmed", trendWhere, trendParams,
                        "GROUP BY c.\"businessDate\" ORDER BY c.\"businessDate\""),
                "freshness", freshness(),
                "disclaimer", DISCLAIMER);
    }

    /**
     * Where the figures come from and how fresh they are (AI-0, ADR-S102): per ledger source the last event, how many
     * arrived in the last 24 hours and whether the source is a replay (a configured demo source, or one whose events
     * were mostly stored long after they happened); the edge agents' last heartbeat; the last reconciliation run. The
     * overview shows it so that a replayed demo or a silent till is never presented as live monitoring.
     */
    Map<String, Object> freshness() {
        Instant now = Instant.now();
        List<Object> params = new ArrayList<>();
        params.add(SqlRows.ts(now.minus(RECENT)));
        params.add(BACKFILL_LAG.toSeconds());
        String w = scope.where("e", params) + " AND e.\"occurredAt\" >= ?";
        params.add(SqlRows.ts(now.minus(FRESHNESS_LOOKBACK)));
        List<Map<String, Object>> sources = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT e.source, max(e.\"occurredAt\") AS"
                + " \"lastOccurredAt\", max(e.\"ingestedAt\") AS \"lastIngestedAt\", count(*) AS events, count(*)"
                + " FILTER (WHERE e.\"ingestedAt\" >= ?) AS \"ingested24h\", count(*) FILTER (WHERE"
                + " extract(epoch FROM (e.\"ingestedAt\" - e.\"occurredAt\")) > ?) AS backfilled FROM \"LpEvent\" e" + w
                + " GROUP BY e.source ORDER BY max(e.\"occurredAt\") DESC").params(params))) {
            String source = (String) r.get("source");
            long events = ((Number) r.get("events")).longValue();
            long backfilled = ((Number) r.get("backfilled")).longValue();
            boolean replay = replaySources.contains(source)
                    || (events >= BACKFILL_MIN_EVENTS && backfilled >= BACKFILL_SHARE * events);
            Instant last = (Instant) r.get("lastOccurredAt");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("source", source);
            row.put("kind", kind(source));
            row.put("replay", replay);
            row.put("status", replay ? "replay" : status(last, now));
            row.put("lastOccurredAt", last);
            row.put("lastIngestedAt", (Instant) r.get("lastIngestedAt"));
            row.put("events", events);
            row.put("ingested24h", ((Number) r.get("ingested24h")).longValue());
            row.put("backfilled", backfilled);
            sources.add(row);
        }
        List<Object> agentParams = new ArrayList<>();
        Map<String, Object> agents = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE a.status = 'active') AS"
                + " active, count(*) FILTER (WHERE a.status = 'active' AND a.health = 'online') AS online, max(a.\"lastHeartbeatAt\")"
                + " FILTER (WHERE a.status = 'active') AS \"lastHeartbeatAt\" FROM \"LpAgent\" a"
                + scope.where("a", agentParams)).params(agentParams));
        List<Object> runParams = new ArrayList<>();
        Map<String, Object> run = SqlRows.one(jdbc.sql("SELECT max(r.\"createdAt\") AS \"lastRunAt\" FROM \"LpReconRun\" r"
                + scope.where("r", runParams)).params(runParams));
        boolean anyLive = sources.stream().anyMatch(s -> !(Boolean) s.get("replay")
                && !"stale".equals(s.get("status")));
        boolean onlyReplay = !sources.isEmpty() && sources.stream().allMatch(s -> (Boolean) s.get("replay"));
        String state = sources.isEmpty() ? "no_data" : onlyReplay ? "replay_only" : anyLive ? "live" : "stale";
        return Obj.of("state", state, "message", message(state), "checkedAt", now,
                "sources", sources,
                "agents", Obj.of("active", ((Number) agents.get("active")).longValue(),
                        "online", ((Number) agents.get("online")).longValue(),
                        "lastHeartbeatAt", (Instant) agents.get("lastHeartbeatAt")),
                "lastRunAt", (Instant) run.get("lastRunAt"));
    }

    private static String kind(String source) {
        if (LpProjectionService.SOURCE.equals(source)) {
            return "pos";
        }
        return "edge-agent".equals(source) ? "edge" : "external";
    }

    static String status(Instant last, Instant now) {
        if (last == null) {
            return "stale";
        }
        Duration age = Duration.between(last, now);
        return age.compareTo(LIVE) <= 0 ? "live" : age.compareTo(RECENT) <= 0 ? "recent" : "stale";
    }

    private static String message(String state) {
        return switch (state) {
            case "no_data" -> "No events in the last 90 days: nothing is being recorded or observed yet.";
            case "replay_only" -> "Every event shown comes from a replay or demo source. Nothing here is from live"
                    + " trading or live cameras.";
            case "stale" -> "No source has reported in the last 24 hours. Check that tills and edge agents are"
                    + " online before relying on these figures.";
            default -> "At least one live source reported in the last 24 hours.";
        };
    }

    private List<Map<String, Object>> branches(String where, List<Object> params) {
        return SqlRows.list(jdbc.sql("SELECT c.\"branchId\", b.name AS \"branchName\", count(*) AS cases, count(*)"
                + " FILTER (WHERE c.outcome = 'confirmed_variance') AS confirmed FROM \"LpCase\" c LEFT JOIN \"Branch\""
                + " b ON b.id = c.\"branchId\"" + where + " GROUP BY c.\"branchId\", b.name ORDER BY cases DESC")
                .params(params));
    }

    private Map<String, Object> summary(Period p, String branchId) {
        List<Object> params = new ArrayList<>();
        String w = where(p, branchId, params);
        return SqlRows.one(jdbc.sql("SELECT count(*) AS generated, count(*) FILTER (WHERE c.\"reviewStartedAt\" IS NOT"
                + " NULL) AS reviewed, count(*) FILTER (WHERE c.state = 'closed') AS closed, count(*) FILTER (WHERE"
                + " c.state = 'closed' AND c.\"closedBy\" IS NULL) AS \"closedAutomatically\", count(*) FILTER (WHERE"
                + " c.outcome = 'explained') AS explained, count(*) FILTER (WHERE c.outcome = 'confirmed_variance') AS"
                + " \"confirmedVariance\", count(*) FILTER (WHERE c.outcome = 'false_alarm') AS \"falseAlarm\","
                + " count(*) FILTER (WHERE c.outcome = 'inconclusive') AS inconclusive, count(*) FILTER (WHERE c.state"
                + " = 'escalated') AS escalated, percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM"
                + " (c.\"reviewStartedAt\" - c.\"openedAt\")) / 3600.0) FILTER (WHERE c.\"reviewStartedAt\" IS NOT NULL)"
                + " AS \"medianHoursToReview\", percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM"
                + " (c.\"closedAt\" - c.\"openedAt\")) / 3600.0) FILTER (WHERE c.\"closedAt\" IS NOT NULL AND"
                + " c.\"closedBy\" IS NOT NULL) AS \"medianHoursToClose\" FROM \"LpCase\" c" + w).params(params));
    }

    /**
     * The owner's report for a period (default: the last 30 days): cases generated, reviewed and closed, outcomes,
     * where they came from, how fast they were handled, the previous period for comparison, and exposure per rule.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> performance(ReportQuery q) {
        Period p = period(q);
        long days = p.to().toEpochDay() - p.from().toEpochDay() + 1;
        Period before = new Period(p.from().minusDays(days), p.from().minusDays(1));
        List<Object> params = new ArrayList<>();
        String w = where(p, q.branchId(), params);
        return Obj.of("from", p.from(), "to", p.to(), "branchId", LpScope.has(q.branchId()) ? q.branchId() : null,
                "summary", summary(p, q.branchId()),
                "previous", Obj.of("from", before.from(), "to", before.to(), "summary",
                        summary(before, q.branchId())),
                "byEngine", group("c.engine, count(*) AS cases, count(*) FILTER (WHERE c.outcome ="
                        + " 'confirmed_variance') AS confirmed, count(*) FILTER (WHERE c.outcome = 'false_alarm') AS"
                        + " \"falseAlarm\"", w, params, "GROUP BY c.engine ORDER BY cases DESC"),
                "byRule", group("c.\"ruleCode\", min(c.title) AS title, count(*) AS cases, count(*) FILTER (WHERE"
                        + " c.outcome = 'confirmed_variance') AS confirmed, count(*) FILTER (WHERE c.outcome ="
                        + " 'false_alarm') AS \"falseAlarm\", coalesce(sum(c.\"exposureAmount\") FILTER (WHERE"
                        + " c.outcome IS DISTINCT FROM 'false_alarm' AND c.outcome IS DISTINCT FROM 'explained'), 0)"
                        + " AS exposure, min(c.\"exposureMethod\") AS \"exposureMethod\"", w, params,
                        "GROUP BY c.\"ruleCode\" ORDER BY cases DESC"),
                "byBranch", branches(w, params),
                "byCause", group("c.\"causeCode\", count(*) AS cases", w + " AND c.\"causeCode\" IS NOT NULL", params,
                        "GROUP BY c.\"causeCode\" ORDER BY cases DESC"),
                "disclaimer", DISCLAIMER);
    }

    /** Cases per person in a period. The caller's own cases are never part of it. */
    @Transactional(readOnly = true)
    public Map<String, Object> byCashier(ReportQuery q) {
        Period p = period(q);
        List<Object> params = new ArrayList<>();
        String w = where(p, q.branchId(), params) + " AND c.\"subjectType\" = 'actor' AND c.\"subjectId\" IS NOT NULL";
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT c.\"subjectId\", coalesce(nullif(trim("
                + "coalesce(u.\"firstName\", '') || ' ' || coalesce(u.\"lastName\", '')), ''), u.email) AS"
                + " \"subjectName\", count(*) AS cases, count(*) FILTER (WHERE c.state <> 'closed') AS open, count(*)"
                + " FILTER (WHERE c.outcome = 'confirmed_variance') AS confirmed, count(*) FILTER (WHERE c.outcome ="
                + " 'explained') AS explained, count(*) FILTER (WHERE c.outcome = 'false_alarm') AS \"falseAlarm\","
                + " array_agg(DISTINCT c.\"ruleCode\") AS rules, coalesce(sum(c.\"exposureAmount\") FILTER (WHERE"
                + " c.outcome IS DISTINCT FROM 'false_alarm' AND c.outcome IS DISTINCT FROM 'explained'), 0) AS"
                + " exposure FROM \"LpCase\" c LEFT JOIN \"User\" u ON u.id = c.\"subjectUserId\"" + w
                + " GROUP BY c.\"subjectId\", u.\"firstName\", u.\"lastName\", u.email ORDER BY cases DESC LIMIT 500")
                .params(params));
        return Obj.of("from", p.from(), "to", p.to(), "rows", rows, "disclaimer", DISCLAIMER);
    }

    /** Bottle-count variance per product in a period, from the count lines in the ledger. */
    @Transactional(readOnly = true)
    public Map<String, Object> barVariance(ReportQuery q) {
        Period p = period(q);
        scope.assertBranch(q.branchId());
        List<Object> params = new ArrayList<>();
        // The ledger keeps a missing branch as NULL; the scope helper compares with '' for the other tables.
        StringBuilder w = new StringBuilder(scope.where("e", params).replace("e.\"branchId\" = ANY",
                "coalesce(e.\"branchId\", '') = ANY"))
                .append(" AND e.type = ? AND e.\"businessDate\" >= ? AND e.\"businessDate\" <= ?");
        params.add(LpEventTypes.STOCK_COUNT_LINE);
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        if (LpScope.has(q.branchId())) {
            w.append(" AND e.\"branchId\" = ?");
            params.add(q.branchId());
        }
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT e.payload->>'productId' AS \"productId\","
                + " min(e.payload->>'productName') AS \"productName\", count(*) AS lines,"
                + " coalesce(sum((e.payload->>'varianceMl')::numeric), 0) AS \"varianceMl\","
                + " coalesce(sum((e.payload->>'varianceMl')::numeric) FILTER (WHERE (e.payload->>'varianceMl')::numeric"
                + " < 0), 0) AS \"shortageMl\", coalesce(sum((e.payload->>'soldMl')::numeric), 0) AS \"soldMl\","
                + " count(*) FILTER (WHERE e.payload->>'reasonCode' IS NULL OR e.payload->>'reasonCode' IN"
                + " ('unexplained', 'unrecorded_sale')) AS \"withoutCause\" FROM \"LpEvent\" e" + w
                + " GROUP BY e.payload->>'productId' ORDER BY \"shortageMl\" ASC LIMIT 500").params(params));
        return Obj.of("from", p.from(), "to", p.to(), "rows", rows, "disclaimer", DISCLAIMER);
    }
}
