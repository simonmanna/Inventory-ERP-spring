package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.application.PerfAccess.Condition;
import com.inventoryerp.performance.application.PerfSetup.Settings;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Results over time (spec section 12): how the closed scorecards of an owner compare from period to period, and why goals
 * were missed. Only final results count, so every figure here is also on a closed scorecard that the reader may open.
 */
@Service
@Transactional(readOnly = true)
public class PerfTrendService {

    /** Periods shown when the caller names no number. */
    private static final Map<PerfPeriod.Type, Integer> PERIODS = Map.of(PerfPeriod.Type.WEEK, 12, PerfPeriod.Type.MONTH, 12,
            PerfPeriod.Type.QUARTER, 8, PerfPeriod.Type.YEAR, 5);

    private static final List<String> LEVELS = List.of("company", "department", "team", "employee");

    private static final String BY_LEVEL = "array_position(ARRAY['company', 'department', 'team', 'employee'], x.level),"
            + " x.\"ownerName\", x.\"ownerId\"";

    /** Missed: below the target, or without any figure. The same goals that need a reason (EVA-2, EVA-3). */
    static final String MISSED = "(r.achievement IS NULL OR round(r.achievement, 1) < 100)";

    /**
     * What to compare; everything may be null.
     *
     * @param day any day of the newest period; null ends with the last complete one
     * @param periods how many periods, the newest included
     */
    public record Filter(String periodType, LocalDate day, Integer periods, String level, String ownerId, String departmentId,
            String teamId, String kpiId) {}

    private final PerfDb db;
    private final PerfSetup setup;
    private final PerfAccess access;

    PerfTrendService(PerfDb db, PerfSetup setup, PerfAccess access) {
        this.db = db;
        this.setup = setup;
        this.access = access;
    }

    // ---- periods ---------------------------------------------------------------------------------------------------

    /** The periods in a row, the oldest first. */
    List<PerfPeriod> periods(Filter f) {
        PerfPeriod.Type type = PerfPeriod.Type.of(f.periodType() == null ? "month" : f.periodType());
        PerfPeriod last = PerfPeriod.containing(type, f.day() == null ? BusinessZone.today() : f.day(), setup.calendar());
        if (f.day() == null && !last.end().isBefore(BusinessZone.today())) {
            last = last.previous();
        }
        return ending(last, f.periods() == null ? PERIODS.get(type) : f.periods());
    }

    private static List<PerfPeriod> ending(PerfPeriod last, int count) {
        List<PerfPeriod> out = new ArrayList<>();
        for (int n = count - 1; n >= 0; n--) {
            out.add(last.shift(-n));
        }
        return out;
    }

    /**
     * Somebody who began lately has no results in the oldest periods: those are left out (B43). A gap between two results stays,
     * and so does the newest period.
     *
     * @param cards for each owner, what they have in every period; null where no scorecard is closed
     */
    private static int first(int periods, Stream<Object[]> cards) {
        return cards.mapToInt(row -> {
            int i = 0;
            while (i < row.length && row[i] == null) {
                i++;
            }
            return i;
        }).reduce(periods - 1, Math::min);
    }

    /** Where a scorecard belongs. It keeps its dates when the company moves the first day of its weeks or years. */
    private static int index(List<PerfPeriod> periods, Object start) {
        for (int i = 0; i < periods.size(); i++) {
            if (periods.get(i).contains((LocalDate) start)) {
                return i;
            }
        }
        return -1;
    }

    private static List<Map<String, Object>> json(List<PerfPeriod> periods) {
        return periods.stream().map(p -> Obj.of("startDate", p.start(), "endDate", p.end())).toList();
    }

    // ---- everybody -------------------------------------------------------------------------------------------------

