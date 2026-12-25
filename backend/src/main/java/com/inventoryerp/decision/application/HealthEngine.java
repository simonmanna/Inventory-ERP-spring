package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DC-HLT-1..5: the Business Health Scorecard (ADR-S107), a rule-based assessment, not a rating. Pure, no Spring.
 *
 * <p>Each KPI scores 0–100 on a straight line between its "poor" anchor (0) and its "good" anchor (100), clamped; an
 * area's score is the mean of its available KPIs; the overall score is the weighted mean of the available areas, and
 * the coverage is the share of the weight those areas carry. A KPI without data is listed as unavailable, never
 * scored as zero.
 */
public final class HealthEngine {

    public static final String VERSION = "health-1";

    public static final List<String> AREAS = List.of("financial", "sales", "inventory", "customer", "operational",
            "supplier", "growth");

    /** DC-HLT-4 default weights (sum 100). */
    public static final Map<String, Integer> DEFAULT_WEIGHTS = defaults();

    /** A KPI's definition: its area, unit and the anchors of its score line. */
    public record Definition(String key, String area, String unit, BigDecimal poor, BigDecimal good) {}

    /** DC-HLT-2: the KPIs and their anchors. Percent values are in % (12.5 = 12.5 %). */
    public static final List<Definition> DEFINITIONS = List.of(
            def("netMargin", "financial", "percent", "0", "15"),
            def("runwayMonths", "financial", "months", "1", "6"),
            def("grossMargin", "sales", "percent", "10", "40"),
            def("revenueGrowth", "sales", "percent", "-10", "10"),
            def("slowStockShare", "inventory", "percent", "40", "5"),
            def("stockoutShare", "inventory", "percent", "30", "0"),
            def("overdueReceivablesShare", "customer", "percent", "50", "5"),
            def("riskyRevenueShare", "customer", "percent", "40", "5"),
            def("lapsedCustomerShare", "customer", "percent", "40", "5"),
            def("dataQuality", "operational", "points", "0", "100"),
            def("opexRatio", "operational", "percent", "50", "20"),
            def("overduePayablesShare", "supplier", "percent", "40", "5"),
            def("profitGrowth", "growth", "percent", "-20", "20"),
            def("newCustomerShare", "growth", "percent", "0", "10"));

    /** A KPI's value and score; {@code note} says why it has no value. */
    public record KpiScore(String key, String unit, BigDecimal value, BigDecimal poor, BigDecimal good,
            BigDecimal score, String note) {}

    public record Area(String area, BigDecimal score, List<KpiScore> kpis) {}

    public record Overall(BigDecimal score, BigDecimal coverage, List<String> weakest) {}

    private HealthEngine() {}

    /** Scores the given values (key → value, null or absent = unavailable, with an optional note per key). */
    public static List<Area> areas(Map<String, BigDecimal> values, Map<String, String> notes) {
        List<Area> out = new ArrayList<>();
        for (String area : AREAS) {
            List<KpiScore> kpis = new ArrayList<>();
            BigDecimal sum = BigDecimal.ZERO;
            int n = 0;
            for (Definition d : DEFINITIONS) {
                if (!d.area().equals(area)) {
                    continue;
                }
                BigDecimal v = values.get(d.key());
                BigDecimal s = v == null ? null : score(v, d.poor(), d.good());
                if (s != null) {
                    sum = sum.add(s);
                    n++;
                }
                kpis.add(new KpiScore(d.key(), d.unit(), v, d.poor(), d.good(), s, v == null ? notes.getOrDefault(
                        d.key(), "NO_DATA") : notes.get(d.key())));
            }
            out.add(new Area(area, n == 0 ? null : sum.divide(BigDecimal.valueOf(n), 1, RoundingMode.HALF_UP), kpis));
        }
        return out;
    }

    /** 0–100 on the line from {@code poor} (0) to {@code good} (100), clamped, one decimal. */
    public static BigDecimal score(BigDecimal value, BigDecimal poor, BigDecimal good) {
        BigDecimal t = value.subtract(poor).divide(good.subtract(poor), 6, RoundingMode.HALF_UP);
        t = t.max(BigDecimal.ZERO).min(BigDecimal.ONE);
        return t.multiply(BigDecimal.valueOf(100)).setScale(1, RoundingMode.HALF_UP);
    }

    /** DC-HLT-3/4: weighted mean of the scored areas; coverage = their share of the weight; the two weakest areas. */
    public static Overall overall(List<Area> areas, Map<String, Integer> weights) {
        BigDecimal sum = BigDecimal.ZERO;
        int w = 0;
        int all = 0;
        for (Area a : areas) {
            int wt = weights.getOrDefault(a.area(), 0);
            all += wt;
            if (a.score() != null && wt > 0) {
                sum = sum.add(a.score().multiply(BigDecimal.valueOf(wt)));
                w += wt;
            }
        }
        List<String> weakest = areas.stream().filter(a -> a.score() != null && weights.getOrDefault(a.area(), 0) > 0)
                .sorted(Comparator.comparing(Area::score).thenComparing(Area::area)).limit(2).map(Area::area)
                .toList();
        return new Overall(w == 0 ? null : sum.divide(BigDecimal.valueOf(w), 1, RoundingMode.HALF_UP), all == 0
                ? BigDecimal.ZERO.setScale(4) : BigDecimal.valueOf(w).divide(BigDecimal.valueOf(all), 4,
                RoundingMode.HALF_UP), weakest);
    }

    /** Points of a data-quality grade: A 100, B 75, C 40, D 0. */
    public static BigDecimal gradePoints(String grade) {
        return switch (grade == null ? "" : grade) {
            case "A" -> BigDecimal.valueOf(100);
            case "B" -> BigDecimal.valueOf(75);
            case "C" -> BigDecimal.valueOf(40);
            case "D" -> BigDecimal.ZERO;
            default -> null;
        };
    }

    private static Definition def(String key, String area, String unit, String poor, String good) {
        return new Definition(key, area, unit, new BigDecimal(poor), new BigDecimal(good));
    }

    private static Map<String, Integer> defaults() {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("financial", 25);
        m.put("sales", 20);
        m.put("inventory", 15);
        m.put("customer", 15);
        m.put("operational", 10);
        m.put("supplier", 5);
        m.put("growth", 10);
        return java.util.Collections.unmodifiableMap(m);
    }
}
