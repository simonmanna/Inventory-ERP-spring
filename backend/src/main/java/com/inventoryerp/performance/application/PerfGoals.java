package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.application.PerfScorecardService.GoalInput;
import com.inventoryerp.performance.application.PerfScorecardService.SourceInput;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * The goals of a scorecard: what may be put on it (KPI-7 to KPI-11, SEC-5), the copy of the KPI a goal keeps, and the
 * versions of its targets (LIF-3). The callers hold the scorecard's row lock.
 */
@Component
class PerfGoals {

    static final int MAX_GOALS = 20;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Map<KpiFilter, String> FILTER_TABLES = Map.of(KpiFilter.BRANCH, "Branch", KpiFilter.CATEGORY,
            "ProductCategory", KpiFilter.COST_CENTRE, "CostCenter", KpiFilter.PROJECT, "Project", KpiFilter.DEPARTMENT,
            "HrDepartment", KpiFilter.BUDGET, "Budget");
    private static final Map<KpiFilter, String> FILTER_WORDS = Map.of(KpiFilter.BRANCH, "a branch", KpiFilter.CATEGORY,
            "a product category", KpiFilter.COST_CENTRE, "a cost centre", KpiFilter.PROJECT, "a project",
            KpiFilter.DEPARTMENT, "a department", KpiFilter.BUDGET, "a budget");

    private final PerfDb db;
    private final PerfKpiSources sources;
    private final PerfKpiService kpis;
    private final PerfTargets targets;

    PerfGoals(PerfDb db, PerfKpiSources sources, PerfKpiService kpis, PerfTargets targets) {
        this.db = db;
        this.sources = sources;
        this.kpis = kpis;
        this.targets = targets;
    }

    /** The goals that are part of the scorecard, in their order. */
    List<Map<String, Object>> active(String scorecardId) {
        return db.rows("SELECT * FROM \"PerfGoal\" WHERE \"scorecardId\" = ? AND \"organizationId\" = ? AND state ="
                + " 'active' ORDER BY \"sortOrder\", id", scorecardId, org());
    }

    // ---- draft -----------------------------------------------------------------------------------------------------