    /** The closed scorecards {@code x} of these periods that the reader may open, with their approved evaluation {@code v}. */
    private Condition closed(PerfSelection chosen) {
        Condition visible = access.visible(access.viewer());
        Condition wanted = chosen.condition();
        List<Object> params = new ArrayList<>(List.of(org()));
        params.addAll(visible.params());
        params.addAll(wanted.params());
        return new Condition("(SELECT * FROM (" + PerfScorecards.NAMES + " WHERE s.\"organizationId\" = ? AND "
                + visible.sql() + " AND s.status = 'closed') s WHERE " + wanted.sql() + ") x JOIN \"PerfEvaluation\" v ON"
                + " v.\"scorecardId\" = x.id AND v.state = 'approved'", params);
    }

    private static PerfSelection selection(Filter f, List<PerfPeriod> periods) {
        return new PerfSelection(periods.getFirst().start(), periods.getLast().end(), periods.getFirst().type().value(),
                f.level(), f.ownerId(), f.departmentId(), f.teamId(), null);
    }

    private static PerfSelection everybody(List<PerfPeriod> periods) {
        return new PerfSelection(periods.getFirst().start(), periods.getLast().end(), periods.getFirst().type().value(), null,
                null, null, null, null);
    }

    private static String text(String v) {
        return v == null ? "" : v.trim();
    }

    /** One owner with the closed scorecard of every period. */
    private static final class Row {
        private final Map<String, Object> first;
        private final Map<String, Object>[] cards;
        private Map<String, Object> latest;

        @SuppressWarnings("unchecked")
        Row(Map<String, Object> first, int periods) {
            this.first = first;
            this.cards = new Map[periods];
        }
    }

