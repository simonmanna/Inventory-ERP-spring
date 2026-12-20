package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.PerfMeasure.Result;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What the goals of a scorecard were in earlier periods (spec section 12): the previous period, the same period last year
 * and the average of the last three. Only periods that are over count. The figures are stored once a day, so a scorecard
 * opens quickly and everybody sees the same ones.
 */
@Component
class PerfComparisons {

    static final String PREVIOUS = "previous";
    static final String LAST_YEAR = "last_year";
    static final String AVERAGE = "average";

    private static final MathContext MC = new MathContext(30, RoundingMode.HALF_UP);
    private static final int AVERAGED = 3;

    private final PerfDb db;
    private final PerfMeasure measure;
    private final TransactionTemplate tx;

    PerfComparisons(PerfDb db, PerfMeasure measure, PlatformTransactionManager txm) {
        this.db = db;
        this.measure = measure;
        this.tx = new TransactionTemplate(txm);
    }

    /**
     * The scorecards whose earlier figures are missing or from before the company's midnight.
     *
     * @param scorecardId one scorecard, null for all that are not finished
     */
    List<String> due(String scorecardId) {
        return db.strings("SELECT DISTINCT s.id FROM \"PerfScorecard\" s JOIN \"PerfGoal\" g ON g.\"scorecardId\" = s.id AND"
                + " g.state = 'active' LEFT JOIN \"PerfGoalComparison\" c ON c.\"goalId\" = g.id AND c.kind = 'previous' WHERE s.\"organizationId\" = ? AND (s.id = ? OR ?::text IS NULL) AND"
                + " s.status IN ('draft', 'submitted', 'active', 'review') AND (c.\"calculatedAt\" IS NULL OR"
                + " c.\"calculatedAt\" < ?)", org(), scorecardId, scorecardId,
                BusinessZone.start(BusinessZone.today()));
    }

    /**
     * The later scorecards of this owner are compared with a result that has just become final, or no longer is: they are due
     * now and not only after midnight.
     */
    void renewAfter(Map<String, Object> card) {
        db.update("UPDATE \"PerfGoalComparison\" c SET \"calculatedAt\" = 'epoch' FROM \"PerfGoal\" g JOIN \"PerfScorecard\" s"
                + " ON s.id = g.\"scorecardId\" WHERE c.\"goalId\" = g.id AND s.\"organizationId\" = ? AND s.level = ? AND"
                + " s.\"ownerId\" = ? AND s.\"periodType\" = ? AND s.\"startDate\" > ?", org(), card.get("level"), card.get(
                        "ownerId"), card.get("periodType"), card.get("startDate"));
    }

    /** Outside a transaction, like {@link PerfFigures#calculate}. A figure that cannot be read keeps its last value. */
    void calculate(Collection<String> scorecardIds) {
        if (!scorecardIds.isEmpty()) {
            String org = org();
            TenantContext.run(TenantStore.organization(org), () -> calculateAsSystem(scorecardIds));
        }
    }

    /**
     * An earlier figure and where it comes from (TRD-2): the closed scorecard of that period, else the existing data. A
     * typed-in KPI has none without a closed scorecard.
     */
    private record Earlier(Result result, boolean closed) {
        static final Earlier NONE = new Earlier(Result.NO_DATA, false);
    }

    private void calculateAsSystem(Collection<String> scorecardIds) {
        Map<String, Map<String, Object>> cards = new LinkedHashMap<>();
        read(() -> db.rows("SELECT id, level, \"ownerId\", \"periodType\", \"startDate\", \"endDate\" FROM \"PerfScorecard\""
                + " WHERE id = ANY(?) AND \"organizationId\" = ?", scorecardIds, org()))
                .forEach(c -> cards.put((String) c.get("id"), c));
        List<Map<String, Object>> goals = read(() -> db.rows("SELECT * FROM \"PerfGoal\" WHERE \"scorecardId\" = ANY(?) AND"
                + " \"organizationId\" = ? AND state = 'active' ORDER BY id", cards.keySet(), org()));
        if (goals.isEmpty()) {
            return;
        }
        List<Map<String, Earlier>> back = new ArrayList<>();
        for (int n = 1; n <= AVERAGED; n++) {
            int steps = -n;
            back.add(earlier(cards, goals, p -> p.shift(steps)));
        }
        Map<String, Earlier> lastYear = earlier(cards, goals, PerfPeriod::lastYear);
        Instant at = PerfDb.now();
        tx.executeWithoutResult(s -> goals.forEach(g -> {
            String id = (String) g.get("id");
            KpiMethod method = KpiMethod.of((String) g.get("method"));
            KpiUnit unit = KpiUnit.of((String) g.get("unit"));
            store(id, PREVIOUS, method, unit, List.of(back.get(0).get(id)), at);
            store(id, LAST_YEAR, method, unit, List.of(lastYear.get(id)), at);
            store(id, AVERAGE, method, unit, back.stream().map(r -> r.get(id)).toList(), at);
        }));
    }

    private <T> T read(java.util.function.Supplier<T> body) {
        return tx.execute(s -> body.get());
    }

