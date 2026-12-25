package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.AS_OF;
import static com.inventoryerp.sales.application.SalesReportKit.BRANCH;
import static com.inventoryerp.sales.application.SalesReportKit.CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER_CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.PERIOD;
import static com.inventoryerp.sales.application.SalesReportKit.SALESPERSON;
import static com.inventoryerp.sales.application.SalesReportKit.TEAM;
import static com.inventoryerp.sales.application.SalesReportKit.area;
import static com.inventoryerp.sales.application.SalesReportKit.bar;
import static com.inventoryerp.sales.application.SalesReportKit.line;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.num;
import static com.inventoryerp.sales.application.SalesReportKit.pct;
import static com.inventoryerp.sales.application.SalesReportKit.table;
import static com.inventoryerp.sales.application.SalesReportSet.STD;
import static com.inventoryerp.sales.application.SalesReportSet.def;
import static com.inventoryerp.sales.application.SalesReportSet.with;
import static com.inventoryerp.sales.application.SalesReportSet.without;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Series;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Month;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Targets, forecasts and planning reports of the report center (ADR-S057). Targets are those of Commissions & Targets
 * (company, branch, team, salesperson or product-category level), each compared with the actual of its own measure
 * ({@link SalesTargetService}); other actuals come from {@link SalesReportFacts}. Targets of different levels cover the
 * same sales, so they are never added to each other.
 */
@Component
@Order(4)
class SalesPlanningReports implements SalesReportSet {

    static final String PLAN = "forecasting";

    /** The levels a target can be set for: filter key → column of {@code "SalesTarget"}. */
    private static final Map<String, String> LEVELS = new LinkedHashMap<>();

    static {
        LEVELS.put(BRANCH, "branchId");
        LEVELS.put(TEAM, "teamId");
        LEVELS.put(SALESPERSON, "salespersonId");
        LEVELS.put(CATEGORY, "productCategoryId");
    }

    private final SalesDb db;
    private final SalesReportFacts facts;
    private final SalesAnalyticsService analytics;
    private final SalesTargetService targetService;
    private final SalesAccess access;

    SalesPlanningReports(SalesDb db, SalesReportFacts facts, SalesAnalyticsService analytics,
            SalesTargetService targetService, SalesAccess access) {
        this.db = db;
        this.facts = facts;
        this.analytics = analytics;
        this.targetService = targetService;
        this.access = access;
    }

    @Override
    public List<Def> definitions() {
        List<Def> d = new ArrayList<>();
        List<String> target = List.of(PERIOD, BRANCH, TEAM, SALESPERSON, CATEGORY);
        List<String> now = with(without(STD, PERIOD), AS_OF);
        d.add(def("target-vs-actual", SalesRevenueReports.PERF, "Sales Target vs Actual",
                "Targets, actuals of the same measure, remaining target and achievement % by scope.",
                with(target, "dimension"), f -> targets(f, f.dimension())).choice("dimension", "scope",
                        "scope|Scope and period", "month|Period", "salesperson|Salesperson"));
        d.add(def("target-achievement", SalesRevenueReports.TEAMS, "Sales Target Achievement",
                "Individual targets vs actual sales per representative.", List.of(PERIOD, SALESPERSON, TEAM),
                f -> targets(f, "salesperson")));
        d.add(def("sales-forecast", PLAN, "Sales Forecast",
                "Run rate, open orders, weighted quotations and agreement balances for the coming months.",
                List.of(BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, "limit"), this::forecast)
                .limit("Months", 6, 12));
        d.add(def("monthly-projection", PLAN, "Monthly Sales Projection",
                "Actual sales to date and seasonally adjusted projection for the rest of the year against target.", now,
                this::projection));
        d.add(def("target-planning", PLAN, "Sales Target Planning", "Planned monthly targets by scope.", target,
                this::targetPlan));
        d.add(def("sales-growth", PLAN, "Sales Growth Analysis", "Net sales per month across years and the year-on-year"
                + " growth.", with(now, "limit"), this::growth).asOf("Up to").limit("Years", 3, 10));
        d.add(def("demand-trend", PLAN, "Demand Trend Report",
                "Monthly quantity per product with its trend (growth per month) over the period.", with(STD, "limit"),
                this::demandTrend).limit(20));
        d.add(def("customer-demand-forecast", PLAN, "Customer Demand Forecast",
                "Expected next-month quantity per customer and product from the last six months.",
                with(now, "limit"), this::customerDemand).limit(200));
        d.add(def("sales-seasonality", PLAN, "Sales Seasonality", "Average sales per calendar month and the seasonal"
                + " index (100 = average month).", with(now, "measure", "limit"), this::seasonality).asOf("Up to")
                .choice("measure", "revenue", SalesRevenueReports.MEASURES).limit("Years", 3, 10));
        d.add(def("budget-vs-actual", PLAN, "Sales Budget vs Actual",
                "Monthly sales budget (the monthly revenue targets) against actual.", target, this::budget));
        return d;
    }

    // ------------------------------------------------------------------ targets

    /** The measures a target can be set on, as the Targets tab names them. */
    private static final Map<String, String> MEASURES = Map.of("revenue", "Revenue", "gross_profit", "Gross profit",
            "collection", "Collections", "order_value", "Order value", "new_customers", "New customers",
            "order_count", "Number of orders");
    private static final Set<String> COUNTS = Set.of("new_customers", "order_count");

