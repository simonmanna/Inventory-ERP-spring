package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.modules.ModuleAccess;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.performance.application.PerfAccess.Condition;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.spi.PerformanceFacts;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** REP-1 to REP-5: the stored figures of every scorecard the reader may open, as rows with their names written out. */
@Component
@ConditionalOnProperty(name = {"app.modules.performance", "app.modules.hr"}, havingValue = "true")
@Transactional(readOnly = true)
class PerfReportFacts implements PerformanceFacts {

    private static final List<String> PERMISSIONS = List.of(Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
            Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE);

    private static final Map<String, String> DIRECTIONS = Map.of(PerfTrend.IMPROVING, "Improving", PerfTrend.DECLINING,
            "Declining", PerfTrend.STEADY, "Steady");

    /** Targets are in force, so there are figures to show. */
    private static final List<String> APPROVED = List.of("active", "review", "evaluated", "closed");

    private static final String ORDER = " ORDER BY x.\"startDate\" DESC, array_position(ARRAY['company', 'department',"
            + " 'team', 'employee'], x.level), x.\"ownerName\", x.\"periodType\", x.id";

    private final PerfDb db;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfActions actions;
    private final PerfTrendService trends;
    private final ModuleAccess modules;

    PerfReportFacts(PerfDb db, PerfAccess access, PerfScorecards scorecards, PerfActions actions, PerfTrendService trends,
            ModuleAccess modules) {
        this.db = db;
        this.access = access;
        this.scorecards = scorecards;
        this.actions = actions;
        this.trends = trends;
        this.modules = modules;
    }

    @Override
    public boolean available() {
        return modules.allowed(PerformanceModule.NAME) && PERMISSIONS.stream().anyMatch(TenantContext::has);
    }

    // ---- which scorecards ------------------------------------------------------------------------------------------

    private static PerfSelection selection(Filter f) {
        return new PerfSelection(f.from(), f.to(), f.periodType(), f.level(), null, f.departmentId(), f.teamId(),
                f.employeeId());
    }

    /** The scorecards {@code x} that the reader may open, in one of these states. */
    private Condition cards(Filter f, Viewer viewer, List<String> states) {
        Condition visible = access.visible(viewer);
        Condition chosen = selection(f).condition();
        List<Object> params = new ArrayList<>(List.of(org()));
        params.addAll(visible.params());
        params.add(states);
        params.addAll(chosen.params());
        return new Condition("(SELECT * FROM (" + PerfScorecards.NAMES + " WHERE s.\"organizationId\" = ? AND "
                + visible.sql() + " AND s.status = ANY(?)) s WHERE " + chosen.sql() + ") x", params);
    }

