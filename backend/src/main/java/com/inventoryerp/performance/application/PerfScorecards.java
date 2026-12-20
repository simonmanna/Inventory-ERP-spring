package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.approvals.ApprovalHubService.Concerning;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.application.KpiMath.Weighted;
import com.inventoryerp.performance.application.PerfAccess.Condition;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiUnit;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Reads scorecards for the screens: lists, one scorecard with its goals, evaluations and history, the company view. */
@Component
class PerfScorecards {

    static final Set<String> LIVE = Set.of("active", "review");
    /** While a target can still be compared with the sales target or budget it was copied from (LIF-11). */
    private static final Set<String> UNFINISHED = Set.of("draft", "submitted", "active", "review");

    /** The scorecard {@code s} with its names; {@code leftOn} is the last working day of an employee who left. */
    static final String NAMES = """
            SELECT s.*, CASE s.level WHEN 'company' THEN o.name WHEN 'department' THEN d.name WHEN 'team' THEN t.name
                                     ELSE %s END AS "ownerName", company_day(e."terminationDate") AS "leftOn",
                   COALESCE(d.code, t.code, e."employeeCode") AS "ownerCode",
                   COALESCE(s."departmentId", t."departmentId", l."departmentId", e."departmentId") AS "ownerDepartmentId",
                   od.name AS "departmentName", %s AS "responsibleName", r."userId" AS "responsibleUserId"
              FROM "PerfScorecard" s
              JOIN "Organization" o ON o.id = s."organizationId"
              LEFT JOIN "HrDepartment" d ON d.id = s."departmentId"
              LEFT JOIN "HrTeam" t ON t.id = s."teamId"
              LEFT JOIN "HrEmployee" l ON l.id = t."leaderId"
              LEFT JOIN "HrEmployee" e ON e.id = s."employeeId"
              LEFT JOIN "HrDepartment" od ON od.id = COALESCE(t."departmentId", l."departmentId", e."departmentId")
              LEFT JOIN "HrEmployee" r ON r.id = s."responsibleId\"
            """.formatted(PerfAccess.name("e"), PerfAccess.name("r"));

    private static final String COUNTS = """
            SELECT x.*, g.goals, g.ahead, g."onTrack", g."atRisk", g.behind, g."noData", g.met, g.missed, g.failed
              FROM (%s) x
              LEFT JOIN LATERAL (
                   SELECT count(*) AS goals, count(*) FILTER (WHERE progress = 'ahead') AS ahead,
                          count(*) FILTER (WHERE progress = 'on_track') AS "onTrack",
                          count(*) FILTER (WHERE progress = 'at_risk') AS "atRisk",
                          count(*) FILTER (WHERE progress = 'behind') AS behind,
                          count(*) FILTER (WHERE progress = 'no_data') AS "noData",
                          count(*) FILTER (WHERE round(achievement, 1) >= 100) AS met,
                          count(*) FILTER (WHERE round(achievement, 1) < 100) AS missed,
                          count(*) FILTER (WHERE "failedAt" IS NOT NULL) AS failed
                     FROM "PerfGoal" WHERE "scorecardId" = x.id AND state = 'active') g ON true
            """;

    private static final String ORDER = " ORDER BY x.\"startDate\" DESC, array_position(ARRAY['company', 'department',"
            + " 'team', 'employee'], x.level), x.\"ownerName\", x.\"periodType\", x.id";

    /** The filters of the list; every one may be null. */
    record Filter(String periodType, LocalDate startDate, String level, String ownerId, String departmentId,
            String status, String search) {}

    private final PerfDb db;
    private final PerfAccess access;
    private final PerfComparisons comparisons;
    private final PerfEvaluations evaluations;
    private final PerfActions actions;
    private final PerfGoals planned;
    private final PerfTargets targets;
    private final PerfKpiSources sources;
    private final PerfKpiService kpis;
    private final PerfSetup setup;

    PerfScorecards(PerfDb db, PerfAccess access, PerfComparisons comparisons, PerfEvaluations evaluations,
            PerfActions actions, PerfGoals planned, PerfTargets targets, PerfKpiSources sources, PerfKpiService kpis,
            PerfSetup setup) {
        this.db = db;
        this.access = access;
        this.comparisons = comparisons;
        this.evaluations = evaluations;
        this.actions = actions;
        this.planned = planned;
        this.targets = targets;
        this.sources = sources;
        this.kpis = kpis;
        this.setup = setup;
    }

    // ---- one scorecard ---------------------------------------------------------------------------------------------

    /** The row with its names, or 404 when it does not exist for this viewer (SEC-3). */
    Map<String, Object> require(String id, Viewer viewer) {
        Condition c = access.visible(viewer);
        List<Object> params = new ArrayList<>(List.of(id, org()));
        params.addAll(c.params());
        Map<String, Object> row = db.row(NAMES + " WHERE s.id = ? AND s.\"organizationId\" = ? AND " + c.sql(),
                params.toArray());
        if (row == null) {
            throw ApiException.notFound("Scorecard not found");
        }
        return row;
    }