    /** Targets whose period touches the report's, whatever they measure. */
    private List<Map<String, Object>> targetRows(Filter f) {
        Sql s = new Sql("SELECT t.*, to_char(t.month, 'YYYY-MM') AS ym FROM \"SalesTarget\" t WHERE t.\"organizationId\" = ?"
                + " AND t.month <= ? AND " + SalesTargetService.PERIOD_END + " >= ?", org(), f.to(), f.from());
        LEVELS.forEach((key, column) -> s.in("t.\"" + column + "\"", f.pick(key)));
        s.add(" ORDER BY t.month, t.id");
        List<Map<String, Object>> rows = db.rows(s.toString(), s.params);
        if (!access.canSeeCost()) {
            rows.removeIf(t -> "gross_profit".equals(t.get("metric")));
        }
        return rows;
    }

    /** What target {@code t} is set for: the filter keys of its branch, team, salesperson and category; none = the company. */
    private static Set<String> level(Map<String, Object> t) {
        Set<String> out = new LinkedHashSet<>();
        LEVELS.forEach((key, column) -> {
            if (t.get(column) != null) {
                out.add(key);
            }
        });
        return out;
    }

    /**
     * Targets set for one calendar month, for the reports that show a year month by month: a quarter's or a year's
     * target belongs to no single month of it.
     */
    private static List<Map<String, Object>> monthly(List<Map<String, Object>> targets) {
        return targets.stream().filter(t -> "month".equals(SalesTargetService.kind(t))).toList();
    }

    private static String measure(Map<String, Object> t) {
        return MEASURES.getOrDefault(str(t.get("metric")), "Revenue");
    }

    private static String period(Map<String, Object> t) {
        return "month".equals(SalesTargetService.kind(t)) ? str(t.get("ym")) : t.get("month") + " – "
                + SalesTargetService.end(t);
    }

    /** The value that most of {@code values} have; the first one on a tie. */
    private static String commonest(java.util.stream.Stream<String> values) {
        Map<String, Integer> count = new LinkedHashMap<>();
        values.forEach(v -> count.merge(v, 1, Integer::sum));
        return count.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
    }

    private static String levelKey(Map<String, Object> t) {
        return String.join("+", level(t));
    }

    /**
     * Those of {@code targets}, on one measure, that are about different sales and can be added up. The target of the
     * company, of a branch and of a salesperson there are about the same sales, and so are those of a month and of its
     * quarter. So each period counts once: with the company's target, or without one those of the widest level (a person's
     * before the one for a category of theirs) that has the most; and of periods that overlap the commonest kind counts,
     * then the one the report covers most of.
     */
    private static Set<Map<String, Object>> addable(List<Map<String, Object>> targets, Filter f) {
        Map<String, List<Map<String, Object>>> periods = new LinkedHashMap<>();
        for (Map<String, Object> t : targets) {
            periods.computeIfAbsent(t.get("month") + "/" + SalesTargetService.end(t), k -> new ArrayList<>()).add(t);
        }
        Map<String, Long> kinds = periods.values().stream().collect(java.util.stream.Collectors.groupingBy(p ->
                SalesTargetService.kind(p.getFirst()), java.util.stream.Collectors.counting()));
        List<List<Map<String, Object>>> order = new ArrayList<>(periods.values());
        order.sort(Comparator.comparing((List<Map<String, Object>> p) -> -kinds.get(SalesTargetService.kind(p.getFirst())))
                .thenComparing(p -> -covered(p.getFirst(), f)));
        Set<Map<String, Object>> out = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        List<Map<String, Object>> taken = new ArrayList<>();
        for (List<Map<String, Object>> p : order) {
            if (taken.stream().noneMatch(o -> overlap(o, p.getFirst()))) {
                taken.add(p.getFirst());
                int widest = p.stream().mapToInt(t -> level(t).size()).min().orElseThrow();
                String level = commonest(p.stream().filter(t -> level(t).size() == widest).map(
                        SalesPlanningReports::levelKey));
                p.stream().filter(t -> levelKey(t).equals(level)).forEach(out::add);
            }
        }
        return out;
    }

    private static boolean overlap(Map<String, Object> a, Map<String, Object> b) {
        return !SalesTargetService.start(a).isAfter(SalesTargetService.end(b)) && !SalesTargetService.start(b).isAfter(
                SalesTargetService.end(a));
    }

    /** The share of the period of target {@code t} that lies in the report's. */
    private static double covered(Map<String, Object> t, Filter f) {
        LocalDate from = SalesTargetService.start(t);
        LocalDate to = SalesTargetService.end(t);
        long inside = ChronoUnit.DAYS.between(from.isBefore(f.from()) ? f.from() : from, to.isAfter(f.to()) ? f.to() : to) + 1;
        return (double) inside / (ChronoUnit.DAYS.between(from, to) + 1);
    }