    private static List<String> states(Filter f) {
        return blank(f.state()) || "approved".equals(f.state()) ? APPROVED : List.of(f.state());
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private List<Map<String, Object>> rows(String sql, List<Object> params) {
        List<Object> all = new ArrayList<>(params);
        all.add(MAX_ROWS + 1);
        return db.rows(sql + " LIMIT ?", all.toArray());
    }

    @Override
    public Map<String, List<Choice>> choices() {
        Viewer viewer = access.viewer();
        Condition visible = access.visible(viewer);
        String cards = " FROM (" + PerfScorecards.NAMES + " WHERE s.\"organizationId\" = ? AND " + visible.sql() + ") x ";
        List<Object> params = new ArrayList<>(List.of(org()));
        params.addAll(visible.params());
        return Map.of("departmentId", choices("SELECT DISTINCT d.id, d.name" + cards + "JOIN \"HrDepartment\" d ON d.id ="
                + " x.\"ownerDepartmentId\"", params),
                "teamId", choices("SELECT DISTINCT t.id, t.name" + cards + "LEFT JOIN \"HrTeamMember\" m ON m.\"employeeId\" ="
                        + " x.\"employeeId\" JOIN \"HrTeam\" t ON t.id = COALESCE(x.\"teamId\", m.\"teamId\")", params),
                "employeeId", choices("SELECT DISTINCT x.\"employeeId\" AS id, x.\"ownerName\" AS name" + cards
                        + "WHERE x.level = 'employee'", params),
                "kpiId", choices("SELECT DISTINCT k.id, k.name" + cards + "JOIN \"PerfGoal\" g ON g.\"scorecardId\" = x.id JOIN"
                        + " \"PerfKpi\" k ON k.id = g.\"kpiId\"", params));
    }

    private List<Choice> choices(String sql, List<Object> params) {
        return db.rows("SELECT * FROM (" + sql + ") c ORDER BY name, id", params.toArray()).stream().map(r -> new Choice(
                (String) r.get("id"), (String) r.get("name"))).toList();
    }

    // ---- rows ------------------------------------------------------------------------------------------------------

    private static Map<String, Object> owner(Map<String, Object> card) {
        return Obj.of("owner", card.get("ownerName"), "level", PerfWords.LEVELS.get((String) card.get("level")), "department",
                "department".equals(card.get("level")) ? card.get("ownerName") : card.get("departmentName"));
    }

    private static Map<String, Object> card(Map<String, Object> card, Object id) {
        return Obj.merge(owner(card), Obj.of("scorecardId", id, "period", PerfFigures.period(card).label()));
    }

    @Override
    public List<Map<String, Object>> scorecards(Filter f) {
        Viewer viewer = access.viewer();
        Condition cards = cards(f, viewer, states(f));
        List<Object> params = new ArrayList<>(cards.params());
        params.add(f.kpiId());
        params.add(blank(f.kpiId()));
        Set<String> deciding = scorecards.deciding(viewer);
        return rows("SELECT x.*, g.goals, g.met FROM " + cards.sql() + " JOIN LATERAL (SELECT count(*) AS goals, count(*)"
                + " FILTER (WHERE round(achievement, 1) >= 100) AS met, count(*) FILTER (WHERE \"kpiId\" = ?::text) AS wanted"
                + " FROM \"PerfGoal\" WHERE \"scorecardId\" = x.id AND state = 'active') g ON ? OR g.wanted > 0" + ORDER,
                params).stream().map(r -> {
                    long goals = ((Number) r.get("goals")).longValue();
                    long met = ((Number) r.get("met")).longValue();
                    boolean figures = APPROVED.contains((String) r.get("status"));
                    boolean over = PerfWords.OVER.contains((String) r.get("status"));
                    return Obj.merge(card(r, r.get("id")), Obj.of(
                            "state", PerfWords.STATES.get((String) r.get("status")),
                            "overall", KpiMath.round(dec(r.get("overall"))), "basis", plain(dec(r.get("basis"))),
                            "rating", PerfScorecards.rated(r, viewer, deciding) ? r.get("rating") : null,
                            "goals", goals, "met", figures ? met : null, "missed", over ? goals - met : null,
                            "figuresTo", r.get("figuresTo")));
                }).toList();
    }

    @Override
    public List<Map<String, Object>> goals(Filter f) {
        Condition cards = cards(f, access.viewer(), states(f));
        List<Object> params = new ArrayList<>(cards.params());
        params.add(f.kpiId());
        params.add(blank(f.kpiId()));
        String currency = currency();
        return rows("SELECT " + CARD + ", x.status, g.id AS \"goalId\", " + GOAL + ", g.target, g.weight, g.actual,"
                + " g.achievement, g.progress, g.\"figuresTo\" FROM " + cards.sql() + " JOIN \"PerfGoal\" g ON"
                + " g.\"scorecardId\" = x.id AND g.state = 'active' WHERE (g.\"kpiId\" = ?::text OR ?)" + ORDER
                + ", g.\"sortOrder\", g.id", params).stream().map(r -> Obj.merge(goal(r, currency), Obj.of(
                        "state", PerfWords.STATES.get((String) r.get("status")),
                        "status", PerfWords.status(r.get("status"), r.get("progress"), KpiMath.round(dec(r.get("achievement")))),
                        "figuresTo", r.get("figuresTo")))).toList();
    }

    @Override
    public List<Map<String, Object>> missed(Filter f) {
        Condition cards = cards(f, access.viewer(), List.of("closed"));
        List<Object> params = new ArrayList<>(cards.params());
        params.add(f.kpiId());
        params.add(blank(f.kpiId()));
        String currency = currency();
        return rows("SELECT " + CARD + ", g.id AS \"goalId\", " + GOAL + ", r.target, r.weight, r.actual, r.achievement,"
                + " q.name AS reason, r.explanation, (SELECT string_agg(a.title, '; ' ORDER BY a.\"dueDate\", a.title) FROM"
                + " \"PerfAction\" a WHERE a.\"goalId\" = g.id AND a.status <> 'cancelled') AS action FROM " + cards.sql()
                + " JOIN \"PerfEvaluation\" v ON v.\"scorecardId\" = x.id AND v.state = 'approved' JOIN \"PerfGoalResult\" r"
                + " ON r.\"evaluationId\" = v.id JOIN \"PerfGoal\" g ON g.id = r.\"goalId\" LEFT JOIN \"PerfReason\" q ON q.id"
                + " = r.\"reasonId\" WHERE (g.\"kpiId\" = ?::text OR ?) AND " + PerfTrendService.MISSED + ORDER
                + ", g.\"sortOrder\", g.id", params).stream().map(r -> Obj.merge(goal(r, currency), Obj.of("reason", r.get(
                        "reason"), "explanation", r.get("explanation"), "action", r.get("action")))).toList();
    }

    private static final String CARD = "x.id AS \"scorecardId\", x.level, x.\"ownerName\", x.\"departmentName\","
            + " x.\"periodType\", x.\"startDate\", x.\"endDate\"";

    private static final String GOAL = "g.name, g.scope, g.unit, g.\"unitLabel\", g.\"filterNames\"";

    /** A goal with the scorecard it is on. */
    private static Map<String, Object> goal(Map<String, Object> g, String currency) {
        BigDecimal target = dec(g.get("target"));
        BigDecimal actual = dec(g.get("actual"));
        return Obj.merge(card(g, g.get("scorecardId")), Obj.of("id", g.get("goalId"), "kpi", kpi(g),
                "unit", PerfWords.unit(g.get("unit"), g.get("unitLabel"), currency),
                "target", plain(target), "actual", plain(actual), "variance", plain(KpiMath.variance(target, actual)),
                "achievement", KpiMath.round(dec(g.get("achievement"))), "weight", plain(dec(g.get("weight")))));
    }

    /** A figure with at most four decimals, and without the zeros the database keeps behind the comma. */
    private static BigDecimal plain(BigDecimal v) {
        if (v == null) {
            return null;
        }
        BigDecimal rounded = v.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
        return rounded.scale() < 0 ? rounded.setScale(0) : rounded;
    }

    private static String kpi(Map<String, Object> g) {
        return PerfWords.kpi(g.get("name"), PerfGoals.strings(g.get("filterNames")).values(), g.get("scope"), g.get("level"));
    }

    private String currency() {
        return db.strings("SELECT COALESCE(\"currencyCode\", '') FROM \"Organization\" WHERE id = ?", org()).getFirst();
    }

    // ---- corrective actions ----------------------------------------------------------------------------------------

    @Override
    public List<Map<String, Object>> actions(Filter f) {
        LocalDate today = BusinessZone.today();
        return actions.report(f, new PerfSelection(null, null, f.periodType(), f.level(), null, f.departmentId(), f.teamId(),
                null), access.viewer(), MAX_ROWS + 1).stream().map(a -> {
                    LocalDate due = (LocalDate) a.get("dueDate");
                    boolean open = "open".equals(a.get("status"));
                    LocalDate until = open ? today : a.get("finishedAt") == null ? due : BusinessZone.day((Instant) a.get(
                            "finishedAt"));
                    long late = "cancelled".equals(a.get("status")) ? 0 : Math.max(0, ChronoUnit.DAYS.between(due, until));
                    Map<?, ?> goal = (Map<?, ?>) a.get("goal");
                    Map<?, ?> card = (Map<?, ?>) a.get("scorecard");
                    return Obj.of("id", a.get("id"), "title", a.get("title"), "person", ((Map<?, ?>) a.get("owner")).get("name"),
                            "dueDate", due, "state", open ? late > 0 ? "Overdue" : "Open" : "done".equals(a.get("status"))
                                    ? "Done" : "Cancelled", "daysLate", late == 0 ? null : late, "result", a.get("note"),
                            "kpi", goal == null ? null : goal.get("name"), "owner", card == null ? null : card.get("owner"),
                            "period", card == null ? null : PerfPeriod.from(PerfPeriod.Type.of((String) card.get("periodType")),
                                    (LocalDate) card.get("startDate")).label(), "scorecardId", card == null ? null : card.get(
                                            "id"));
                }).toList();
    }

    // ---- results over time -----------------------------------------------------------------------------------------

    @Override
    public Trends trends(String periodType, LocalDate day, int periods, Filter f) {
        PerfTrendService.Lines lines = trends.lines(periodType, day, periods, new PerfSelection(null, null, null, f.level(),
                null, f.departmentId(), f.teamId(), f.employeeId()), f.kpiId());
        return new Trends(lines.periods().stream().map(PerfPeriod::shortLabel).toList(), lines.lines().stream().map(l -> {
            Map<String, Object> row = Obj.merge(owner(l.owner()), Obj.of("kpi", l.goal() == null ? "Overall result" : kpi(
                    l.goal()), "change", l.trend().change(), "trend", String.join(", ", Stream.of(l.trend().direction() == null
                            ? null : DIRECTIONS.get(l.trend().direction()), l.trend().consistentlyUnder()
                                    ? "Consistently under target" : null).filter(java.util.Objects::nonNull).toList()),
                    "route", "/performance/trends/" + l.owner().get("level") + "/" + l.owner().get("ownerId") + "?period="
                            + periodType));
            for (int i = 0; i < l.results().size(); i++) {
                row.put("p" + i, KpiMath.round(l.results().get(i)));
            }
            return row;
        }).toList());
    }
}