    /** The row without asking who looks at it: for the job and for decisions. Null when there is none. */
    Map<String, Object> find(String id) {
        return db.row(NAMES + " WHERE s.id = ? AND s.\"organizationId\" = ?", id, org());
    }

    /** Somebody who left during the period of their scorecard and whose last working day is over (LIF-8). */
    static boolean left(Map<String, Object> card) {
        LocalDate on = (LocalDate) card.get("leftOn");
        return on != null && on.isBefore(BusinessZone.today()) && on.isBefore((LocalDate) card.get("endDate"))
                && !on.isBefore((LocalDate) card.get("startDate"));
    }

    @Transactional(readOnly = true)
    Map<String, Object> detail(String id) {
        Viewer viewer = access.viewer();
        Map<String, Object> row = require(id, viewer);
        Set<String> deciding = access.approving().waiting();
        boolean early = early(row, viewer, deciding);
        Map<String, Object> out = json(row, viewer, deciding);
        out.put("expectations", row.get("expectations"));
        out.put("version", row.get("version"));
        out.put("targetVersion", row.get("targetVersion"));
        out.put("cancelReason", row.get("cancelReason"));
        out.put("lastDay", row.get("lastDay"));
        out.put("actionBelow", JsNumbers.js(setup.settings().actionBelow()));
        out.put("comparedWith", comparedWith(PerfFigures.period(row)));
        out.put("goals", goals(row, viewer, early));
        out.put("change", change(row));
        out.put("targets", targetHistory(id));
        out.put("evaluations", evaluations(row, viewer, early));
        out.put("correctiveActions", actions.ofScorecard(row, viewer));
        out.put("earlierActions", actions.earlier(row, viewer));
        out.put("approvals", approvalHistory(id, early));
        out.put("actions", actions(row, viewer, deciding));
        return out;
    }

    /** Sees an evaluation and its rating before they are final: people above the owner, and whoever decides (SEC-2). */
    private static boolean early(Map<String, Object> card, Viewer viewer, Set<String> deciding) {
        return viewer.above(card) || deciding.contains((String) card.get("id"));
    }

    /** The scorecards that wait for the reader's decision; not asked for somebody who sees everything anyway. */
    Set<String> deciding(Viewer viewer) {
        return viewer.seesAll() ? Set.of() : access.approving().waiting();
    }

    /** The rating is final, or the reader may see it before that. */
    static boolean rated(Map<String, Object> card, Viewer viewer, Set<String> deciding) {
        return "closed".equals(card.get("status")) || early(card, viewer, deciding);
    }