    /** Names of what targets are set for. */
    private Map<String, String> scopeNames(List<Map<String, Object>> targets) {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, Dim> e : Map.of(BRANCH, Dim.BRANCH, TEAM, Dim.TEAM, SALESPERSON, Dim.SALESPERSON, CATEGORY,
                Dim.CATEGORY).entrySet()) {
            out.putAll(facts.names(e.getValue(), targets.stream().map(t -> str(t.get(LEVELS.get(e.getKey())))).toList()));
        }
        return out;
    }

    private static String scopeLabel(Map<String, Object> t, Map<String, String> names) {
        List<String> parts = new ArrayList<>();
        for (String column : List.of("salespersonId", "teamId", "branchId", "productCategoryId")) {
            if (t.get(column) != null) {
                parts.add(names.getOrDefault(str(t.get(column)), "?"));
            }
        }
        return parts.isEmpty() ? "Company" : String.join(" · ", parts);
    }

    /**
     * Every target against the actual of its own measure over its own period, exactly as the Targets tab shows it; or per
     * period or salesperson those of their targets that can be added up ({@link #addable}). Units of different measures are
     * never added: the totals cover the one measure of the report, or its revenue targets, and of those the rows that are
     * about different sales, which {@code inTotal} marks.
     */
    Report targets(Filter f, String dimension) {
        boolean people = "salesperson".equals(dimension);
        boolean byPeriod = "month".equals(dimension);
        List<Map<String, Object>> targets = targetRows(f);
        if (people) {
            targets.removeIf(t -> t.get("salespersonId") == null);
        }
        targetService.fillAll(targets);
        Map<String, String> names = scopeNames(targets);
        Set<String> measures = new LinkedHashSet<>();
        targets.forEach(t -> measures.add(measure(t)));
        LocalDate today = BusinessZone.today();
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> t : targets) {
            groups.computeIfAbsent(measure(t) + "|" + (byPeriod ? period(t) : t.get(people ? "salespersonId" : "id")),
                    k -> new ArrayList<>()).add(t);
        }
        // the sales of two people are not the same, so each of them has their own
        Set<Map<String, Object>> counted = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (people) {
            groups.values().forEach(g -> counted.addAll(addable(g, f)));
        } else {
            measures.forEach(m -> counted.addAll(addable(targets.stream().filter(t -> m.equals(measure(t))).toList(), f)));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean apart = false;
        for (List<Map<String, Object>> all : groups.values()) {
            Map<String, Object> t = all.getFirst();
            Set<Map<String, Object>> parts = addable(all, f);
            apart |= !people && !byPeriod && !counted.contains(t) || parts.size() < all.size();
            Map<String, Object> g = Obj.of("label", byPeriod ? period(t) : people ? names.getOrDefault(str(t.get(
                    "salespersonId")), "?") : scopeLabel(t, names), "measure", measure(t), "month", people || byPeriod ? null
                            : period(t), "inTotal", parts.stream().anyMatch(counted::contains) ? "Yes" : "No");
            for (Map<String, Object> part : parts) {
                add(g, "target", dec(part.get("amount")));
                add(g, "due", SalesTargetService.due(part, today));
                add(g, "actual", dec(part.get("actualAmount")));
                add(g, "targetQty", dec(part.get("quantity")));
                add(g, "actualQty", dec(part.get("actualQuantity")));
                g.put("open", !SalesTargetService.end(part).isBefore(today) || Boolean.TRUE.equals(g.get("open")));
            }
            achievement(g);
            rows.add(g);
        }
        String unit = rows.stream().anyMatch(r -> "number".equals(unit(str(r.get("measure"))))) ? "number" : "money";
        List<String> spec = new ArrayList<>(List.of("label|" + (byPeriod ? "Period" : people ? "Salesperson" : "Scope")
                + "|text", "measure|Measure|text"));
        if (!people && !byPeriod) {
            spec.add("month|Period|text");
        }
        spec.addAll(List.of("target|Target|" + unit, "due|Target to date|" + unit, "actual|Actual|" + unit,
                "remaining|Remaining|" + unit, "achievement|Achieved %|percent"));
        if (rows.stream().anyMatch(r -> dec(r.get("targetQty")).signum() != 0)) {
            spec.addAll(List.of("targetQty|Target qty|qty", "actualQty|Actual qty|qty",
                    "qtyAchievement|Qty achieved %|percent"));
        }
        spec.add("status|Status|status");
        String summed = measures.size() == 1 ? measures.iterator().next() : measures.contains("Revenue") ? "Revenue" : null;
        List<Map<String, Object>> added = rows.stream().filter(r -> "Yes".equals(r.get("inTotal")) && r.get("measure").equals(
                summed)).toList();
        if (summed != null && added.size() < rows.size()) {
            rows.stream().filter(r -> !r.get("measure").equals(summed)).forEach(r -> r.put("inTotal", "No"));
            spec.add("inTotal|In total|status");
        }
        Report rep = table(rows, spec.toArray(String[]::new)).total("label", "Total");
        if (summed != null) {
            Map<String, Object> t = new LinkedHashMap<>();
            for (String k : List.of("target", "due", "actual", "targetQty", "actualQty")) {
                t.put(k, num(SalesReportKit.sum(added, k)));
            }
            achievement(t);
            rep.totals(t, "target", "due", "actual", "remaining", "achievement", "targetQty", "actualQty",
                    "qtyAchievement");
            rep.kpi("target", "Target", t.get("target"), unit(summed)).kpi("due", "Target to date", t.get("due"),
                    unit(summed)).kpi("actual", "Achieved", t.get("actual"), unit(summed))
                    .kpi("achievement", "Achievement", t.get("achievement"), "percent")
                    .kpi("remaining", "Remaining", t.get("remaining"), unit(summed));
            if (SalesReportKit.sum(added, "remaining").compareTo(dec(t.get("remaining"))) > 0) {
                rep.note("In the total, sales above one target make up for what is missing on another.");
            }
        }
        if (apart || rows.stream().anyMatch(r -> "No".equals(r.get("inTotal")) && r.get("measure").equals(summed))) {
            rep.note(OVERLAP);
        }
        rep.kpi("achieved", "Targets met", rows.stream().filter(r -> "achieved".equals(r.get("status"))).count(),
                "count");
        rep.chart("bar", "label", bar("target", "Target"), bar("actual", "Actual"));
        if (byPeriod) {
            rep.chartData(added);
        } else {
            rep.chartTop(added, "target", 20);
        }
        if (measures.size() > 1) {
            rep.note(summed == null ? "The targets have different measures, so there is no total." : REVENUE_ONLY);
        }
        return targets.isEmpty() ? rep.note(NO_TARGETS) : rep;
    }

    private static final String OVERLAP = "Targets about the same sales are not added together: that of a month and of its"
            + " quarter, or that of a branch and of the company.";

    private static final String REVENUE_ONLY = "Totals and chart cover the revenue targets only; targets on other"
            + " measures are in the table.";

    private static final String NO_TARGETS = "No sales targets in this period — set them under Sales → Commissions &"
            + " Targets.";

    private static void add(Map<String, Object> row, String key, BigDecimal v) {
        row.put(key, num(dec(row.get(key)).add(v)));
    }

    /** What is left, the share reached, and whether that is enough for the days that have passed. */
    private static void achievement(Map<String, Object> r) {
        BigDecimal target = dec(r.get("target"));
        BigDecimal actual = dec(r.get("actual"));
        r.put("remaining", num(target.subtract(actual).max(BigDecimal.ZERO)));
        r.put("achievement", pct(actual, target));
        r.put("qtyAchievement", pct(dec(r.get("actualQty")), dec(r.get("targetQty"))));
        r.put("status", SalesTargetService.status(target, actual, dec(r.get("due")), Boolean.TRUE.equals(r.remove(
                "open"))));
    }

    private static String unit(String measure) {
        return COUNTS.stream().anyMatch(c -> MEASURES.get(c).equals(measure)) ? "number" : "money";
    }

    Report targetPlan(Filter f) {
        List<Map<String, Object>> all = targetRows(f);
        List<Map<String, Object>> targets = monthly(all);
        Map<String, String> names = scopeNames(targets);
        List<Map<String, Object>> revenue = targets.stream().filter(t -> "Revenue".equals(measure(t))).toList();
        Set<Map<String, Object>> addable = addable(revenue, f);
        List<String> months = Bucket.MONTH.keys(f.from(), f.to());
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        Map<String, BigDecimal> total = new HashMap<>();
        for (Map<String, Object> t : targets) {
            Map<String, Object> r = rows.computeIfAbsent(measure(t) + "|" + scopeLabel(t, names) + "|" + level(t), k -> {
                Map<String, Object> n = Obj.of("label", scopeLabel(t, names), "measure", measure(t), "total", 0);
                months.forEach(m -> n.put("c_" + m, 0));
                return n;
            });
            for (String k : List.of("c_" + t.get("ym"), "total")) {
                add(r, k, dec(t.get("amount")));
                if (addable.contains(t)) {
                    total.merge(k, dec(t.get("amount")), BigDecimal::add);
                }
            }
        }
        String unit = targets.stream().anyMatch(t -> COUNTS.contains(str(t.get("metric")))) ? "number" : "money";
        Report rep = new Report().col("label", "Scope", "text").col("measure", "Measure", "text");
        List<Map<String, Object>> data = new ArrayList<>();
        for (String m : months) {
            Object v = num(total.get("c_" + m));
            rep.col("c_" + m, m, unit).total("c_" + m, v);
            data.add(Obj.of("label", m, "value", v));
        }
        rep.col("total", "Total", unit).rows(new ArrayList<>(rows.values())).total("total", num(total.get("total")))
                .total("label", "Total revenue");
        rep.kpi("total", "Planned sales", rep.totals.get("total"), "money").kpi("scopes", "Target lines", rows.size(),
                "count").kpi("other", "Targets for other periods", all.size() - targets.size(), "count");
        if (addable.size() < revenue.size()) {
            rep.note(OVERLAP);
        }
        if (revenue.size() < targets.size()) {
            rep.note(REVENUE_ONLY);
        }
        if (targets.size() < all.size()) {
            rep.note("Targets for a week, a quarter, a year or other dates are not planned by month. Sales Target vs"
                    + " Actual shows them.");
        }
        rep.chart("bar", "label", bar("value", "Planned")).chartData(data);
        return all.isEmpty() ? rep.note(NO_TARGETS) : rep;
    }

    /** Revenue targets by month, and the level they were taken from ({@code null}: what the filter picks; "+": several). */
    private record Plan(Map<String, BigDecimal> months, String level) {

        BigDecimal of(String month) {
            return months.getOrDefault(month, BigDecimal.ZERO);
        }

        BigDecimal total() {
            return months.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /**
     * The monthly revenue targets the sales of the filter are measured by, for the months touching {@code [from, to]}. With
     * a branch, team, salesperson or category picked: the targets set for exactly those. Without one: the company's, or, in a
     * month it has none, those of the level that has the most, which together stand for the company ({@link #addable}). Null
     * when the filter picks something no target is set for (a customer, a product, a channel).
     */
    private Plan planned(Filter f, LocalDate from, LocalDate to) {
        if (f.search() != null || !LEVELS.keySet().containsAll(f.picks().keySet())) {
            return null;
        }
        List<Map<String, Object>> targets = monthly(targetRows(f.withPeriod(from, to))).stream()
                .filter(t -> "Revenue".equals(measure(t))).toList();
        Set<String> wanted = f.picks().keySet();
        java.util.Collection<Map<String, Object>> counted = wanted.isEmpty() ? addable(targets, f.withPeriod(from, to))
                : targets.stream().filter(t -> level(t).equals(wanted)).toList();
        Map<String, BigDecimal> months = new HashMap<>();
        counted.forEach(t -> months.merge(str(t.get("ym")), dec(t.get("amount")), BigDecimal::add));
        List<String> levels = counted.stream().map(SalesPlanningReports::levelKey).distinct().toList();
        return new Plan(months, !wanted.isEmpty() ? null : levels.size() == 1 ? levels.getFirst() : "+");
    }

    /**
     * The target the overview measures its net sales by: the monthly targets of the period. Null when the filter has none,
     * and for a period that does not begin with a month: a week has no share of a month's target.
     */
    BigDecimal overviewTarget(Filter f) {
        Plan p = f.from().getDayOfMonth() == 1 ? planned(f, f.from(), f.to()) : null;
        return p == null ? null : p.total();
    }

    private static final Map<String, String> BUDGET_NOTES = Map.of(
            "", "Budget = the monthly revenue targets of the company.",
            BRANCH, "The company has no monthly revenue target, so the budget is the sum of the branch targets.",
            TEAM, "The company has no monthly revenue target, so the budget is the sum of the team targets.",
            SALESPERSON, "The company has no monthly revenue target, so the budget is the sum of the salesperson targets.",
            CATEGORY, "The company has no monthly revenue target, so the budget is the sum of the product category"
                    + " targets.");

    Report budget(Filter f) {
        Plan plan = planned(f, f.from(), f.to());
        Map<String, Map<String, Object>> act = new HashMap<>();
        facts.aggregate(f, Dim.MONTH).forEach(r -> act.put(str(r.get("k0")), r));
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal cumB = BigDecimal.ZERO;
        BigDecimal cumA = BigDecimal.ZERO;
        for (String m : Bucket.MONTH.keys(f.from(), f.to())) {
            BigDecimal b = plan.of(m);
            BigDecimal a = dec(act.getOrDefault(m, Map.of()).get("revenue"));
            cumB = cumB.add(b);
            cumA = cumA.add(a);
            rows.add(Obj.of("label", m, "budget", money(b), "actual", money(a), "variance", money(a.subtract(b)),
                    "variancePercent", pct(a.subtract(b), b), "cumBudget", money(cumB), "cumActual", money(cumA)));
        }
        Report rep = table(rows, "label|Month|text", "budget|Budget|money", "actual|Actual|money",
                "variance|Variance|money", "variancePercent|Variance %|percent", "cumBudget|Budget so far|money",
                "cumActual|Actual so far|money").sumTotals("budget", "actual", "variance").total("label", "Total");
        rep.total("variancePercent", pct(cumA.subtract(cumB), cumB));
        rep.kpi("budget", "Budget", rep.totals.get("budget"), "money")
                .kpi("actual", "Actual", rep.totals.get("actual"), "money")
                .kpi("variance", "Variance", rep.totals.get("variance"), "money")
                .kpi("achievement", "Budget achieved", pct(cumA, cumB), "percent");
        rep.per(Bucket.MONTH).chart("combo", "label", bar("budget", "Budget"), bar("actual", "Actual"),
                line("cumActual", "Actual so far"));
        rep.note(plan.months().isEmpty()
                ? "No monthly revenue targets in this period — set them under Sales → Commissions & Targets."
                : plan.level() == null ? "Budget = the monthly revenue targets set for exactly the chosen filters."
                        : BUDGET_NOTES.getOrDefault(plan.level(), "Where the company has no monthly revenue target, the"
                                + " budget is the sum of those of its branches, teams, salespeople or categories."));
        if (f.from().getDayOfMonth() != 1 || f.to().getDayOfMonth() != f.to().lengthOfMonth()) {
            rep.note("The budget is that of whole months, also when the period starts or ends within one.");
        }
        return rep;
    }

    // ------------------------------------------------------------------ forecasts

    Report forecast(Filter f) {
        Map<String, Object> fc = analytics.forecast(f.limit(), f);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> months = new ArrayList<>((List<Map<String, Object>>) fc.get("months"));
        months.forEach(m -> m.put("label", m.get("month")));
        Report rep = table(months, "label|Month|text", "runRate|Run rate|money", "invoiced|Invoiced so far|money",
                "openOrders|Open orders|money", "weightedQuotations|Weighted quotations|money",
                "agreements|Agreements|money", "expected|Expected sales|money").sumTotals("runRate", "invoiced",
                        "openOrders", "weightedQuotations", "agreements", "expected").total("label", "Total");
        rep.kpi("expected", "Expected sales", rep.totals.get("expected"), "money")
                .kpi("runRate", "Monthly run rate", months.isEmpty() ? null : months.getFirst().get("runRate"), "money")
                .kpi("orders", "Open order book", rep.totals.get("openOrders"), "money")
                .kpi("conversion", "Quotation conversion (90 d)", fc.get("conversionRate"), "percent");
        rep.stacked("bar", "label", bar("invoiced", "Invoiced so far"), bar("openOrders", "Open orders"),
                bar("weightedQuotations", "Weighted quotations"), bar("agreements", "Agreements"));
        if (f.picked(BRANCH)) {
            rep.note("Agreements belong to no branch, so they are left out of a branch's forecast.");
        }
        return rep.note("Expected = the larger of the run rate and what is invoiced or committed (invoices of this month +"
                + " orders + weighted quotations + agreements).");
    }

    /**
     * What an average January, February, … was, over the whole months from {@code start} on.
     *
     * @param start the first month with a sale, null without one: the months before it say nothing about the season
     * @param months how many of each calendar month there were
     * @param mean the average of the calendar months known
     */
    private record Season(LocalDate start, LocalDate end, Map<Integer, BigDecimal> average, Map<Integer, Integer> months,
            BigDecimal mean) {

        /** The month against an average one (1 = average); 1 as long as the history is too short to tell. */
        BigDecimal index(int month) {
            return average.size() < 12 || mean.signum() <= 0 ? BigDecimal.ONE
                    : average.get(month).divide(mean, 4, RoundingMode.HALF_UP);
        }
    }

    /** The season of {@code measure} over the {@code years} before the month {@code asOf} is in. */
    private Season season(Filter f, LocalDate asOf, int years, String measure) {
        LocalDate until = asOf.plusDays(1).withDayOfMonth(1);
        LocalDate end = until.minusDays(1);
        Map<String, BigDecimal> known = new java.util.TreeMap<>();
        facts.aggregate(f.withPeriod(until.minusYears(years), end), Dim.MONTH).forEach(r -> known.put(str(r.get("k0")),
                dec(r.get(measure))));
        Map<Integer, BigDecimal> average = new HashMap<>();
        Map<Integer, Integer> months = new HashMap<>();
        if (known.isEmpty()) {
            return new Season(null, end, average, months, BigDecimal.ZERO);
        }
        LocalDate start = LocalDate.parse(known.keySet().iterator().next() + "-01");
        for (String k : Bucket.MONTH.keys(start, end)) {
            int m = Integer.parseInt(k.substring(5, 7));
            average.merge(m, known.getOrDefault(k, BigDecimal.ZERO), BigDecimal::add);
            months.merge(m, 1, Integer::sum);
        }
        average.replaceAll((m, sum) -> sum.divide(BigDecimal.valueOf(months.get(m)), 4, RoundingMode.HALF_UP));
        BigDecimal mean = average.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(average.size()), 4, RoundingMode.HALF_UP);
        return new Season(start, end, average, months, mean);
    }

    private static String monthName(int m) {
        return Month.of(m).getDisplayName(TextStyle.SHORT, Locale.ENGLISH);
    }

    Report projection(Filter f) {
        LocalDate asOf = f.asOf();
        LocalDate first = asOf.withDayOfYear(1);
        LocalDate thisMonth = asOf.withDayOfMonth(1);
        LocalDate back = thisMonth.minusMonths(3);
        Map<String, BigDecimal> act = new HashMap<>();
        facts.aggregate(f.withPeriod(back.isBefore(first) ? back : first, asOf), Dim.MONTH).forEach(r -> act.put(str(r.get(
                "k0")), dec(r.get("revenue"))));
        Season season = season(f, thisMonth.minusDays(1), 3, "revenue");
        // a month at average season, from the last three full months in business
        BigDecimal sold = BigDecimal.ZERO;
        BigDecimal weight = BigDecimal.ZERO;
        for (LocalDate m = back; m.isBefore(thisMonth); m = m.plusMonths(1)) {
            if (season.start() != null && !m.isBefore(season.start())) {
                sold = sold.add(act.getOrDefault(Bucket.MONTH.key(m), BigDecimal.ZERO));
                weight = weight.add(season.index(m.getMonthValue()));
            }
        }
        BigDecimal soFar = act.getOrDefault(Bucket.MONTH.key(asOf), BigDecimal.ZERO);
        BigDecimal days = BigDecimal.valueOf(asOf.lengthOfMonth());
        BigDecimal passed = BigDecimal.valueOf(asOf.getDayOfMonth());
        BigDecimal base = weight.signum() > 0 ? sold.divide(weight, 2, RoundingMode.HALF_UP).max(BigDecimal.ZERO)
                : soFar.multiply(days).divide(passed, 2, RoundingMode.HALF_UP);
        Plan plan = planned(f, first, first.plusYears(1).minusDays(1));
        boolean target = plan != null && !plan.months().isEmpty();
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal cum = BigDecimal.ZERO;
        for (int m = 1; m <= 12; m++) {
            LocalDate d = first.withMonth(m);
            String k = Bucket.MONTH.key(d);
            BigDecimal actual = act.getOrDefault(k, BigDecimal.ZERO);
            BigDecimal usual = base.multiply(season.index(m)).setScale(2, RoundingMode.HALF_UP);
            BigDecimal projected = d.isBefore(thisMonth) ? actual : d.isAfter(thisMonth) ? usual
                    : actual.add(usual.multiply(days.subtract(passed)).divide(days, 2, RoundingMode.HALF_UP));
            cum = cum.add(projected);
            Map<String, Object> r = Obj.of("label", monthName(m) + " " + d.getYear(), "actual", d.isAfter(asOf) ? null
                    : money(actual), "projected", money(projected), "basis", d.isBefore(thisMonth) ? "actual"
                            : d.isAfter(thisMonth) ? "projection" : "month_to_date", "cumulative", money(cum));
            r.put("seasonalIndex", season.start() == null ? null : num(season.index(m).multiply(BigDecimal.valueOf(100))));
            if (target) {
                r.put("target", money(plan.of(k)));
                r.put("gap", money(projected.subtract(plan.of(k))));
            }
            rows.add(r);
        }
        List<String> spec = new ArrayList<>(List.of("label|Month|text", "actual|Actual|money",
                "projected|Actual / projected|money", "basis|Basis|status", "seasonalIndex|Season index|number"));
        if (target) {
            spec.addAll(List.of("target|Target|money", "gap|vs target|money"));
        }
        spec.add("cumulative|Cumulative|money");
        Report rep = table(rows, spec.toArray(String[]::new)).sumTotals("actual", "projected").total("label", "Full year");
        rep.kpi("ytd", "Actual year to date", rep.totals.get("actual"), "money")
                .kpi("projected", "Projected full year", rep.totals.get("projected"), "money");
        rep.chart("combo", "label", bar("actual", "Actual"), line("projected", "Projected"));
        if (target) {
            rep.sumTotals("target", "gap").kpi("target", "Full-year target", rep.totals.get("target"), "money")
                    .kpi("gap", "Projected vs target", pct(dec(rep.totals.get("projected")), dec(rep.totals.get(
                            "target"))), "percent");
            rep.chart("combo", "label", bar("actual", "Actual"), line("projected", "Projected"), line("target",
                    "Target"));
        }
        return rep.note("Projection = the average of the last three full months without their season × each month's"
                + " season index. The current month = its sales so far plus the usual sales of its remaining days.")
                .note("The season index comes from the last three years. It stays at 100 until there is a full year of"
                        + " sales.");
    }

    /** Years side by side, month by month. A year or month still running is compared with the same days a year earlier. */
    Report growth(Filter f) {
        LocalDate to = f.asOf();
        int last = to.getYear();
        int first = last - Math.max(2, f.limit()) + 1;
        Map<String, BigDecimal> by = new HashMap<>();
        facts.aggregate(f.withPeriod(LocalDate.of(first, 1, 1), to), Dim.MONTH).forEach(r -> by.put(str(r.get("k0")),
                dec(r.get("revenue"))));
        LocalDate then = to.minusYears(1);
        boolean whole = to.getDayOfMonth() == to.lengthOfMonth();
        BigDecimal sameDays = whole ? by.getOrDefault(Bucket.MONTH.key(then), BigDecimal.ZERO)
                : dec(facts.totals(f.withPeriod(then.withDayOfMonth(1), then)).get("revenue"));
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal earlier = BigDecimal.ZERO;
        for (int m = 1; m <= 12; m++) {
            Map<String, Object> r = Obj.of("label", monthName(m));
            for (int y = first; y <= last; y++) {
                r.put("y" + y, y == last && m > to.getMonthValue() ? null : money(by.getOrDefault(String.format(
                        "%04d-%02d", y, m), BigDecimal.ZERO)));
            }
            if (m <= to.getMonthValue()) {
                BigDecimal prev = m == to.getMonthValue() ? sameDays : dec(r.get("y" + (last - 1)));
                earlier = earlier.add(prev);
                r.put("yoy", pct(dec(r.get("y" + last)).subtract(prev), prev.abs()));
            }
            rows.add(r);
        }
        Report rep = new Report().col("label", "Month", "text");
        List<Series> series = new ArrayList<>();
        List<String> years = new ArrayList<>();
        for (int y = first; y <= last; y++) {
            rep.col("y" + y, String.valueOf(y), "money");
            series.add(y == last ? bar("y" + y, String.valueOf(y)) : line("y" + y, String.valueOf(y)));
            years.add("y" + y);
        }
        rep.col("yoy", "Growth %", "percent").rows(rows).sumTotals(years.toArray(String[]::new)).total("label", "Total");
        BigDecimal cur = dec(rep.totals.get("y" + last));
        rep.total("yoy", pct(cur.subtract(earlier), earlier.abs()));
        rep.kpi("current", "Year to date", money(cur), "money").kpi("previous", "Same days a year earlier",
                money(earlier), "money").kpi("growth", "Growth", rep.totals.get("yoy"), "percent");
        // over whole years only, from the first one with sales
        int end = to.getDayOfYear() == to.lengthOfYear() ? last : last - 1;
        int start = first;
        while (start < end && dec(rep.totals.get("y" + start)).signum() <= 0) {
            start++;
        }
        BigDecimal was = dec(rep.totals.get("y" + start));
        BigDecimal is = dec(rep.totals.get("y" + end));
        if (end > start && was.signum() > 0 && is.signum() > 0) {
            double yearly = Math.pow(is.doubleValue() / was.doubleValue(), 1.0 / (end - start)) - 1;
            rep.kpi("cagr", "Average growth per year", num(BigDecimal.valueOf(yearly * 100).setScale(1,
                    RoundingMode.HALF_UP)), "percent", start + "–" + end);
        }
        rep.chart = new SalesReportKit.Chart("combo", "label", series, false);
        return whole ? rep : rep.note("The running month and year are compared with the same days a year earlier.");
    }

    Report demandTrend(Filter f) {
        Report m = facts.matrix(f, Dim.PRODUCT, Dim.MONTH, "baseQty", 0, null);
        // a service charge is not demand for anything
        m.rows.removeIf(r -> String.valueOf(r.get("k0")).startsWith(SalesReportFacts.CHARGE));
        List<String> whole = Bucket.MONTH.keys(f.from(), f.to()).stream().filter(k -> {
            LocalDate d = LocalDate.parse(k + "-01");
            return !d.isBefore(f.from()) && !d.plusMonths(1).minusDays(1).isAfter(f.to());
        }).toList();
        for (Map<String, Object> r : m.rows) {
            double[] ys = whole.stream().mapToDouble(k -> dec(r.get("c_" + k)).doubleValue()).toArray();
            double mean = Arrays.stream(ys).average().orElse(0);
            Object trend = ys.length < 2 || mean <= 0 ? null : num(BigDecimal.valueOf(slope(ys) / mean * 100).setScale(1,
                    RoundingMode.HALF_UP));
            r.put("trend", trend);
            r.put("direction", trend == null ? "unknown" : dec(trend).compareTo(BigDecimal.valueOf(2)) > 0 ? "up"
                    : dec(trend).compareTo(BigDecimal.valueOf(-2)) < 0 ? "down" : "flat");
        }
        m.col("trend", "Trend % / month", "percent").col("direction", "Direction", "status");
        m.kpi("products", "Products", m.rows.size(), "count")
                .kpi("up", "Rising demand", m.rows.stream().filter(r -> "up".equals(r.get("direction"))).count(), "count")
                .kpi("down", "Falling demand", m.rows.stream().filter(r -> "down".equals(r.get("direction"))).count(),
                        "count");
        return m.only(SalesReportKit.top(m.rows, f.rows())).note("Quantities are in each product's base unit. Trend = the"
                + " change per month ÷ the average month, over the whole months of the period.");
    }

    /** Least-squares slope of evenly spaced points. */
    static double slope(double[] ys) {
        int n = ys.length;
        if (n < 2) {
            return 0;
        }
        double mx = (n - 1) / 2.0;
        double my = Arrays.stream(ys).average().orElse(0);
        double num = 0;
        double den = 0;
        for (int i = 0; i < n; i++) {
            num += (i - mx) * (ys[i] - my);
            den += (i - mx) * (i - mx);
        }
        return num / den;
    }

    Report customerDemand(Filter f) {
        LocalDate end = f.asOf().withDayOfMonth(1).minusDays(1);
        LocalDate start = end.withDayOfMonth(1).minusMonths(5);
        List<String> months = Bucket.MONTH.keys(start, end);
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> c : facts.aggregateWhere(f.withPeriod(start, end), " AND f.\"itemType\" <> 'charge'",
                Dim.CUSTOMER, Dim.PRODUCT, Dim.UOM, Dim.MONTH)) {
            Map<String, Object> r = rows.computeIfAbsent(c.get("k0") + "|" + c.get("k1") + "|" + c.get("k2"), x -> Obj.of(
                    "customer", c.get("label"), "product", c.get("label1"), "unit", c.get("label2"), "partnerId",
                    c.get("k0")));
            r.put("m_" + c.get("k3"), c.get("soldQty"));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows.values()) {
            double[] ys = months.stream().mapToDouble(m -> dec(r.get("m_" + m)).doubleValue()).toArray();
            double avg = Arrays.stream(ys).average().orElse(0);
            double last3 = (ys[5] + ys[4] + ys[3]) / 3.0;
            double sl = slope(ys);
            Map<String, Object> o = Obj.of("customer", r.get("customer"), "product", r.get("product"), "unit",
                    r.get("unit"), "avg", num(BigDecimal.valueOf(avg)), "lastMonth", num(BigDecimal.valueOf(ys[5])),
                    "activeMonths", Arrays.stream(ys).filter(v -> v > 0).count(), "trend", sl > 0.05 * Math.max(avg, 1e-9)
                            ? "up" : sl < -0.05 * Math.max(avg, 1e-9) ? "down" : "flat", "forecast", num(BigDecimal
                                    .valueOf(Math.max(0, 0.6 * last3 + 0.4 * avg + sl))));
            o.put("total", num(BigDecimal.valueOf(Arrays.stream(ys).sum())));
            o.put("label", r.get("customer") + " · " + r.get("product"));
            SalesReportKit.drill(o, "customer-history", "partnerId", r.get("partnerId") == null ? SalesReportKit.NONE
                    : r.get("partnerId"));
            out.add(o);
        }
        out.sort(SalesReportKit.byDesc("forecast"));
        List<Map<String, Object>> shown = SalesReportKit.top(out, f.rows());
        Report rep = table(shown, "customer|Customer|text", "product|Product|text", "unit|Unit|text",
                "total|Last 6 months|qty", "avg|Monthly average|qty", "lastMonth|Last month|qty",
                "activeMonths|Months bought|count", "trend|Trend|status", "forecast|Next month forecast|qty")
                .top(shown.size(), out.size());
        rep.kpi("pairs", "Customer × product", out.size(), "count")
                .kpi("rising", "Rising", out.stream().filter(r -> "up".equals(r.get("trend"))).count(), "count")
                .kpi("falling", "Falling", out.stream().filter(r -> "down".equals(r.get("trend"))).count(), "count");
        rep.chart("hbar", "label", bar("forecast", "Next month"), bar("avg", "Monthly average")).chartTop(out, "forecast",
                15);
        return rep.note("Forecast = 60 % of the average of the last three whole months + 40 % of the average of the last six"
                + " + the change per month.");
    }

    Report seasonality(Filter f) {
        String measure = f.measure();
        Season s = season(f, f.asOf(), f.limit(), measure);
        String type = "quantity".equals(measure) ? "qty" : "documents".equals(measure) ? "number" : "money";
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            BigDecimal avg = s.average().get(m);
            Object index = avg == null || s.mean().signum() <= 0 ? null : num(avg.multiply(BigDecimal.valueOf(100))
                    .divide(s.mean(), 1, RoundingMode.HALF_UP));
            rows.add(Obj.of("label", monthName(m), "average", avg == null ? null : "money".equals(type) ? money(avg)
                    : num(avg), "years", s.months().getOrDefault(m, 0), "index", index, "season", index == null ? "unknown"
                            : dec(index).compareTo(BigDecimal.valueOf(110)) > 0 ? "peak"
                                    : dec(index).compareTo(BigDecimal.valueOf(90)) < 0 ? "low" : "normal"));
        }
        Report rep = table(rows, "label|Month|text", "average|Average month|" + type, "years|Years of data|count",
                "index|Seasonal index|number", "season|Season|status");
        List<Map<String, Object>> known = rows.stream().filter(r -> r.get("index") != null)
                .sorted(SalesReportKit.byDesc("index")).toList();
        rep.kpi("peak", "Peak month", known.isEmpty() ? null : known.getFirst().get("index"), "number", known.isEmpty() ? null
                : str(known.getFirst().get("label"))).kpi("low", "Lowest month", known.isEmpty() ? null
                        : known.getLast().get("index"), "number", known.isEmpty() ? null : str(known.getLast().get(
                                "label"))).kpi("avg", "Average month", "money".equals(type) ? money(s.mean())
                                        : num(s.mean()), type)
                .kpi("months", "Months of data", s.months().values().stream().mapToInt(Integer::intValue).sum(), "count");
        rep.chart("combo", "label", area("average", "Average month"), line("index", "Seasonal index"));
        return rep.note("Only whole months count, from the first one with a sale. Index 100 = an average month.");
    }
}