    /**
     * Replaces the goals of a draft by {@code inputs} and returns their ids in the same order. Without any weight typed in,
     * all goals weigh the same.
     */
    List<String> replace(Map<String, Object> scorecard, List<GoalInput> inputs, Viewer viewer) {
        String scorecardId = (String) scorecard.get("id");
        Map<String, Map<String, Object>> existing = byId(active(scorecardId));
        List<Checked> goals = check(scorecard, inputs, existing, viewer);
        List<BigDecimal> weights = goals.stream().allMatch(g -> g.input().weight() == null)
                ? KpiMath.equalWeights(goals.size()) : goals.stream().map(g -> g.input().weight()).toList();
        // all off first and back on one by one, so that two goals can swap their filters
        db.update("UPDATE \"PerfGoal\" SET state = 'removed' WHERE \"scorecardId\" = ? AND \"organizationId\" = ? AND"
                + " state = 'active'", scorecardId, org());
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < goals.size(); i++) {
            Checked g = goals.get(i);
            Map<String, Object> was = g.input().id() == null ? null : existing.get(g.input().id());
            Map<String, Object> data = Obj.of("state", "active", "sortOrder", i, "scope", g.scope(), "filters",
                    g.filters(), "filterNames", g.filterNames(), "expectation",
                    PerfKpiService.blankToNull(g.input().expectation()), "target", g.input().target(), "weight",
                    weights.get(i), "rollUp", g.input().rollUp(), "targetSource", targets.source(scorecard, g.input(),
                            (String) g.kpi().get("sourceKey"), g.scope(), g.filters(), was));
            if (was != null) {
                ids.add(g.input().id());
                db.patch("PerfGoal", g.input().id(), data);
                if (!g.scope().equals(was.get("scope")) || !g.filters().equals(strings(was.get("filters")))) {
                    db.update("DELETE FROM \"PerfGoalComparison\" WHERE \"goalId\" = ? AND \"organizationId\" = ?",
                            g.input().id(), org()); // it measures something else now
                }
            } else {
                ids.add(db.insert("PerfGoal", Obj.merge(copyOf(g.kpi()), Obj.merge(data, Obj.of("scorecardId",
                        scorecardId)))));
            }
        }
        // what was never submitted leaves no trace; what was stays for the history
        db.update("DELETE FROM \"PerfGoal\" g WHERE g.\"scorecardId\" = ? AND g.\"organizationId\" = ? AND g.state ="
                + " 'removed' AND NOT EXISTS (SELECT 1 FROM \"PerfGoalTarget\" t WHERE t.\"goalId\" = g.id)", scorecardId,
                org());
        return ids;
    }

    /** A stored goal as the form sends it back unchanged. */
    private static GoalInput input(Map<String, Object> g) {
        Map<String, String> source = strings(g.get("targetSource"));
        return new GoalInput((String) g.get("id"), (String) g.get("kpiId"), (String) g.get("scope"),
                strings(g.get("filters")), (String) g.get("expectation"), dec(g.get("target")), dec(g.get("weight")),
                Boolean.TRUE.equals(g.get("rollUp")), source.isEmpty() ? null : new SourceInput(source.get("kind"),
                        source.get("id")));
    }

    /**
     * LIF-7: puts the goals of one scorecard on the empty draft of another period, without their targets. Returns the ones
     * that cannot be used any more, with the reason.
     */
    List<Map<String, Object>> copy(String fromId, Map<String, Object> draft, Viewer viewer) {
        List<GoalInput> inputs = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (Map<String, Object> g : active(fromId)) {
            GoalInput was = input(g);
            GoalInput in = new GoalInput(null, was.kpiId(), was.scope(), was.filters(), was.expectation(), null, was.weight(),
                    was.rollUp(), null);
            try {
                check(draft, in, null, viewer);
                inputs.add(in);
            } catch (ApiException e) {
                skipped.add(Obj.of("name", g.get("name"), "reason", e.getMessage()));
            }
        }
        replace(draft, inputs, viewer);
        return skipped;
    }

    /** LIF-10: somebody below can be measured for it on their own. */
    boolean canHandDown(Map<String, Object> goal, Map<String, Object> scorecard) {
        KpiDescriptor d = sources.find((String) goal.get("sourceKey"));
        return !"employee".equals(scorecard.get("level")) && (goal.get("sourceKey") == null || d != null && d.people());
    }

    /**
     * LIF-10: puts a goal of the level above on this draft with its share of the target, or changes the share when the goal
     * is there already. Without a weight it weighs what it weighs above.
     */
    void handDown(Map<String, Object> draft, Map<String, Object> above, BigDecimal target, BigDecimal weight,
            Viewer viewer) {
        List<Map<String, Object>> now = active((String) draft.get("id"));
        Map<String, String> filters = strings(above.get("filters"));
        Map<String, Object> there = now.stream().filter(g -> above.get("id").equals(g.get("parentGoalId"))).findFirst()
                .or(() -> now.stream().filter(g -> above.get("kpiId").equals(g.get("kpiId")) && "people".equals(g.get("scope"))
                        && filters.equals(strings(g.get("filters")))).findFirst()).orElse(null);
        List<GoalInput> inputs = new ArrayList<>(now.stream().map(PerfGoals::input).toList());
        int at = there == null ? inputs.size() : now.indexOf(there);
        GoalInput was = there == null ? new GoalInput(null, (String) above.get("kpiId"), "people", filters,
                (String) above.get("expectation"), null, dec(above.get("weight")), false, null) : inputs.remove(at);
        inputs.add(at, new GoalInput(was.id(), was.kpiId(), was.scope(), was.filters(), was.expectation(), target,
                weight == null ? was.weight() : weight, was.rollUp(), null));
        db.patch("PerfGoal", replace(draft, inputs, viewer).get(at), Obj.of("parentGoalId", above.get("id")));
    }

    /** The KPI's definition as the goal keeps it (KPI-7). */
    private static Map<String, Object> copyOf(Map<String, Object> kpi) {
        return Obj.of("kpiId", kpi.get("id"), "name", kpi.get("name"), "sourceKey", kpi.get("sourceKey"), "method",
                kpi.get("method"), "unit", kpi.get("unit"), "unitLabel", kpi.get("unitLabel"), "lowerIsBetter",
                kpi.get("lowerIsBetter"), "aheadLimit", kpi.get("aheadLimit"), "onTrackLimit", kpi.get("onTrackLimit"),
                "atRiskLimit", kpi.get("atRiskLimit"), "kpiOwnerId", kpi.get("ownerId"));
    }

    private static Map<String, Map<String, Object>> byId(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        rows.forEach(r -> out.put((String) r.get("id"), r));
        return out;
    }

    // ---- what may be on it ----------------------------------------------------------------------------------------

    private record Checked(GoalInput input, Map<String, Object> kpi, String scope, Map<String, String> filters,
            Map<String, String> filterNames) {}

    private List<Checked> check(Map<String, Object> scorecard, List<GoalInput> inputs,
            Map<String, Map<String, Object>> existing, Viewer viewer) {
        if (inputs.size() > MAX_GOALS) {
            throw ApiException.badRequest("A scorecard has at most " + MAX_GOALS + " goals");
        }
        List<Checked> out = new ArrayList<>();
        Set<String> measured = new HashSet<>();
        for (GoalInput in : inputs) {
            Map<String, Object> was = in.id() == null ? null : existing.get(in.id());
            if (in.id() != null && (was == null || !Objects.equals(was.get("kpiId"), in.kpiId()))) {
                throw ApiException.badRequest("This goal is not on the scorecard any more. Reload it");
            }
            Checked g = check(scorecard, in, was, viewer);
            if (!measured.add(in.kpiId() + g.scope() + g.filters())) {
                throw ApiException.badRequest(g.kpi().get("name") + " is on the scorecard twice. Choose different filters"
                        + " or take one off");
            }
            out.add(g);
        }
        return out;
    }

    private Checked check(Map<String, Object> scorecard, GoalInput in, Map<String, Object> was, Viewer viewer) {
        Map<String, Object> kpi = kpis.require(in.kpiId());
        String name = was == null ? (String) kpi.get("name") : (String) was.get("name");
        String key = (String) kpi.get("sourceKey");
        KpiDescriptor d = sources.find(key);
        if (key != null && d == null) {
            throw ApiException.badRequest(name + " is not part of this installation");
        }
        boolean company = "company".equals(scorecard.get("level"));
        String scope = in.scope() != null ? in.scope() : company || d != null && !d.people() ? "company" : "people";
        if (company && !"company".equals(scope)) {
            throw ApiException.badRequest("A company scorecard measures the whole company");
        }
        if (d != null && !("people".equals(scope) ? d.people() : d.company())) {
            throw ApiException.badRequest("people".equals(scope)
                    ? name + " cannot be measured for single people. Measure the whole company, with a filter if needed"
                    : name + " can only be measured for the owner's own people");
        }
        Map<String, String> filters = new TreeMap<>();
        Map<String, String> names = new TreeMap<>();
        Set<KpiFilter> allowed = d == null ? PerfKpiService.TYPED_FILTERS : d.filters();
        for (var e : (in.filters() == null ? Map.<String, String>of() : in.filters()).entrySet()) {
            if (e.getValue() == null || e.getValue().isBlank()) {
                continue;
            }
            KpiFilter f = filter(e.getKey());
            if (!allowed.contains(f)) {
                throw ApiException.badRequest(name + " cannot be limited to " + FILTER_WORDS.get(f));
            }
            filters.put(f.key(), e.getValue());
            names.put(f.key(), filterName(f, e.getValue()));
        }
        if (was == null && !Boolean.TRUE.equals(kpi.get("isActive"))) {
            throw ApiException.badRequest(name + " is switched off in the KPI library");
        }
        String minPeriod = (String) kpi.get("minPeriod");
        if (PerfPeriod.Type.of((String) scorecard.get("periodType")).compareTo(PerfPeriod.Type.of(minPeriod)) < 0) {
            throw ApiException.badRequest(name + " needs a period of at least a " + minPeriod);
        }
        boolean changed = was == null || !scope.equals(was.get("scope")) || !filters.equals(strings(was.get("filters")));
        if (d != null && changed) {
            assertMayAdd(d, name, scope, filters.get(KpiFilter.BRANCH.key()), viewer);
        }
        if (in.rollUp() && (d != null || "employee".equals(scorecard.get("level")))) {
            throw ApiException.badRequest(d != null ? name + " is measured by the system and cannot be added up from other"
                    + " goals" : "Nothing can be handed down from the scorecard of an employee");
        }
        BigDecimal w = in.weight();
        if (w != null && (w.signum() <= 0 || w.compareTo(HUNDRED) > 0 || w.stripTrailingZeros().scale() > 2)) {
            throw ApiException.badRequest("The weight of " + name + " must be above 0, at most 100 and have at most two"
                    + " decimals");
        }
        return new Checked(in, kpi, scope, filters, names);
    }

    /**
     * SEC-5, ATT-13 and SEC-4: the report's permission, confirmed rules, and somebody limited to branches measures
     * their own people or one of those branches, never the whole company.
     */
    private void assertMayAdd(KpiDescriptor d, String name, String scope, String branchId, Viewer viewer) {
        String closed = sources.closed(d.key());
        if (closed != null) {
            throw ApiException.badRequest(name + " cannot be used yet: " + closed);
        }
        if (!kpis.allowed(d)) {
            throw ApiException.forbidden("You may add " + name + " only if you may open the report \"" + d.report()
                    + "\"" + (d.permissions().size() > 1 ? " and see cost" : ""));
        }
        if ("company".equals(scope) && !viewer.branches().allowsBranch(branchId)) {
            throw ApiException.forbidden("You are limited to certain branches. Choose one of them for " + name);
        }
    }

    private static KpiFilter filter(String key) {
        try {
            return KpiFilter.of(key);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Unknown filter " + key);
        }
    }

    private String filterName(KpiFilter f, String id) {
        return db.strings("SELECT name FROM \"" + FILTER_TABLES.get(f) + "\" WHERE id = ? AND \"organizationId\" = ?", id,
                        org()).stream().findFirst()
                .orElseThrow(() -> ApiException.badRequest("The chosen " + FILTER_WORDS.get(f).split(" ", 2)[1]
                        + " does not exist"));
    }

    static Map<String, String> strings(Object json) {
        Map<String, String> out = new TreeMap<>();
        if (json instanceof tools.jackson.databind.JsonNode n) {
            n.properties().forEach(e -> out.put(e.getKey(), e.getValue().asString()));
        }
        return out;
    }

    // ---- submitting ------------------------------------------------------------------------------------------------

    /** One goal as it would be in force: the target and the weight that are asked for. */
    private record Asked(String name, String kpiId, Map<String, String> filters, BigDecimal target,
            BigDecimal weight) {}

    /** LIF-2: 1 to 20 goals, each with a target, weights of 100 in total, and every KPI still usable. */
    void assertComplete(String scorecardId) {
        assertComplete(active(scorecardId).stream().map(g -> new Asked((String) g.get("name"), (String) g.get("kpiId"),
                strings(g.get("filters")), dec(g.get("target")), dec(g.get("weight")))).toList());
    }

    private void assertComplete(List<Asked> goals) {
        if (goals.isEmpty()) {
            throw ApiException.badRequest("Add at least one goal");
        }
        BigDecimal total = BigDecimal.ZERO;
        for (Asked g : goals) {
            if (g.target() == null) {
                throw ApiException.badRequest(g.name() + " has no target");
            }
            if (g.weight() == null) {
                throw ApiException.badRequest(g.name() + " has no weight");
            }
            total = total.add(g.weight());
            Map<String, Object> kpi = kpis.require(g.kpiId());
            String key = (String) kpi.get("sourceKey");
            if (key == null) {
                continue;
            }
            KpiDescriptor d = sources.find(key);
            String closed = d == null ? "it is not part of this installation" : sources.closed(key);
            if (closed != null) {
                throw ApiException.badRequest(g.name() + " cannot be used: " + closed);
            }
            for (KpiFilter f : d.requiredFilters()) {
                if (!g.filters().containsKey(f.key())) {
                    throw ApiException.badRequest("Choose " + FILTER_WORDS.get(f) + " for " + g.name());
                }
            }
        }
        if (total.compareTo(HUNDRED) != 0) {
            throw ApiException.badRequest("The weights total " + total.stripTrailingZeros().toPlainString()
                    + " and must total 100");
        }
    }

    /** Writes the next version of the targets, waiting for {@code requestId}, and returns its number. */
    int propose(String scorecardId, String requestId, String reason) {
        int version = nextVersion(scorecardId);
        for (Map<String, Object> g : active(scorecardId)) {
            insertTarget(scorecardId, (String) g.get("id"), version, dec(g.get("target")), dec(g.get("weight")),
                    g.get("targetSource"), reason, requestId);
        }
        return version;
    }

    private int nextVersion(String scorecardId) {
        return (int) db.count("SELECT COALESCE(max(version), 0) + 1 FROM \"PerfGoalTarget\" WHERE \"scorecardId\" = ? AND"
                + " \"organizationId\" = ?", scorecardId, org());
    }

    private void insertTarget(String scorecardId, String goalId, int version, BigDecimal target, BigDecimal weight,
            Object source, String reason, String requestId) {
        db.insert("PerfGoalTarget", Obj.of("scorecardId", scorecardId, "goalId", goalId, "version", version, "target",
                target, "weight", weight, "targetSource", source, "state", "proposed", "reason", reason, "requestId",
                requestId, "proposedAt", PerfDb.now(), "proposedById", PerfDb.user()));
    }

    // ---- target change (LIF-3) -------------------------------------------------------------------------------------

    /**
     * Writes a change of an approved scorecard as its next version. {@code inputs} is the whole list as it should become:
     * a goal that is missing is taken off, one without an id is new. Nothing in force changes yet.
     */
    int proposeChange(Map<String, Object> scorecard, List<GoalInput> inputs, String reason, Viewer viewer) {
        String scorecardId = (String) scorecard.get("id");
        Map<String, Map<String, Object>> existing = byId(active(scorecardId));
        List<Checked> goals = check(scorecard, inputs, existing, viewer);
        boolean different = goals.size() != existing.size();
        List<Asked> asked = new ArrayList<>();
        for (Checked g : goals) {
            Map<String, Object> was = g.input().id() == null ? null : existing.get(g.input().id());
            if (was != null && (!g.scope().equals(was.get("scope")) || !g.filters().equals(strings(was.get("filters")))
                    || g.input().rollUp() != Boolean.TRUE.equals(was.get("rollUp")))) {
                throw ApiException.badRequest("What " + was.get("name") + " measures cannot change any more. Take it off"
                        + " and add it again with the other filters");
            }
            different |= was == null || differs(dec(was.get("target")), g.input().target())
                    || differs(dec(was.get("weight")), g.input().weight());
            asked.add(new Asked((String) (was == null ? g.kpi() : was).get("name"), g.input().kpiId(),
                    g.filters(), g.input().target(), g.input().weight()));
        }
        if (!different) {
            throw ApiException.badRequest("Nothing is different from the targets in force");
        }
        assertComplete(asked);
        int version = nextVersion(scorecardId);
        Set<String> kept = new HashSet<>();
        for (int i = 0; i < goals.size(); i++) {
            Checked g = goals.get(i);
            String id = g.input().id();
            Map<String, Object> source = targets.source(scorecard, g.input(), (String) g.kpi().get("sourceKey"), g.scope(),
                    g.filters(), id == null ? null : existing.get(id));
            if (id == null) {
                id = db.insert("PerfGoal", Obj.merge(copyOf(g.kpi()), Obj.of("scorecardId", scorecardId, "state",
                        "proposed", "sortOrder", i, "scope", g.scope(), "filters", g.filters(), "filterNames",
                        g.filterNames(), "rollUp", g.input().rollUp(), "expectation", PerfKpiService.blankToNull(
                                g.input().expectation()))));
            }
            kept.add(id);
            insertTarget(scorecardId, id, version, g.input().target(), g.input().weight(), source, reason, null);
        }
        existing.keySet().stream().filter(id -> !kept.contains(id))
                .forEach(id -> insertTarget(scorecardId, id, version, null, null, null, reason, null));
        return version;
    }

    private static boolean differs(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? a != b : a.compareTo(b) != 0;
    }

    void setRequest(String scorecardId, int version, String requestId) {
        db.update("UPDATE \"PerfGoalTarget\" SET \"requestId\" = ? WHERE \"scorecardId\" = ? AND version = ? AND"
                + " \"organizationId\" = ?", requestId, scorecardId, version, org());
    }

    /** The approved version takes effect and the one before it becomes history. */
    void putInForce(String scorecardId, int version) {
        Map<String, Map<String, Object>> asked = new HashMap<>();
        db.rows("SELECT \"goalId\", target, weight, \"targetSource\" FROM \"PerfGoalTarget\" WHERE \"scorecardId\" = ? AND"
                + " version = ? AND \"organizationId\" = ?", scorecardId, version, org()).forEach(r -> asked.put((String) r
                        .get("goalId"), r));
        // goals that go first: the place of a goal taken off may be wanted by a new one with the same filters
        asked.forEach((goalId, t) -> {
            if (t.get("target") == null) {
                db.patch("PerfGoal", goalId, Obj.of("state", "removed"));
            }
        });
        asked.forEach((goalId, t) -> {
            if (t.get("target") != null) {
                db.patch("PerfGoal", goalId, Obj.of("state", "active", "target", t.get("target"), "weight",
                        t.get("weight"), "targetSource", t.get("targetSource")));
            }
        });
        db.update("UPDATE \"PerfGoalTarget\" SET state = 'replaced' WHERE \"scorecardId\" = ? AND \"organizationId\" = ?"
                + " AND state = 'in_force'", scorecardId, org());
        settle(scorecardId, version, "in_force");
    }

    /** A version that was rejected or withdrawn; goals that only existed in it stay behind for the history. */
    void drop(String scorecardId, int version, String state) {
        settle(scorecardId, version, state);
        db.update("UPDATE \"PerfGoal\" SET state = 'rejected' WHERE \"scorecardId\" = ? AND \"organizationId\" = ? AND"
                + " state = 'proposed'", scorecardId, org());
    }

    private void settle(String scorecardId, int version, String state) {
        db.update("UPDATE \"PerfGoalTarget\" SET state = ?, \"decidedAt\" = " + PerfDb.NOW + " WHERE \"scorecardId\" = ?"
                + " AND version = ? AND \"organizationId\" = ?", state, scorecardId, version, org());
    }
}