    /**
     * Every owner with a closed scorecard in these periods, and the reasons of their missed goals (TRD-4 to TRD-6, TRD-8).
     * The company comes first, then departments, teams and employees.
     */
    public Map<String, Object> overview(Filter f) {
        List<PerfPeriod> asked = periods(f);
        Settings rules = setup.settings();
        Condition closed = closed(selection(f, asked));
        Map<List<Object>, Row> rows = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT x.id, x.level, x.\"ownerId\", x.\"ownerCode\", x.\"ownerName\","
                + " x.\"departmentName\", x.\"startDate\", x.\"endDate\", v.overall, v.rating, v.\"ratingScore\" FROM "
                + closed.sql() + " ORDER BY " + BY_LEVEL + ", x.\"startDate\"", closed.params().toArray())) {
            int i = index(asked, r.get("startDate"));
            if (i >= 0) {
                Row row = rows.computeIfAbsent(List.of(r.get("level"), r.get("ownerId")), k -> new Row(r, asked.size()));
                row.cards[i] = r;
                row.latest = r;
            }
        }
        int from = first(asked.size(), rows.values().stream().map(row -> row.cards));
        List<PerfPeriod> periods = asked.subList(from, asked.size());
        List<Map<String, Object>> owners = rows.values().stream().map(row -> {
            List<BigDecimal> results = overall(row.cards, from);
            Map<String, Object> last = row.latest;
            return Obj.merge(owner(row.first), Obj.of("results", results.stream().map(JsNumbers::js).toList(), "scorecardId",
                    last.get("id"), "startDate", last.get("startDate"), "endDate", last.get("endDate"), "rating", last.get(
                            "rating"), "ratingScore", last.get("ratingScore"), "trend", trend(results, rules).json()));
        }).toList();
        return Obj.merge(Obj.of("periodType", periods.getFirst().type().value(), "periods", json(periods), "rules", rules(rules),
                "owners", owners, "departments", departments(asked)), reasons(f, periods, closed));
    }

    /** The departments of everybody with a closed scorecard in these periods, whatever else is filtered: the choices. */
    private List<Map<String, Object>> departments(List<PerfPeriod> periods) {
        Condition all = closed(everybody(periods));
        return db.rows("SELECT DISTINCT d.id, d.name FROM " + all.sql() + " JOIN \"HrDepartment\" d ON d.id ="
                + " x.\"ownerDepartmentId\" ORDER BY d.name, d.id", all.params().toArray());
    }

    private static Map<String, Object> owner(Map<String, Object> r) {
        return Obj.of("level", r.get("level"), "owner", Obj.of("id", r.get("ownerId"), "code", r.get("ownerCode"), "name", r
                .get("ownerName")), "department", "department".equals(r.get("level")) ? r.get("ownerName") : r.get(
                        "departmentName"));
    }

    private static Map<String, Object> rules(Settings s) {
        return Obj.of("underPeriods", s.trendPeriods(), "points", JsNumbers.js(s.trendPoints()), "averaged",
                PerfTrend.AVERAGED);
    }

    // ---- why goals were missed (TRD-8) -----------------------------------------------------------------------------

    /**
     * The reasons of the missed goals, the most frequent first, with their number in each period and the KPIs they were
     * given for; and every KPI with a missed goal, to choose from.
     */
    private Map<String, Object> reasons(Filter f, List<PerfPeriod> periods, Condition closed) {
        Map<Object, Map<String, Object>> reasons = new LinkedHashMap<>();
        Map<Object, int[]> byPeriod = new HashMap<>();
        Map<Object, Map<Object, long[]>> byKpi = new HashMap<>();
        Map<Object, Object> kpiNames = new LinkedHashMap<>();
        Map<Object, long[]> kpis = new HashMap<>();
        long missed = 0;
        for (Map<String, Object> r : db.rows("SELECT q.id AS \"reasonId\", q.name AS reason, g.\"kpiId\", k.name AS kpi,"
                + " x.\"startDate\" FROM " + closed.sql() + " JOIN \"PerfGoalResult\" r ON r.\"evaluationId\" = v.id JOIN"
                + " \"PerfGoal\" g ON g.id = r.\"goalId\" JOIN \"PerfKpi\" k ON k.id = g.\"kpiId\" LEFT JOIN \"PerfReason\" q ON"
                + " q.id = r.\"reasonId\" WHERE " + MISSED + " ORDER BY k.name, q.name", closed.params().toArray())) {
            int i = index(periods, r.get("startDate"));
            if (i < 0) {
                continue;
            }
            kpiNames.put(r.get("kpiId"), r.get("kpi"));
            kpis.computeIfAbsent(r.get("kpiId"), k -> new long[1])[0]++;
            if (!text(f.kpiId()).isEmpty() && !f.kpiId().equals(r.get("kpiId"))) {
                continue;
            }
            missed++;
            if (r.get("reasonId") != null) {
                reasons.putIfAbsent(r.get("reasonId"), Obj.of("id", r.get("reasonId"), "name", r.get("reason")));
                byPeriod.computeIfAbsent(r.get("reasonId"), k -> new int[periods.size()])[i]++;
                byKpi.computeIfAbsent(r.get("reasonId"), k -> new HashMap<>()).computeIfAbsent(r.get("kpiId"),
                        k -> new long[1])[0]++;
            }
        }
        List<Map<String, Object>> ranked = reasons.values().stream().map(r -> {
            int[] counts = byPeriod.get(r.get("id"));
            return Obj.merge(r, Obj.of("count", (long) Arrays.stream(counts).sum(), "byPeriod", Arrays.stream(counts).boxed()
                    .toList(), "kpis", ranked(byKpi.get(r.get("id")), kpiNames)));
        }).sorted(Comparator.comparing((Map<String, Object> r) -> (Long) r.get("count")).reversed().thenComparing(r -> String
                .valueOf(r.get("name")))).toList();
        return Obj.of("missed", missed, "reasons", ranked, "kpis", ranked(kpis, kpiNames));
    }

    private static List<Map<String, Object>> ranked(Map<Object, long[]> counts, Map<Object, Object> names) {
        return counts.entrySet().stream().map(e -> Obj.of("id", e.getKey(), "name", names.get(e.getKey()), "count", e
                .getValue()[0])).sorted(Comparator.comparing((Map<String, Object> r) -> (Long) r.get("count")).reversed()
                        .thenComparing(r -> String.valueOf(r.get("name")))).toList();
    }

    // ---- one owner -------------------------------------------------------------------------------------------------

    /**
     * The closed scorecards of one owner side by side: the overall results, and every KPI with its target, figure and
     * achievement in each period. Two goals are one line only with the same KPI, scope and filters (TRD-7).
     */
    public Map<String, Object> ofOwner(Filter f) {
        if (!LEVELS.contains(text(f.level()))) {
            throw ApiException.badRequest("level must be one of: company, department, team, employee");
        }
        Condition visible = access.visible(access.viewer());
        List<Object> params = new ArrayList<>(List.of(org(), f.level(), "company".equals(f.level()) ? "company" : text(f
                .ownerId())));
        params.addAll(visible.params());
        Map<String, Object> who = db.row(PerfScorecards.NAMES + " WHERE s.\"organizationId\" = ? AND s.level = ? AND"
                + " s.\"ownerId\" = ? AND " + visible.sql() + " ORDER BY s.\"startDate\" DESC LIMIT 1", params.toArray());
        if (who == null) {
            throw ApiException.notFound("There is no scorecard of this owner that you can open");
        }
        List<PerfPeriod> asked = periods(f);
        Settings rules = setup.settings();
        Owner owner = owners(new PerfSelection(asked.getFirst().start(), asked.getLast().end(), asked.getFirst().type().value(),
                f.level(), (String) who.get("ownerId"), null, null, null), asked).values().stream().findFirst().orElseGet(
                        () -> new Owner(who, asked.size()));
        int from = first(asked.size(), Stream.<Object[]>of(owner.cards));
        return Obj.merge(owner(who), Obj.of("periodType", asked.getFirst().type().value(), "periods", json(asked.subList(from,
                asked.size())), "rules", rules(rules), "results", Arrays.asList(owner.cards).subList(from, asked.size()), "trend",
                trend(overall(owner.cards, from), rules).json(), "kpis", owner.kpis.values().stream().map(s -> s.json(rules, from))
                        .toList()));
    }

    /** The overall results of these scorecards from one period on. */
    private static List<BigDecimal> overall(Map<String, Object>[] cards, int from) {
        return Arrays.stream(cards).skip(from).map(c -> c == null ? null : dec(c.get("overall"))).toList();
    }

    private static PerfTrend trend(List<BigDecimal> results, Settings rules) {
        return PerfTrend.of(results, rules.trendPeriods(), rules.trendPoints());
    }

    /** One owner with the closed scorecard of every period and the KPIs on them. */
    private static final class Owner {
        private final Map<String, Object> who;
        private final Map<String, Object>[] cards;
        private final Map<List<Object>, Series> kpis = new LinkedHashMap<>();

        @SuppressWarnings("unchecked")
        Owner(Map<String, Object> who, int periods) {
            this.who = who;
            this.cards = new Map[periods];
        }
    }

    /** Everybody with a closed scorecard in these periods; the company first, then by level and name. */
    private Map<List<Object>, Owner> owners(PerfSelection chosen, List<PerfPeriod> periods) {
        Condition closed = closed(chosen);
        Map<List<Object>, Owner> out = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT x.id, x.level, x.\"ownerId\", x.\"ownerCode\", x.\"ownerName\","
                + " x.\"departmentName\", x.\"startDate\", v.overall, v.basis, v.rating, v.\"ratingScore\", g.\"kpiId\","
                + " g.name, g.method, g.unit, g.\"unitLabel\", g.\"lowerIsBetter\", g.scope, g.filters, g.\"filterNames\","
                + " r.target, r.weight, r.actual, r.achievement FROM " + closed.sql() + " JOIN \"PerfGoalResult\" r ON"
                + " r.\"evaluationId\" = v.id JOIN \"PerfGoal\" g ON g.id = r.\"goalId\" ORDER BY " + BY_LEVEL
                + ", x.\"startDate\" DESC, g.\"sortOrder\", g.id", closed.params().toArray())) {
            int i = index(periods, r.get("startDate"));
            if (i < 0) {
                continue;
            }
            Owner owner = out.computeIfAbsent(List.of(r.get("level"), r.get("ownerId")), k -> new Owner(r, periods.size()));
            if (owner.cards[i] == null) {
                owner.cards[i] = PerfDb.json(Obj.of("scorecardId", r.get("id"), "overall", r.get("overall"), "basis", r.get(
                        "basis"), "rating", r.get("rating"), "ratingScore", r.get("ratingScore")));
            }
            // newest first, so the names and units are those of the latest goal
            owner.kpis.computeIfAbsent(List.of(r.get("kpiId"), r.get("scope"), PerfGoals.strings(r.get("filters"))),
                    k -> new Series(r, periods.size())).points[i] = r;
        }
        return out;
    }

    // ---- as lines of a report --------------------------------------------------------------------------------------

    /** One line of the trend report: the overall result of an owner ({@code goal} is null), or one of their KPIs. */
    record Line(Map<String, Object> owner, Map<String, Object> goal, List<BigDecimal> results, PerfTrend trend) {}

    record Lines(List<PerfPeriod> periods, List<Line> lines) {}

    /** At most {@code count} periods that were over on {@code day}, for everybody the selection names. */
    Lines lines(String periodType, LocalDate day, int count, PerfSelection who, String kpiId) {
        PerfPeriod last = PerfPeriod.containing(PerfPeriod.Type.of(periodType), day, setup.calendar());
        if (last.end().isAfter(day)) {
            last = last.previous();
        }
        List<PerfPeriod> periods = ending(last, count);
        Settings rules = setup.settings();
        Collection<Owner> owners = owners(new PerfSelection(periods.getFirst().start(), last.end(), last.type().value(), who
                .level(), who.ownerId(), who.departmentId(), who.teamId(), who.employeeId()), periods).values();
        int from = first(periods.size(), owners.stream().map(o -> o.cards));
        List<Line> out = new ArrayList<>();
        for (Owner o : owners) {
            if (text(kpiId).isEmpty()) {
                List<BigDecimal> overall = overall(o.cards, from);
                out.add(new Line(o.who, null, overall, trend(overall, rules)));
            }
            o.kpis.values().stream().filter(s -> text(kpiId).isEmpty() || kpiId.equals(s.goal.get("kpiId"))).map(s -> new Line(
                    o.who, s.goal, s.achieved(from), trend(s.achieved(from), rules))).forEach(out::add);
        }
        return new Lines(periods.subList(from, periods.size()), out);
    }

    /** One KPI of one owner over the periods. */
    private static final class Series {
        private final Map<String, Object> goal;
        private final Map<String, Object>[] points;

        @SuppressWarnings("unchecked")
        Series(Map<String, Object> goal, int periods) {
            this.goal = goal;
            this.points = new Map[periods];
        }

        List<BigDecimal> achieved(int from) {
            return Arrays.stream(points).skip(from).map(p -> p == null ? null : KpiMath.round(dec(p.get("achievement")))).toList();
        }

        Map<String, Object> json(Settings rules, int from) {
            Map<String, String> names = PerfGoals.strings(goal.get("filterNames"));
            return Obj.of("kpiId", goal.get("kpiId"), "name", goal.get("name"), "method", goal.get("method"), "unit", goal.get(
                    "unit"), "unitLabel", goal.get("unitLabel"), "lowerIsBetter", goal.get("lowerIsBetter"), "scope", goal.get(
                            "scope"), "filters", PerfGoals.strings(goal.get("filters")).entrySet().stream().map(e -> Obj.of(
                                    "key", e.getKey(), "id", e.getValue(), "name", names.get(e.getKey()))).toList(), "points",
                    Arrays.stream(points).skip(from).map(Series::point).toList(), "trend", trend(achieved(from), rules).json());
        }

        private static Map<String, Object> point(Map<String, Object> p) {
            return p == null ? null : Obj.of("target", JsNumbers.js(dec(p.get("target"))), "actual", JsNumbers.js(dec(p.get(
                    "actual"))), "achievement", JsNumbers.js(KpiMath.round(dec(p.get("achievement")))), "weight", JsNumbers.js(
                            dec(p.get("weight"))));
        }
    }
}