    private Map<String, Earlier> earlier(Map<String, Map<String, Object>> cards, List<Map<String, Object>> goals,
            java.util.function.UnaryOperator<PerfPeriod> to) {
        LocalDate today = BusinessZone.today();
        Map<String, Map<String, Object>> moved = new HashMap<>();
        cards.forEach((id, c) -> {
            PerfPeriod p = to.apply(PerfFigures.period(c));
            if (p.end().isBefore(today)) {
                moved.put(id, Obj.merge(c, Obj.of("startDate", p.start(), "endDate", p.end())));
            }
        });
        Map<String, Earlier> out = new HashMap<>();
        goals.forEach(g -> out.put((String) g.get("id"), Earlier.NONE));
        Map<List<Object>, KpiParts> closed = moved.isEmpty() ? Map.of() : read(() -> closed(moved.values()));
        List<Map<String, Object>> open = new ArrayList<>();
        for (Map<String, Object> g : goals) {
            Map<String, Object> card = moved.get((String) g.get("scorecardId"));
            KpiParts parts = card == null ? null : closed.get(key(card, g));
            if (parts != null) {
                out.put((String) g.get("id"), new Earlier(new Result(parts, false), true));
            } else if (card != null && g.get("sourceKey") != null) {
                open.add(g);
            }
        }
        measure.measure(moved, open, LocalDate.MAX).forEach((id, r) -> out.put(id, new Earlier(r, false)));
        return out;
    }

    /** What is compared: the same KPI with the same scope and filters, for the same owner and period (TRD-7). */
    private static List<Object> key(Map<String, Object> card, Map<String, Object> goal) {
        return List.of(card.get("level"), card.get("ownerId"), card.get("periodType"), card.get("startDate"), goal.get("kpiId"),
                goal.get("scope"), PerfGoals.strings(goal.get("filters")));
    }

    /** The fixed parts of every closed scorecard of these owners and periods. */
    private Map<List<Object>, KpiParts> closed(Collection<Map<String, Object>> cards) {
        Map<List<Object>, KpiParts> out = new HashMap<>();
        db.rows("SELECT s.level, s.\"ownerId\", s.\"periodType\", s.\"startDate\", g.\"kpiId\", g.scope, g.filters, r.part,"
                + " r.whole FROM \"PerfScorecard\" s JOIN \"PerfEvaluation\" v ON v.\"scorecardId\" = s.id AND v.state ="
                + " 'approved' JOIN \"PerfGoalResult\" r ON r.\"evaluationId\" = v.id JOIN \"PerfGoal\" g ON g.id = r.\"goalId\""
                + " WHERE s.\"organizationId\" = ? AND s.status = 'closed' AND s.\"startDate\" = ANY(?::date[]) AND"
                + " s.\"ownerId\" = ANY(?)", org(), cards.stream().map(c -> c.get("startDate")).distinct().toList(),
                cards.stream().map(c -> c.get("ownerId")).distinct().toList()).forEach(r -> out.put(key(r, r), new KpiParts(
                        dec(r.get("part")), dec(r.get("whole")), Map.of())));
        return out;
    }

    /** TRD-3: rebuilt from the parts for an average or ratio; null unless every period has a figure. */
    static BigDecimal average(KpiMethod method, KpiUnit unit, List<KpiParts> periods) {
        if (periods.stream().anyMatch(p -> KpiMath.value(method, unit, p.part(), p.whole()) == null)) {
            return null;
        }
        KpiParts all = periods.stream().reduce(KpiParts::plus).orElseThrow();
        BigDecimal together = KpiMath.value(method, unit, all.part(), all.whole());
        return method == KpiMethod.AVERAGE || method == KpiMethod.RATIO ? together
                : together.divide(BigDecimal.valueOf(periods.size()), MC);
    }

    private void store(String goalId, String kind, KpiMethod method, KpiUnit unit, List<Earlier> periods, Instant at) {
        if (periods.stream().anyMatch(p -> p.result().failed())) {
            return;
        }
        BigDecimal actual = average(method, unit, periods.stream().map(p -> p.result().parts()).toList());
        boolean all = periods.stream().allMatch(Earlier::closed);
        String origin = actual == null ? null : all ? "closed" : periods.stream().anyMatch(Earlier::closed) ? "mixed"
                : "calculated";
        db.update("""
                INSERT INTO "PerfGoalComparison" ("goalId", kind, "organizationId", actual, origin, "calculatedAt")
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT ("goalId", kind) DO UPDATE SET actual = excluded.actual, origin = excluded.origin,
                    "calculatedAt" = excluded."calculatedAt\"""", goalId, kind, org(), actual, origin, at);
    }

    // ---- reading ---------------------------------------------------------------------------------------------------

    /** The earlier figures of every goal of one scorecard, by goal and kind. */
    Map<String, Map<String, Map<String, Object>>> of(String scorecardId) {
        Map<String, Map<String, Map<String, Object>>> out = new HashMap<>();
        db.rows("SELECT c.* FROM \"PerfGoalComparison\" c JOIN \"PerfGoal\" g ON g.id = c.\"goalId\" WHERE g.\"scorecardId\""
                + " = ? AND c.\"organizationId\" = ?", scorecardId, org()).forEach(c -> out.computeIfAbsent((String) c.get(
                        "goalId"), k -> new HashMap<>()).put((String) c.get("kind"), c));
        return out;
    }

    /**
     * The three figures beside a goal, each with its change. While a period is open, part of a sum, count or difference
     * cannot be compared with a whole period, so the change is left out.
     */
    static Map<String, Object> json(Map<String, Map<String, Object>> earlier, KpiMethod method, KpiUnit unit,
            BigDecimal actual, boolean over) {
        BigDecimal now = over || !method.buildsUp(unit) ? actual : null;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> k : List.of(Map.entry(PREVIOUS, PREVIOUS), Map.entry(LAST_YEAR, "lastYear"),
                Map.entry(AVERAGE, AVERAGE))) {
            Map<String, Object> c = earlier.getOrDefault(k.getKey(), Map.of());
            BigDecimal before = dec(c.get("actual"));
            out.put(k.getValue(), before == null ? null : Obj.of("actual", JsNumbers.js(before), "change", JsNumbers.js(
                    KpiMath.change(before, now)), "origin", c.get("origin")));
        }
        return out;
    }
}