    /** What every list and the detail say about a scorecard. */
    private static Map<String, Object> json(Map<String, Object> r, Viewer viewer, Set<String> deciding) {
        boolean rated = rated(r, viewer, deciding);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.get("id"));
        out.put("level", r.get("level"));
        out.put("owner", Obj.of("id", r.get("ownerId"), "code", r.get("ownerCode"), "name", r.get("ownerName")));
        out.put("department", "department".equals(r.get("level")) ? r.get("ownerName") : r.get("departmentName"));
        out.put("periodType", r.get("periodType"));
        out.put("startDate", r.get("startDate"));
        out.put("endDate", r.get("endDate"));
        out.put("status", r.get("status"));
        out.put("responsible", person(r.get("responsibleId"), r.get("responsibleName")));
        out.put("setAfterPeriod", r.get("setAfterPeriod"));
        out.put("requestId", r.get("requestId"));
        out.put("requestKind", r.get("requestKind"));
        out.put("overall", JsNumbers.js(dec(r.get("overall"))));
        out.put("basis", JsNumbers.js(dec(r.get("basis"))));
        out.put("rating", rated ? r.get("rating") : null);
        out.put("ratingScore", rated ? r.get("ratingScore") : null);
        out.put("figuresTo", r.get("figuresTo"));
        out.put("figuresAt", r.get("figuresAt"));
        for (String k : List.of("goals", "ahead", "onTrack", "atRisk", "behind", "noData", "met", "missed", "failed")) {
            if (r.containsKey(k)) {
                out.put(k, r.get(k));
            }
        }
        return out;
    }

    static Map<String, Object> person(Object id, Object name) {
        return id == null ? null : Obj.of("id", id, "name", name);
    }

    // ---- goals -----------------------------------------------------------------------------------------------------

    private List<Map<String, Object>> goals(Map<String, Object> card, Viewer viewer, boolean early) {
        List<Map<String, Object>> rows = db.rows("SELECT g.*, k.code, " + PerfAccess.NAME + " AS \"kpiOwnerName\""
                + " FROM \"PerfGoal\" g JOIN \"PerfKpi\" k ON k.id = g.\"kpiId\" LEFT JOIN \"HrEmployee\" e ON e.id ="
                + " g.\"kpiOwnerId\" WHERE g.\"scorecardId\" = ? AND g.\"organizationId\" = ? AND g.state = 'active'"
                + " ORDER BY g.\"sortOrder\", g.id", card.get("id"), org());
        Map<String, Map<String, Map<String, Object>>> earlier = comparisons.of((String) card.get("id"));
        boolean over = ((LocalDate) card.get("endDate")).isBefore(BusinessZone.today());
        boolean approved = ((Number) card.get("targetVersion")).intValue() > 0;
        boolean manages = viewer.manages(card);
        Map<Object, List<Map<String, Object>>> below = early ? handedDown(rows, viewer) : Map.of();
        Map<Object, Map<String, Object>> above = above(rows, viewer);
        return rows.stream().map(g -> {
            Map<String, Object> out = goal(g, card);
            out.put("rollUp", g.get("rollUp"));
            out.put("source", manages && UNFINISHED.contains(card.get("status")) ? targets.json(g, card) : null);
            out.put("handedDownFrom", above.get(g.get("parentGoalId")));
            out.put("handedDown", handedDown(g, below.get(g.get("id"))));
            out.put("canHandDown", manages && PLANNED.contains(card.get("status")) && planned.canHandDown(g, card));
            out.put("comparison", approved || mayRead((String) g.get("sourceKey")) ? PerfComparisons.json(
                    earlier.getOrDefault(g.get("id"), Map.of()), KpiMethod.of((String) g.get("method")),
                    KpiUnit.of((String) g.get("unit")), dec(g.get("actual")), over) : null);
            return out;
        }).toList();
    }

    // ---- handed down (LIF-10) --------------------------------------------------------------------------------------

    private static final Set<String> PLANNED = Set.of("draft", "submitted", "active");

    /** The goals of the level below that were handed down from these, by the goal above. */
    private Map<Object, List<Map<String, Object>>> handedDown(List<Map<String, Object>> goals, Viewer viewer) {
        List<Map<String, Object>> rows = db.rows("SELECT g.\"parentGoalId\", g.target, g.actual, g.achievement, g.progress,"
                + " x.id AS \"scorecardId\", x.level, x.\"ownerName\", x.status FROM \"PerfGoal\" g JOIN (" + NAMES
                + " WHERE s.\"organizationId\" = ? AND s.status <> 'cancelled') x ON x.id = g.\"scorecardId\" WHERE"
                + " g.\"parentGoalId\" = ANY(?) AND g.state = 'active' ORDER BY array_position(ARRAY['department', 'team',"
                + " 'employee'], x.level), x.\"ownerName\", x.id", org(), goals.stream().map(g -> g.get("id")).toList());
        Set<String> opens = access.opens(rows.stream().map(r -> r.get("scorecardId")).distinct().toList(), viewer);
        Map<Object, List<Map<String, Object>>> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            boolean open = opens.contains((String) r.get("scorecardId"));
            out.computeIfAbsent(r.get("parentGoalId"), k -> new ArrayList<>()).add(Obj.of("scorecardId", open ? r.get(
                    "scorecardId") : null, "level", r.get("level"), "owner", r.get("ownerName"), "status", r.get("status"),
                    "target", r.get("target"), "actual", open ? r.get("actual") : null, "achievement", open ? KpiMath.round(
                            dec(r.get("achievement"))) : null, "progress", open ? r.get("progress") : null));
        }
        return out;
    }

    /** How much was handed down, "450 of 500"; averages and ratios do not add up, so they have no total. */
    private static Map<String, Object> handedDown(Map<String, Object> goal, List<Map<String, Object>> below) {
        if (below == null) {
            return null;
        }
        boolean adds = !Set.of(KpiMethod.AVERAGE, KpiMethod.RATIO).contains(KpiMethod.of((String) goal.get("method")));
        BigDecimal total = below.stream().map(b -> dec(b.get("target"))).filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal target = dec(goal.get("target"));
        return Obj.of("total", adds ? JsNumbers.js(total) : null, "gap", adds && target != null ? JsNumbers.js(target.subtract(
                total)) : null, "owners", below.stream().map(PerfDb::json).toList());
    }

    /** Whose goal each of these was handed down from, by the goal above. */
    private Map<Object, Map<String, Object>> above(List<Map<String, Object>> goals, Viewer viewer) {
        List<Object> parents = goals.stream().map(g -> g.get("parentGoalId")).filter(java.util.Objects::nonNull).toList();
        Map<Object, Map<String, Object>> out = new HashMap<>();
        if (parents.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> rows = db.rows("SELECT g.id AS \"goalId\", x.id, x.level, x.\"ownerName\" FROM \"PerfGoal\" g"
                + " JOIN (" + NAMES + " WHERE s.\"organizationId\" = ?) x ON x.id = g.\"scorecardId\" WHERE g.id = ANY(?)",
                org(), parents);
        Set<String> opens = access.opens(rows.stream().map(r -> r.get("id")).distinct().toList(), viewer);
        rows.forEach(r -> out.put(r.get("goalId"), Obj.of("scorecardId", opens.contains((String) r.get("id")) ? r.get("id")
                : null, "level", r.get("level"), "owner", r.get("ownerName"))));
        return out;
    }

    // ---- evaluations -----------------------------------------------------------------------------------------------

    /**
     * Newest first. Until it is approved, the person concerned sees only their own comment of an evaluation, and team members
     * see nothing of it (SEC-2). Whose results were counted is for the people above.
     */
    private List<Map<String, Object>> evaluations(Map<String, Object> card, Viewer viewer, boolean early) {
        List<Map<String, Object>> all = evaluations.history((String) card.get("id"));
        if (early) {
            return all;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : all) {
            if (Set.of("approved", "reopened").contains(e.get("state"))) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> goals = (List<Map<String, Object>>) e.get("goals");
                goals.forEach(g -> g.remove("members"));
                out.add(e);
            } else if (viewer.employeeId() != null && viewer.employeeId().equals(card.get("responsibleId"))) {
                out.add(Obj.of("id", e.get("id"), "revision", e.get("revision"), "state", e.get("state"), "ownerComment",
                        e.get("ownerComment"), "ownerCommentAt", e.get("ownerCommentAt"), "ownerCommentBy",
                        e.get("ownerCommentBy"), "goals", List.of()));
            }
        }
        return out;
    }

    // ---- earlier figures -------------------------------------------------------------------------------------------

    /** SEC-5: until the targets are approved, a figure is shown only to people who may open its report. */
    private boolean mayRead(String sourceKey) {
        KpiDescriptor d = sources.find(sourceKey);
        return d == null || kpis.allowed(d);
    }

    /** The periods behind the three earlier figures (TRD-1). */
    private static Map<String, Object> comparedWith(PerfPeriod p) {
        return Obj.of("previous", days(p.previous()), "lastYear", days(p.lastYear()), "averageFrom", days(p.shift(-3)));
    }

    private static Map<String, Object> days(PerfPeriod p) {
        return Obj.of("start", p.start(), "end", p.end());
    }

    /**
     * The figure of every day a scorecard was calculated, for the charts. A period of more than a hundred days gives one
     * point a week and the last one.
     */
    Map<String, Object> progress(String id) {
        Map<String, Object> card = require(id, access.viewer());
        PerfPeriod period = PerfFigures.period(card);
        List<Map<String, Object>> goals = db.rows("SELECT * FROM \"PerfGoal\" WHERE \"scorecardId\" = ? AND"
                + " \"organizationId\" = ? AND state = 'active' ORDER BY \"sortOrder\", id", id, org());
        Map<String, List<Map<String, Object>>> values = new LinkedHashMap<>();
        db.rows("SELECT v.* FROM \"PerfGoalValue\" v JOIN \"PerfGoal\" g ON g.id = v.\"goalId\" WHERE g.\"scorecardId\" = ?"
                + " AND v.\"organizationId\" = ? AND g.state = 'active' AND (? OR extract(isodow FROM v.date) = 7 OR v.date ="
                + " g.\"figuresTo\") ORDER BY v.date", id, org(), period.days() <= 100).forEach(v -> values.computeIfAbsent(
                        (String) v.get("goalId"), k -> new ArrayList<>()).add(v));
        return Obj.of("overall", overallByDay(goals, values), "goals", goals.stream().map(g -> {
            KpiMethod method = KpiMethod.of((String) g.get("method"));
            KpiUnit unit = KpiUnit.of((String) g.get("unit"));
            BigDecimal target = dec(g.get("target"));
            return Obj.of("id", g.get("id"), "name", g.get("name"), "unit", g.get("unit"), "unitLabel", g.get("unitLabel"),
                    "lowerIsBetter", g.get("lowerIsBetter"), "target", JsNumbers.js(target), "points", values.getOrDefault(
                            (String) g.get("id"), List.of()).stream().map(v -> Obj.of("date", v.get("date"), "actual",
                                    JsNumbers.js(dec(v.get("actual"))), "achievement", JsNumbers.js(KpiMath.round(dec(
                                            v.get("achievement")))), "expected", JsNumbers.js(KpiMath.expected(method, unit, target,
                                                    period.completedDays(((LocalDate) v.get("date")).plusDays(1)),
                                                    period.days())))).toList());
        }).toList());
    }

    /** The overall result as it was on each of these days, with the weights of today. */
    private List<Map<String, Object>> overallByDay(List<Map<String, Object>> goals,
            Map<String, List<Map<String, Object>>> values) {
        BigDecimal cap = setup.settings().achievementCap();
        TreeSet<LocalDate> days = new TreeSet<>();
        values.values().forEach(l -> l.forEach(v -> days.add((LocalDate) v.get("date"))));
        Map<String, BigDecimal> latest = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalDate day : days) {
            values.forEach((goal, l) -> l.stream().filter(v -> day.equals(v.get("date"))).findFirst()
                    .ifPresent(v -> latest.put(goal, dec(v.get("achievement")))));
            out.add(Obj.of("date", day, "overall", JsNumbers.js(KpiMath.overall(goals.stream().map(g -> new Weighted(dec(
                    g.get("weight")), latest.get((String) g.get("id")))).toList(), cap).percent())));
        }
        return out;
    }

    /** One goal with its figure, the part of the target expected by then, and both variances (CAL-9, CAL-12). */
    static Map<String, Object> goal(Map<String, Object> g, Map<String, Object> card) {
        boolean lower = Boolean.TRUE.equals(g.get("lowerIsBetter"));
        BigDecimal target = dec(g.get("target"));
        BigDecimal actual = dec(g.get("actual"));
        BigDecimal variance = KpiMath.variance(target, actual);
        Instant at = (Instant) g.get("figuresAt");
        PerfPeriod period = PerfFigures.period(card);
        BigDecimal expected = at == null ? null : KpiMath.expected(KpiMethod.of((String) g.get("method")),
                KpiUnit.of((String) g.get("unit")), target, period.completedDays(BusinessZone.day(at)), period.days());
        BigDecimal ahead = KpiMath.variance(expected, actual);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", g.get("id"));
        out.put("kpiId", g.get("kpiId"));
        out.put("code", g.get("code"));
        out.put("name", g.get("name"));
        out.put("automatic", g.get("sourceKey") != null);
        out.put("method", g.get("method"));
        out.put("unit", g.get("unit"));
        out.put("unitLabel", g.get("unitLabel"));
        out.put("lowerIsBetter", lower);
        out.put("kpiOwner", person(g.get("kpiOwnerId"), g.get("kpiOwnerName")));
        out.put("scope", g.get("scope"));
        Map<String, String> names = PerfGoals.strings(g.get("filterNames"));
        out.put("filters", PerfGoals.strings(g.get("filters")).entrySet().stream().map(e -> Obj.of("key", e.getKey(),
                "id", e.getValue(), "name", names.get(e.getKey()))).toList());
        out.put("expectation", g.get("expectation"));
        out.put("target", JsNumbers.js(target));
        out.put("weight", JsNumbers.js(dec(g.get("weight"))));
        out.put("part", JsNumbers.js(dec(g.get("part"))));
        out.put("whole", JsNumbers.js(dec(g.get("whole"))));
        out.put("actual", JsNumbers.js(actual));
        out.put("achievement", JsNumbers.js(KpiMath.round(dec(g.get("achievement")))));
        out.put("variance", JsNumbers.js(variance));
        out.put("favourable", KpiMath.favourable(variance, lower));
        out.put("expected", JsNumbers.js(expected));
        out.put("expectedVariance", JsNumbers.js(ahead));
        out.put("expectedFavourable", KpiMath.favourable(ahead, lower));
        out.put("progress", g.get("progress"));
        out.put("detail", g.get("detail"));
        out.put("figuresTo", g.get("figuresTo"));
        out.put("figuresAt", at);
        out.put("failedAt", g.get("failedAt"));
        return out;
    }

    // ---- target versions and approvals -----------------------------------------------------------------------------

    /** The target change that waits for a decision, beside the targets in force; null without one. */
    private Map<String, Object> change(Map<String, Object> card) {
        if (!"target_change".equals(card.get("requestKind"))) {
            return null;
        }
        List<Map<String, Object>> rows = db.rows("SELECT t.*, g.name, g.unit, g.\"unitLabel\", g.state AS \"goalState\","
                + " g.scope, g.\"filterNames\", g.target AS \"targetNow\", g.weight AS \"weightNow\" FROM"
                + " \"PerfGoalTarget\" t JOIN \"PerfGoal\" g ON g.id = t.\"goalId\" WHERE t.\"scorecardId\" = ? AND"
                + " t.version = ? AND t.\"organizationId\" = ? ORDER BY g.\"sortOrder\", g.id", card.get("id"),
                card.get("proposedVersion"), org());
        return Obj.of("version", card.get("proposedVersion"), "reason", rows.isEmpty() ? null
                : rows.getFirst().get("reason"), "goals", rows.stream().map(r -> {
                    boolean isNew = "proposed".equals(r.get("goalState"));
                    return Obj.of("goalId", r.get("goalId"), "name", r.get("name"), "unit", r.get("unit"), "unitLabel",
                            r.get("unitLabel"), "isNew", isNew, "removed", r.get("target") == null, "targetNow",
                            isNew ? null : JsNumbers.js(dec(r.get("targetNow"))), "weightNow",
                            isNew ? null : JsNumbers.js(dec(r.get("weightNow"))), "target",
                            JsNumbers.js(dec(r.get("target"))), "weight", JsNumbers.js(dec(r.get("weight"))));
                }).toList());
    }

    /** Every version of the targets, newest first, with who, when and why (LIF-3). */
    private List<Map<String, Object>> targetHistory(String scorecardId) {
        Map<Object, Map<String, Object>> versions = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT t.*, g.name, g.unit, g.\"unitLabel\", " + user("u")
                + " AS \"proposedByName\" FROM \"PerfGoalTarget\" t JOIN \"PerfGoal\" g ON g.id = t.\"goalId\" LEFT JOIN"
                + " \"User\" u ON u.id = t.\"proposedById\" WHERE t.\"scorecardId\" = ? AND t.\"organizationId\" = ?"
                + " ORDER BY t.version DESC, g.\"sortOrder\", g.id", scorecardId, org())) {
            Map<String, Object> v = versions.computeIfAbsent(r.get("version"), k -> Obj.of("version", k, "state",
                    r.get("state"), "reason", r.get("reason"), "proposedAt", r.get("proposedAt"), "proposedBy",
                    r.get("proposedByName"), "decidedAt", r.get("decidedAt"), "goals", new ArrayList<>()));
            @SuppressWarnings("unchecked")
            List<Object> goals = (List<Object>) v.get("goals");
            goals.add(Obj.of("goalId", r.get("goalId"), "name", r.get("name"), "unit", r.get("unit"), "unitLabel",
                    r.get("unitLabel"), "target", JsNumbers.js(dec(r.get("target"))), "weight",
                    JsNumbers.js(dec(r.get("weight")))));
        }
        return List.copyOf(versions.values());
    }

    static String user(String alias) {
        return "COALESCE(NULLIF(trim(concat_ws(' ', " + alias + ".\"firstName\", " + alias + ".\"lastName\")), ''), "
                + alias + ".email)";
    }

    /**
     * APR-11: who submitted, approved or rejected, when, for whom, and why; oldest first. {@code own}: it was a document of
     * their own (APR-4). What was said about an evaluation that was not approved stays with the people who worked on it.
     */
    private List<Map<String, Object>> approvalHistory(String scorecardId, boolean early) {
        Map<Object, Map<String, Object>> requests = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT r.id, r.\"entityType\", r.status::text AS status, r.\"createdAt\","
                + " r.\"decidedAt\", " + user("c") + " AS \"submittedBy\", d.id AS \"decisionId\", d.\"stepOrder\","
                + " d.status::text AS decision, d.comment, d.\"decidedAt\" AS \"stepAt\", " + user("a")
                + " AS \"decidedBy\", " + user("b") + " AS \"onBehalfOf\", d.\"approverId\" = r.\"createdById\" OR"
                + " d.\"approverId\" = ANY(string_to_array(r.snapshot->>'makerIds', ',')) AS own FROM"
                + " \"ApprovalRequest\" r LEFT JOIN \"User\" c"
                + " ON c.id = r.\"createdById\" LEFT JOIN \"ApprovalDecision\" d ON d.\"requestId\" = r.id LEFT JOIN"
                + " \"User\" a ON a.id = d.\"approverId\" LEFT JOIN \"User\" b ON b.id = d.\"onBehalfOfId\" WHERE"
                + " r.\"entityId\" = ? AND r.\"entityType\" = ANY(?) AND r.\"organizationId\" = ? AND (? OR"
                + " r.\"entityType\" <> ? OR r.status::text = 'approved') ORDER BY r.\"createdAt\", r.id, d.\"decidedAt\"",
                scorecardId, PerfApprovals.TYPES, org(), early, PerfApprovals.EVALUATION)) {
            Map<String, Object> request = requests.computeIfAbsent(r.get("id"), k -> Obj.of("id", k, "entityType",
                    r.get("entityType"), "status", r.get("status"), "submittedAt", r.get("createdAt"), "submittedBy",
                    r.get("submittedBy"), "decidedAt", r.get("decidedAt"), "decisions", new ArrayList<>()));
            if (r.get("decisionId") != null) {
                @SuppressWarnings("unchecked")
                List<Object> decisions = (List<Object>) request.get("decisions");
                decisions.add(Obj.of("step", r.get("stepOrder"), "decision", r.get("decision"), "comment",
                        r.get("comment"), "decidedAt", r.get("stepAt"), "decidedBy", r.get("decidedBy"), "onBehalfOf",
                        r.get("onBehalfOf"), "own", Boolean.TRUE.equals(r.get("own"))));
            }
        }
        return List.copyOf(requests.values());
    }

    // ---- what the viewer can do ------------------------------------------------------------------------------------

    /** The buttons of the screen: exactly what the service would accept from this viewer now (SEC-7). */
    private List<String> actions(Map<String, Object> card, Viewer viewer, Set<String> deciding) {
        String status = (String) card.get("status");
        boolean manages = viewer.manages(card);
        boolean waits = card.get("requestId") != null;
        List<String> out = new ArrayList<>();
        if (manages && "draft".equals(status)) {
            out.add("edit");
            out.add("submit");
            out.add(neverSubmitted(card) ? "delete" : "cancel");
        }
        if (manages && "submitted".equals(status)) {
            out.add("cancel");
        }
        if (manages && waits) {
            out.add("withdraw");
        }
        if (manages && "active".equals(status) && !waits) {
            out.add("change_targets");
        }
        if (manages && "active".equals(status) && "employee".equals(card.get("level")) && left(card)) {
            out.add("end_early");
        }
        if ("review".equals(status)) {
            if (manages) {
                out.add("evaluate");
            }
            if (viewer.employeeId() != null && viewer.employeeId().equals(card.get("responsibleId"))
                    && viewer.has(Permissions.PERFORMANCE__SELF)) {
                out.add("comment");
            }
        }
        if (LIVE.contains(status) || "closed".equals(status)) {
            out.add("refresh");
            if (viewer.has(Permissions.PERFORMANCE__APPROVE)) {
                out.add("closed".equals(status) ? "reopen" : "cancel");
            }
        }
        if (manages && card.get("approvedAt") != null && !"cancelled".equals(status)) {
            out.add("next_period");
            out.add("add_action");
        }
        if (waits && deciding.contains((String) card.get("id"))) {
            out.add("decide");
        }
        return out;
    }

    boolean neverSubmitted(Map<String, Object> card) {
        return !db.exists("SELECT 1 FROM \"ApprovalRequest\" WHERE \"entityId\" = ? AND \"entityType\" = ANY(?) AND"
                + " \"organizationId\" = ?", card.get("id"), PerfApprovals.TYPES, org());
    }

    // ---- lists -----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    PageResult<Map<String, Object>> list(Filter f, int page, int pageSize) {
        Viewer viewer = access.viewer();
        Query q = new Query(access.visible(viewer));
        q.add("s.\"periodType\" = ?", f.periodType());
        q.add("s.\"startDate\" = ?", f.startDate());
        q.add("s.level = ?", f.level());
        q.add("s.\"ownerId\" = ?", f.ownerId());
        q.add("COALESCE(s.\"departmentId\", t.\"departmentId\", l.\"departmentId\", e.\"departmentId\") = ?",
                f.departmentId());
        q.add("s.status = ANY(?)", f.status() == null ? null : List.of(f.status().split(",")));
        if (f.search() != null && !f.search().isBlank()) {
            String like = "%" + f.search().trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            q.add("(concat_ws(' ', d.name, d.code, t.name, t.code, e.\"firstName\", e.\"lastName\", e.\"employeeCode\")"
                    + " ILIKE ?)", like);
        }
        long total = db.count("SELECT count(*) FROM (" + NAMES + q.where() + ") x", q.params.toArray());
        return PageResult.of(rows(q, viewer, pageSize, (long) (page - 1) * pageSize), page, pageSize, total);
    }

    private List<Map<String, Object>> rows(Query q, Viewer viewer, int limit, long offset) {
        Set<String> deciding = deciding(viewer);
        List<Object> params = new ArrayList<>(q.params);
        params.add(limit);
        params.add(offset);
        return db.rows(COUNTS.formatted(NAMES + q.where()) + ORDER + " LIMIT ? OFFSET ?", params.toArray()).stream()
                .map(r -> json(r, viewer, deciding)).toList();
    }

    /** The conditions of one list, always with the company and with what the viewer may open. */
    private static final class Query {
        private final StringBuilder sql = new StringBuilder(" WHERE s.\"organizationId\" = ?");
        private final List<Object> params = new ArrayList<>(List.of(org()));

        Query(Condition visible) {
            sql.append(" AND ").append(visible.sql());
            params.addAll(visible.params());
        }

        /** A condition with one value; left out without the value. */
        void add(String condition, Object value) {
            if (value != null && !(value instanceof String s && s.isBlank())) {
                sql.append(" AND ").append(condition);
                params.add(value);
            }
        }

        String where() {
            return sql.toString();
        }
    }

    // ---- company view ----------------------------------------------------------------------------------------------

    /**
     * One period of the whole company, as far as the viewer may open it: the company, its departments and teams, and the
     * goals at risk or behind. Cancelled scorecards are left out.
     */
    @Transactional(readOnly = true)
    Map<String, Object> company(PerfPeriod period) {
        Viewer viewer = access.viewer();
        Query q = inPeriod(viewer, period);
        q.add("s.level <> ?", "employee");
        List<Map<String, Object>> rows = rows(q, viewer, 500, 0);
        Query all = inPeriod(viewer, period);
        List<Map<String, Object>> goals = db.rows("SELECT g.*, x.* FROM (SELECT s.id AS \"cardId\","
                + " s.status AS \"cardStatus\", s.level, s.\"ownerId\", s.\"periodType\", s.\"startDate\", s.\"endDate\","
                + " s.\"ownerName\" FROM (" + NAMES + all.where() + ") s WHERE s.status IN ('active', 'review')) x"
                + " JOIN \"PerfGoal\" g ON g.\"scorecardId\" = x.\"cardId\""
                + " AND g.state = 'active' AND g.progress IN ('at_risk', 'behind') ORDER BY g.progress DESC,"
                + " g.achievement NULLS LAST, x.\"ownerName\", g.id LIMIT 50", all.params.toArray());
        return Obj.of("period", period(period), "company", first(rows, "company"), "departments", of(rows, "department"),
                "teams", of(rows, "team"), "goals", goals.stream().map(g -> Obj.merge(Obj.of(
                        "scorecardId", g.get("cardId"), "cardStatus", g.get("cardStatus"), "level", g.get("level"),
                        "owner", g.get("ownerName")), goal(g, g))).toList(),
                "companyVisible", !viewer.limited(), "canManage", viewer.managesSomebody(), "overdueActions",
                actions.overdue(viewer));
    }

    private Query inPeriod(Viewer viewer, PerfPeriod period) {
        Query q = new Query(access.visible(viewer));
        q.add("s.\"periodType\" = ?", period.type().value());
        q.add("s.\"startDate\" = ?", period.start());
        q.add("s.status <> ?", "cancelled");
        return q;
    }

    static Map<String, Object> period(PerfPeriod p) {
        return Obj.of("type", p.type().value(), "start", p.start(), "end", p.end(), "label", p.label(), "days", p.days(),
                "completedDays", p.completedDays(BusinessZone.today()), "previous", p.previous().start(), "next",
                p.next().start());
    }

    private static List<Map<String, Object>> of(List<Map<String, Object>> rows, String level) {
        return rows.stream().filter(r -> level.equals(r.get("level"))).toList();
    }

    private static Map<String, Object> first(List<Map<String, Object>> rows, String level) {
        return of(rows, level).stream().findFirst().orElse(null);
    }

    // ---- my goals --------------------------------------------------------------------------------------------------

    /**
     * The page of one person: their own and their teams' scorecards that are not finished, the figures they type in, the
     * actions they have to do, the scorecards they prepare, and what waits for their decision.
     */
    @Transactional(readOnly = true)
    Map<String, Object> mine() {
        Viewer viewer = access.viewer();
        Concerning approving = access.approving();
        String me = viewer.employeeId();
        List<Map<String, Object>> own = List.of();
        List<Map<String, Object>> entries = List.of();
        if (me != null) {
            Query q = new Query(access.visible(viewer));
            q.sql.append(" AND (s.\"employeeId\" = ? OR s.\"responsibleId\" = ? OR EXISTS (SELECT 1 FROM \"HrTeamMember\" m"
                    + " WHERE m.\"teamId\" = s.\"teamId\" AND m.\"employeeId\" = ? AND COALESCE(m.\"startDate\","
                    + " s.\"startDate\") <= s.\"endDate\" AND COALESCE(m.\"endDate\", s.\"endDate\") >= s.\"startDate\"))"
                    + " AND (s.status IN ('active', 'review', 'evaluated') OR s.status = 'closed' AND s.\"endDate\" >="
                    + " company_today() - 100)");
            q.params.addAll(List.of(me, me, me));
            own = rows(q, viewer, 100, 0);
            entries = db.rows("""
                    SELECT g.id AS "goalId", g.name, g.method, g.unit, g."unitLabel", g.target, g.actual, g.part, g.whole,
                           s.id AS "scorecardId", s.level, s."ownerName", s."periodType", s."startDate", s."endDate",
                           last.date AS "lastDate"
                      FROM (%s WHERE s."organizationId" = ? AND s.status IN ('active', 'review')) s
                      JOIN "PerfGoal" g ON g."scorecardId" = s.id AND g.state = 'active' AND g."sourceKey" IS NULL
                           AND NOT g."rollUp"
                      LEFT JOIN LATERAL (SELECT max(e.date) AS date FROM "PerfEntry" e WHERE e."goalId" = g.id) last ON true
                     WHERE s."responsibleId" = ? OR g."kpiOwnerId" = ?
                     ORDER BY last.date NULLS FIRST, s."ownerName", g.name LIMIT 200""".formatted(NAMES), org(), me, me)
                    .stream().map(PerfDb::json).toList();
        }
        List<Map<String, Object>> prepared = List.of();
        if (viewer.managesSomebody()) {
            Query q = new Query(access.visible(viewer));
            q.sql.append(" AND s.status IN ('draft', 'submitted', 'active', 'review', 'evaluated') AND (s.\"employeeId\" ="
                    + " ANY(?) OR s.\"teamId\" = ANY(?) OR s.\"departmentId\" = ANY(?) OR s.level = 'company' AND ?)");
            q.params.addAll(List.of(viewer.people(), viewer.teams(), viewer.departments(), viewer.generalManager()));
            prepared = rows(q, viewer, 200, 0);
        }
        List<Map<String, Object>> decide = List.of();
        if (!approving.waiting().isEmpty()) {
            Query q = new Query(new Condition("s.id = ANY(?)", List.of(approving.waiting())));
            decide = rows(q, viewer, 100, 0);
        }
        return Obj.of("employee", me == null ? null : db.row("SELECT e.id, " + PerfAccess.NAME + " AS name FROM"
                + " \"HrEmployee\" e WHERE e.id = ? AND e.\"organizationId\" = ?", me, org()), "canManage",
                viewer.managesSomebody(), "scorecards", own, "entries", entries, "actions", actions.mine(viewer), "prepared",
                prepared, "decide", decide);
    }
}
