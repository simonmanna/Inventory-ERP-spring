package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.common.BusinessZone;
import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Building blocks of the sales report center (ADR-S057): the shared filter, the report result (columns, rows, totals,
 * KPI tiles, chart hint), report definitions and a small SQL builder. Every report returns the same shape so one web
 * viewer renders, charts, exports and prints them all.
 */
public final class SalesReportKit {

    static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    // filter keys of a report: what its controls are called in the catalog
    static final String PERIOD = "period";
    static final String AS_OF = "asOf";
    static final String BRANCH = "branch";
    static final String SALESPERSON = "salesperson";
    static final String TEAM = "team";
    static final String CUSTOMER = "customer";
    static final String CUSTOMER_CATEGORY = "customerCategory";
    static final String PRODUCT = "product";
    static final String CATEGORY = "category";
    static final String ITEM_TYPE = "itemType";
    static final String CHANNEL = "channel";
    static final String PAYMENT_MODE = "paymentMode";
    static final String STATUS = "status";
    static final String SEARCH = "search";

    /** A picked value that stands for "not set": documents without a branch, sales without a salesperson. */
    static final String NONE = "none";

    /** Rows a list report sends to the screen, and to a file. Its totals always cover every match. */
    static final int SCREEN_ROWS = 2000;
    static final int FILE_ROWS = 20_000;

    /** Period columns a pivot has at most. */
    static final int MAX_COLUMNS = 366;

    private SalesReportKit() {}

    // ------------------------------------------------------------------ result model

    /**
     * @param type {@code text}, {@code date}, {@code money}, {@code number}, {@code qty}, {@code percent},
     *     {@code days}, {@code status} or {@code count}
     */
    public record Column(String key, String label, String type) {}

    /** A KPI tile above the report. {@code type} as for {@link Column}. */
    public record Kpi(String key, String label, Object value, String type, String hint) {}

    /** @param kind {@code bar}, {@code line} or {@code area} (composed charts mix them) */
    public record Series(String key, String label, String kind) {}

    /**
     * Chart hint for the viewer's graphical mode.
     *
     * @param kind {@code bar}, {@code hbar}, {@code line}, {@code area}, {@code pie}, {@code combo} or {@code none}
     * @param x row key on the category axis
     */
    public record Chart(String kind, String x, List<Series> series, boolean stacked) {}

    /** One choice of a filter control. */
    public record Option(String id, String name) {}

    /**
     * How a filter control behaves in one report.
     *
     * @param label the control's name in this report ({@code null}: its usual name)
     * @param fallback the value that applies while nothing is chosen
     * @param options the choices; empty when the control has its own list (customers, products, …) or is typed
     * @param max the largest number allowed
     */
    public record Param(String label, Object fallback, List<Option> options, Integer max) {

        Map<String, Object> describe() {
            return Obj.of("label", label, "default", fallback, "options", options, "max", max);
        }

        /** {@code value}, or the fallback when nothing is chosen; refused when it is not one of the options. */
        String check(String key, String value) {
            if (value == null) {
                return fallback == null ? null : fallback.toString();
            }
            if (!options.isEmpty() && options.stream().noneMatch(o -> o.id().equals(value))) {
                throw ApiException.badRequest(key + " must be one of: " + String.join(", ", options.stream()
                        .map(Option::id).toList()));
            }
            return value;
        }
    }

    private static final Param FREE = new Param(null, null, List.of(), null);

    /**
     * One report of the catalog.
     *
     * @param filters filter controls the report offers ({@code period}, {@code asOf}, {@code search}, the pickers of
     *     {@link Filter#PICKS}, {@code groupBy}, {@code dimension}, {@code compare}, {@code measure}, {@code threshold},
     *     {@code days}, {@code limit}); a parameter of any other control is dropped, never applied unseen
     * @param params labels, defaults and choices of the controls that need them, by filter key
     */
    public record Def(String key, String category, String title, String description, String permission,
            List<String> filters, Map<String, Param> params, Function<Filter, Report> run) {

        Map<String, Object> describe() {
            Map<String, Object> p = new LinkedHashMap<>();
            for (String k : filters) {
                if (params.containsKey(k)) {
                    p.put(k, params.get(k).describe());
                }
            }
            return Obj.of("key", key, "category", category, "title", title, "description", description, "permission",
                    permission, "filters", filters, "params", p);
        }

        boolean offers(String filter) {
            return filters.contains(filter);
        }

        Param param(String filter) {
            return params.getOrDefault(filter, FREE);
        }

        Def set(String filter, Param p) {
            if (!filters.contains(filter)) {
                throw new IllegalStateException(key + " does not offer the filter " + filter);
            }
            Map<String, Param> m = new LinkedHashMap<>(params);
            m.put(filter, p);
            return new Def(key, category, title, description, permission, filters, Map.copyOf(m), run);
        }

        /** The number of rows (or months) shown while none is chosen. */
        Def limit(int fallback) {
            return set("limit", new Param(null, fallback, List.of(), 500));
        }

        Def limit(String label, int fallback, int max) {
            return set("limit", new Param(label, fallback, List.of(), max));
        }

        Def days(String label, int fallback) {
            return set("days", new Param(label, fallback, List.of(), 3650));
        }

        Def threshold(String label, int fallback) {
            return set("threshold", new Param(label, fallback, List.of(), null));
        }

        /** What the "as of" date means in this report. */
        Def asOf(String label) {
            return set(AS_OF, new Param(label, null, List.of(), null));
        }

        /** A choice between {@code options} ({@code "id|Name"}); {@code fallback} applies while nothing is chosen. */
        Def choice(String filter, String fallback, String... options) {
            return set(filter, new Param(null, fallback, options(options), null));
        }

        Def groupBy(Bucket fallback) {
            return choice("groupBy", fallback.id(), "day|Day", "week|Week", "month|Month", "quarter|Quarter",
                    "year|Year");
        }
    }

    /** Options from {@code "id|Name"}. */
    static List<Option> options(String... spec) {
        return Arrays.stream(spec).map(s -> {
            String[] p = s.split("[|]");
            return new Option(p[0], p.length > 1 ? p[1] : label(p[0]));
        }).toList();
    }

    /** Mutable result; {@link #toMap()} is the wire shape. */
    public static final class Report {
        final List<Column> columns = new ArrayList<>();
        final List<Map<String, Object>> rows = new ArrayList<>();
        final Map<String, Object> totals = new LinkedHashMap<>();
        final List<Kpi> kpis = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        Chart chart = new Chart("none", null, List.of(), false);
        /** Chart points when they differ from the table rows (pivots, status splits); null = the rows. */
        List<Map<String, Object>> chartData;
        /** Set when the table holds fewer rows than match: which ones, how many, and how many there are. */
        Map<String, Object> cut;
        /** Set when the chart shows only the largest of its points: how many, and how many there are. */
        Map<String, Object> chartCut;
        /** The period the figures are compared with. */
        Map<String, Object> compared;
        /** What a row of a list by period stands for; null in any other report. */
        Bucket per;

        Report col(String key, String label, String type) {
            columns.add(new Column(key, label, type));
            return this;
        }

        Report kpi(String key, String label, Object value, String type) {
            kpis.add(new Kpi(key, label, value, type, null));
            return this;
        }

        Report kpi(String key, String label, Object value, String type, String hint) {
            kpis.add(new Kpi(key, label, value, type, hint));
            return this;
        }

        Report chart(String kind, String x, Series... series) {
            chart = new Chart(kind, x, List.of(series), false);
            return this;
        }

        Report stacked(String kind, String x, Series... series) {
            chart = new Chart(kind, x, List.of(series), true);
            return this;
        }

        Report note(String n) {
            notes.add(n);
            return this;
        }

        Report chartData(List<Map<String, Object>> data) {
            chartData = data;
            return this;
        }

        /** The {@code n} largest of {@code data} by {@code key} as the chart's points. */
        Report chartTop(List<Map<String, Object>> data, String key, int n) {
            List<Map<String, Object>> sorted = new ArrayList<>(data);
            sorted.sort(byDesc(key));
            chartCut = data.size() > n ? Obj.of("shown", n, "of", data.size()) : null;
            return chartData(SalesReportKit.top(sorted, n));
        }

        Report rows(List<Map<String, Object>> r) {
            rows.addAll(r);
            return this;
        }

        Report total(String key, Object value) {
            totals.put(key, value);
            return this;
        }

        /** Totals over every match, from {@code all}; the table may show fewer rows. */
        Report totals(Map<String, Object> all, String... keys) {
            for (String k : keys) {
                totals.put(k, all.get(k));
            }
            return this;
        }

        /** Keeps only {@code shown}, the first rows of the ranked table, once the totals are taken over all of them. */
        Report only(List<Map<String, Object>> shown) {
            int all = rows.size();
            List<Map<String, Object>> kept = List.copyOf(shown);
            rows.clear();
            rows.addAll(kept);
            return top(kept.size(), all);
        }

        /** Says that each row is one {@code bucket} of the period; {@link #finish} then leaves out the empty ones. */
        Report per(Bucket bucket) {
            per = bucket;
            return this;
        }

        /**
         * The last step, when the figures are complete and only what the caller may see is left. The rows have to add
         * up to the total under them for everybody who reads them:
         *
         * <p>A list by period keeps the periods in which something happened. A company's first year of days began with
         * hundreds of zeros, and the few that made up the total were not to be found among them. The chart keeps all.
         *
         * <p>Where a customer of two days, or an invoice with two products, is in two rows and once in the total, it
         * says so.
         */
        Report finish() {
            if (per != null) {
                List<Map<String, Object>> all = List.copyOf(rows);
                if (rows.removeIf(r -> columns.stream().noneMatch(c -> AMOUNTS.contains(c.type())
                        && dec(r.get(c.key())).signum() != 0))) {
                    chartData = chartData == null ? all : chartData;
                    note(unlisted(per));
                }
            }
            if (cut == null && columns.stream().anyMatch(c -> "count".equals(c.type())
                    && totals.get(c.key()) instanceof Number n && sum(rows, c.key()).compareTo(dec(n)) > 0)) {
                note("A customer, invoice or return that is in several rows counts once in the total.");
            }
            return this;
        }

        /** Names the period the figures are compared with. */
        Report compared(Filter previous) {
            compared = Obj.of("from", previous.from(), "to", previous.to());
            return this;
        }

        /** Says that the table and chart show the first {@code shown} of {@code all} ranked rows; the totals cover all. */
        Report top(int shown, long all) {
            return cut("top", shown, all);
        }

        /** Says that the table shows the latest {@code shown} of {@code all} documents; totals and charts cover all. */
        Report latest(int shown, long all) {
            return cut("latest", shown, all);
        }

        /** Says that the table shows the first {@code shown} of {@code all} rows, as sorted; totals and charts cover all. */
        Report first(int shown, long all) {
            return cut("first", shown, all);
        }

        private Report cut(String kind, int shown, long all) {
            if (all > shown) {
                cut = Obj.of("kind", kind, "shown", shown, "of", all);
            }
            return this;
        }

        /** The sentence for {@link #cut}, for a file; the screen writes its own in the user's language. */
        String cutNote() {
            if (cut == null) {
                return null;
            }
            String shown = String.format("%,d", ((Number) cut.get("shown")).longValue());
            String of = String.format("%,d", ((Number) cut.get("of")).longValue());
            return "top".equals(cut.get("kind")) ? "Top " + shown + " of " + of + ". Totals and shares cover all " + of + "."
                    : "The " + cut.get("kind") + " " + shown + " of " + of + " rows. Totals cover all " + of + ".";
        }

        /** Totals of the money / number / qty / count columns (sum of rows). */
        Report sumTotals(String... keys) {
            for (String k : keys) {
                totals.put(k, num(rows.stream().map(r -> dec(r.get(k))).reduce(BigDecimal.ZERO, BigDecimal::add)));
            }
            return this;
        }

        /** SG-1: drop cost and margin from the table, totals, KPIs and chart. */
        Report stripCost() {
            columns.removeIf(c -> SalesAccess.isCostField(c.key()));
            kpis.removeIf(c -> SalesAccess.isCostField(c.key()));
            // a table with one measure per row names it in "key"
            rows.removeIf(r -> r.get("key") instanceof String k && SalesAccess.isCostField(k));
            rows.forEach(r -> r.keySet().removeIf(SalesAccess::isCostField));
            totals.keySet().removeIf(SalesAccess::isCostField);
            if (chartData != null) {
                chartData.forEach(r -> r.keySet().removeIf(SalesAccess::isCostField));
            }
            chart = new Chart(chart.kind(), chart.x(), chart.series().stream()
                    .filter(s -> !SalesAccess.isCostField(s.key())).toList(), chart.stacked());
            return this;
        }

        Map<String, Object> toMap(Def def, Filter f) {
            Map<String, Object> m = Obj.of("key", def.key(), "category", def.category(), "title", def.title(),
                    "description", def.description(), "from", f.from(), "to", f.to(), "columns", columns, "rows", rows,
                    "totals", totals, "kpis", kpis, "chart", chart);
            m.put("notes", notes);
            m.put("chartData", chartData);
            m.put("filters", def.filters());
            m.put("asOf", f.asOf());
            m.put("cut", cut);
            m.put("chartCut", chartCut);
            m.put("compared", compared);
            m.put("generatedAt", java.time.Instant.now());
            return m;
        }
    }

    /** Column types that hold an amount; a percentage of nothing is no figure. */
    private static final Set<String> AMOUNTS = Set.of("money", "number", "qty", "count");

    /** What a list by {@code per} says when it leaves out the ones in which nothing happened. */
    static String unlisted(Bucket per) {
        return label(per.id()) + "s without activity are not listed.";
    }

    /** Report with {@code rows} and columns given as {@code "key|Label|type"}. */
    static Report table(List<Map<String, Object>> rows, String... spec) {
        Report r = new Report();
        for (String c : spec) {
            String[] p = c.split("[|]");
            r.col(p[0], p[1], p.length > 2 ? p[2] : "text");
        }
        return r.rows(rows);
    }

    /** The first {@code limit} rows; all of them without a limit. */
    static List<Map<String, Object>> top(List<Map<String, Object>> rows, Integer limit) {
        return limit == null || rows.size() <= limit ? rows : new ArrayList<>(rows.subList(0, limit));
    }

    /** Rows grouped by {@code key}: count plus the sums of {@code sums}, keyed {@code label}. */
    static List<Map<String, Object>> group(List<Map<String, Object>> rows, Function<Map<String, Object>, Object> key,
            String... sums) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Object k = key.apply(r);
            Map<String, Object> g = out.computeIfAbsent(String.valueOf(k), x -> {
                Map<String, Object> n = Obj.of("label", k == null ? "(none)" : k, "count", 0);
                for (String s : sums) {
                    n.put(s, 0);
                }
                return n;
            });
            g.put("count", ((Number) g.get("count")).intValue() + 1);
            for (String s : sums) {
                g.put(s, num(dec(g.get(s)).add(dec(r.get(s)))));
            }
        }
        return new ArrayList<>(out.values());
    }

    static Series bar(String key, String label) {
        return new Series(key, label, "bar");
    }

    static Series line(String key, String label) {
        return new Series(key, label, "line");
    }

    static Series area(String key, String label) {
        return new Series(key, label, "area");
    }

    /** A name as the title of a column or a series: what a cell calls "(none)" is "Not assigned" on the screen. */
    static String heading(String name) {
        return "(none)".equals(name) ? "Not assigned" : name;
    }

    // ------------------------------------------------------------------ filter

    /** Time buckets of the {@code groupBy} filter. */
    enum Bucket {
        DAY, WEEK, MONTH, QUARTER, YEAR;

        String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        static Bucket of(String v, Bucket fallback) {
            if (blank(v)) {
                return fallback;
            }
            try {
                return valueOf(v.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("groupBy must be one of: day, week, month, quarter, year");
            }
        }

        /** SQL key of a date expression. */
        String sql(String date) {
            return switch (this) {
                case DAY -> "to_char(" + date + ", 'YYYY-MM-DD')";
                case WEEK -> "to_char(date_trunc('week', " + date + ")::date, 'YYYY-MM-DD')";
                case MONTH -> "to_char(" + date + ", 'YYYY-MM')";
                case QUARTER -> "to_char(" + date + ", 'YYYY-\"Q\"Q')";
                case YEAR -> "to_char(" + date + ", 'YYYY')";
            };
        }

        String key(LocalDate d) {
            return switch (this) {
                case DAY -> d.toString();
                case WEEK -> d.with(DayOfWeek.MONDAY).toString();
                case MONTH -> d.toString().substring(0, 7);
                case QUARTER -> d.getYear() + "-Q" + d.get(IsoFields.QUARTER_OF_YEAR);
                case YEAR -> String.valueOf(d.getYear());
            };
        }

        /** The first day of the bucket with this {@link #key}. */
        LocalDate first(String key) {
            return switch (this) {
                case DAY, WEEK -> LocalDate.parse(key);
                case MONTH -> LocalDate.parse(key + "-01");
                case QUARTER -> LocalDate.of(Integer.parseInt(key.substring(0, 4)),
                        Integer.parseInt(key.substring(6)) * 3 - 2, 1);
                case YEAR -> LocalDate.of(Integer.parseInt(key), 1, 1);
            };
        }

        /** The first day of the bucket {@code d} lies in. */
        LocalDate start(LocalDate d) {
            return switch (this) {
                case DAY -> d;
                case WEEK -> d.with(DayOfWeek.MONDAY);
                case MONTH -> d.withDayOfMonth(1);
                case QUARTER -> d.withDayOfMonth(1).withMonth(((d.getMonthValue() - 1) / 3) * 3 + 1);
                case YEAR -> d.withDayOfYear(1);
            };
        }

        /** {@code d} moved {@code n} buckets on; back when negative. */
        LocalDate plus(LocalDate d, int n) {
            return switch (this) {
                case DAY -> d.plusDays(n);
                case WEEK -> d.plusWeeks(n);
                case MONTH -> d.plusMonths(n);
                case QUARTER -> d.plusMonths(3L * n);
                case YEAR -> d.plusYears(n);
            };
        }

        /** Bucket keys covering {@code [from, to]} in order (a report covers at most ten years). */
        List<String> keys(LocalDate from, LocalDate to) {
            List<String> out = new ArrayList<>();
            for (LocalDate d = start(from); !d.isAfter(to); d = plus(d, 1)) {
                out.add(key(d));
            }
            return out;
        }

        /** {@link #keys} for a table with one column per bucket: at most a year of days. */
        List<String> columns(LocalDate from, LocalDate to) {
            List<String> k = keys(from, to);
            if (k.size() > MAX_COLUMNS) {
                throw ApiException.badRequest("This report has one column per " + id() + ", and the period has " + k.size()
                        + ". Choose a longer grouping or a shorter period.");
            }
            return k;
        }

        String label(String key) {
            return this == WEEK ? "Wk " + key : key;
        }
    }

    /**
     * What the days of a period stand for, and so how far back the period lies it is compared with: {@code months} or
     * {@code days}, or as many days as it has while both are 0. In January the same days are "this month", "this quarter" and
     * "this year", so a page says which of them was chosen; the days alone decide only where nobody said it.
     */
    record Span(String id, int months, int days) {

        static final Span DAY = new Span("day", 0, 1);
        static final Span WEEK = new Span("week", 0, 7);
        static final Span MONTH = new Span("month", 1, 0);
        static final Span QUARTER = new Span("quarter", 3, 0);
        static final Span YEAR = new Span("year", 12, 0);
        /** Any days, such as the last 7: compared with as many before them. */
        static final Span DAYS = new Span("days", 0, 0);
        private static final List<Span> NAMED = List.of(DAY, WEEK, MONTH, QUARTER, YEAR, DAYS);

        /** What {@code [from, to]} is called in a request. */
        static Span named(String id, LocalDate from, LocalDate to) {
            Span span = NAMED.stream().filter(s -> s.id.equals(id)).findFirst().orElseThrow(() -> ApiException.badRequest(
                    "span must be one of: day, week, month, quarter, year, days"));
            if (!span.before(from, to)[1].isBefore(from)) {
                throw ApiException.badRequest("The period is longer than one " + id);
            }
            return span;
        }

        /**
         * What {@code [from, to]} most likely stands for. From a Monday on it is a week, unless it starts a month that is
         * still in its first week; from the 1st on a month, a quarter, a year or several whole months.
         */
        static Span of(LocalDate from, LocalDate to) {
            long n = length(from, to);
            boolean first = from.getDayOfMonth() == 1;
            if (n == 1) {
                return DAY;
            }
            if (from.getDayOfWeek() == DayOfWeek.MONDAY && (n == 7 || n < 7 && !first)) {
                return WEEK;
            }
            if (!first) {
                return DAYS;
            }
            int whole = (int) ChronoUnit.MONTHS.between(from, to.withDayOfMonth(1)) + 1;
            if (whole == 1) {
                return MONTH;
            }
            if (whole <= 3 && from.getMonthValue() % 3 == 1) {
                return QUARTER;
            }
            if (whole == 12 || whole < 12 && from.getMonthValue() == 1) {
                return YEAR;
            }
            return monthEnd(to) ? new Span("months", whole, 0) : DAYS;
        }

        private static long length(LocalDate from, LocalDate to) {
            return ChronoUnit.DAYS.between(from, to) + 1;
        }

        /**
         * The days {@code [from, to]} is compared with: the period before it, or the same stretch of it while this one is
         * still running (1 to 22 December: 1 to 22 November). Whole months are compared with whole months.
         */
        LocalDate[] before(LocalDate from, LocalDate to) {
            if (months == 0) {
                long back = days > 0 ? days : length(from, to);
                return new LocalDate[] {from.minusDays(back), to.minusDays(back)};
            }
            LocalDate end = to.minusMonths(months);
            return new LocalDate[] {from.minusMonths(months), monthEnd(to) ? end.with(TemporalAdjusters.lastDayOfMonth()) : end};
        }
    }

    private static boolean monthEnd(LocalDate day) {
        return day.plusDays(1).getDayOfMonth() == 1;
    }

    /**
     * The shared report filter. An unset field means "no filter". Default period: the current year to date.
     *
     * @param span what the period stands for, as the page said it; see {@link #span()}
     * @param picks the chosen values of the pickers, by filter key ({@link #PICKS}); each may hold several values and
     *     {@link #NONE}
     * @param search words that must all appear in the row (number, customer, product, …)
     * @param threshold numeric parameter (discount %, margin %)
     * @param days day parameter (inactivity, follow-up, due soon)
     * @param limit top-N
     * @param asOf the day a snapshot is taken at
     * @param cap the most rows a list returns ({@link #SCREEN_ROWS} or {@link #FILE_ROWS})
     */
    public record Filter(LocalDate from, LocalDate to, Span span, Map<String, List<String>> picks, String search,
            String groupBy, String dimension, String compare, BigDecimal threshold, Integer days, Integer limit,
            String measure, LocalDate asOf, int cap) {

        /** Pickers: filter key → request parameter, a comma separated list on the wire. */
        static final Map<String, String> PICKS = new LinkedHashMap<>();

        static {
            PICKS.put(BRANCH, "branchId");
            PICKS.put(SALESPERSON, "salespersonId");
            PICKS.put(TEAM, "teamId");
            PICKS.put(CUSTOMER, "partnerId");
            PICKS.put(CUSTOMER_CATEGORY, "customerCategoryId");
            PICKS.put(PRODUCT, "productId");
            PICKS.put(CATEGORY, "categoryId");
            PICKS.put(ITEM_TYPE, "itemType");
            PICKS.put(CHANNEL, "channel");
            PICKS.put(PAYMENT_MODE, "paymentMode");
            PICKS.put(STATUS, "status");
        }

        /** The other parameters a report run accepts. */
        private static final Set<String> OTHER = Set.of("from", "to", "span", SEARCH, "groupBy", "dimension",
                "compare", "threshold", "days", "limit", "measure", AS_OF, "format");

        /** The most values one picker takes; more would be a list nobody can check. */
        private static final int MAX_PICKS = 200;

        private static final int MAX_SEARCH = 100;

        /** A threshold is a percentage: a longer number is no question anyone has. */
        private static final BigDecimal MAX_THRESHOLD = new BigDecimal(1_000_000);

        private static final int MAX_SCALE = 10;

        /** The plain filter of a period: everything sold in it. */
        static Filter of(LocalDate from, LocalDate to) {
            return new Filter(from, to, null, Map.of(), null, null, null, null, null, null, null, null, to, SCREEN_ROWS);
        }

        static Filter parse(Map<String, String> q) {
            Map<String, String> p = q == null ? Map.of() : q;
            for (String k : p.keySet()) {
                if (!OTHER.contains(k) && !PICKS.containsValue(k)) {
                    throw ApiException.badRequest("Unknown report parameter: " + k);
                }
            }
            LocalDate to = blank(p.get("to")) ? BusinessZone.today() : SalesDb.date(p.get("to"));
            LocalDate from = blank(p.get("from")) ? to.withDayOfYear(1) : SalesDb.date(p.get("from"));
            if (from.isAfter(to)) {
                throw ApiException.badRequest("from must be on or before to");
            }
            if (from.plusYears(10).isBefore(to)) {
                throw ApiException.badRequest("The report period cannot exceed 10 years");
            }
            Span span = !blank(p.get("span")) ? Span.named(p.get("span").trim(), from, to) : blank(p.get("from")) ? Span.YEAR
                    : null;
            Map<String, List<String>> picks = new LinkedHashMap<>();
            PICKS.forEach((key, param) -> {
                List<String> v = values(p.get(param));
                if (v.size() > MAX_PICKS) {
                    throw ApiException.badRequest(param + " takes at most " + MAX_PICKS + " values");
                }
                if (!v.isEmpty()) {
                    picks.put(key, CHANNEL.equals(key) ? v.stream().map(c -> SalesReportFacts.CHANNEL_ALIASES
                            .getOrDefault(c, c)).distinct().toList() : v);
                }
            });
            String search = blank(p.get(SEARCH)) ? null : p.get(SEARCH).trim().replaceAll("\\s+", " ");
            if (search != null && search.length() > MAX_SEARCH) {
                throw ApiException.badRequest("search takes at most " + MAX_SEARCH + " characters");
            }
            BigDecimal threshold;
            try {
                threshold = blank(p.get("threshold")) ? null : new BigDecimal(p.get("threshold").trim());
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("threshold must be a number");
            }
            if (threshold != null && (threshold.scale() > MAX_SCALE || threshold.abs().compareTo(MAX_THRESHOLD) > 0)) {
                throw ApiException.badRequest("threshold must be a number between -" + MAX_THRESHOLD + " and "
                        + MAX_THRESHOLD);
            }
            String compare = nz(p.get("compare"));
            return new Filter(from, to, span, picks, search, nz(p.get("groupBy")), nz(p.get("dimension")),
                    // links saved before 2026-12 say previous_period
                    "previous_period".equals(compare) ? "previous" : compare, threshold, whole(p, "days"), whole(p, "limit"),
                    nz(p.get("measure")),
                    blank(p.get(AS_OF)) ? null : SalesDb.date(p.get(AS_OF)), SCREEN_ROWS);
        }

        private static String nz(String v) {
            return blank(v) ? null : v.trim();
        }

        private static List<String> values(String v) {
            return blank(v) ? List.of() : Arrays.stream(v.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                    .distinct().toList();
        }

        private static Integer whole(Map<String, String> p, String key) {
            if (blank(p.get(key))) {
                return null;
            }
            try {
                return Integer.valueOf(p.get(key).trim());
            } catch (NumberFormatException e) {
                throw ApiException.badRequest(key + " must be a whole number");
            }
        }

        /**
         * The filter report {@code def} runs with. A value of a control the report does not offer is dropped, so nothing
         * applies unseen; the report's defaults fill what was not chosen; a choice it does not know is refused. A
         * snapshot is taken today unless the report lets the user pick the day.
         */
        Filter forReport(Def def) {
            LocalDate today = BusinessZone.today();
            Map<String, List<String>> kept = new LinkedHashMap<>();
            picks.forEach((k, v) -> {
                if (def.offers(k)) {
                    v.forEach(x -> def.param(k).check(PICKS.get(k), x));
                    kept.put(k, v);
                }
            });
            boolean period = def.offers(PERIOD);
            LocalDate t = period ? to : today;
            return new Filter(period ? from : today.withDayOfYear(1), t, period ? span : null, kept,
                    def.offers(SEARCH) ? search : null,
                    text(def, "groupBy", groupBy), text(def, "dimension", dimension), text(def, "compare", compare),
                    !def.offers("threshold") ? null : threshold != null ? threshold
                            : new BigDecimal(def.param("threshold").fallback().toString()),
                    number(def, "days", days, 0), number(def, "limit", limit, 1), text(def, "measure", measure),
                    def.offers(AS_OF) && asOf != null ? asOf : t.isAfter(today) ? today : t, cap);
        }

        private static String text(Def def, String key, String v) {
            return def.offers(key) ? def.param(key).check(key, v) : null;
        }

        private static Integer number(Def def, String key, Integer v, int min) {
            if (!def.offers(key)) {
                return null;
            }
            Param p = def.param(key);
            return v == null ? (Integer) p.fallback() : Math.max(min, Math.min(p.max(), v));
        }

        /** The chosen values of picker {@code key}; empty = all. */
        List<String> pick(String key) {
            return picks.getOrDefault(key, List.of());
        }

        boolean picked(String key) {
            return picks.containsKey(key);
        }

        /** The one value chosen for {@code key}, or null when none or several are. */
        String only(String key) {
            List<String> v = pick(key);
            return v.size() == 1 && !NONE.equals(v.getFirst()) ? v.getFirst() : null;
        }

        /** The same filter with {@code values} picked for {@code key}. */
        Filter with(String key, List<String> values) {
            Map<String, List<String>> p = new LinkedHashMap<>(picks);
            p.put(key, List.copyOf(values));
            return new Filter(from, to, span, p, search, groupBy, dimension, compare, threshold, days, limit, measure, asOf,
                    cap);
        }

        /** The same filter without the picker {@code key}. */
        Filter without(String key) {
            Map<String, List<String>> p = new LinkedHashMap<>(picks);
            p.remove(key);
            return new Filter(from, to, span, p, search, groupBy, dimension, compare, threshold, days, limit, measure, asOf,
                    cap);
        }

        /** The same filter limited to the caller's branch scope, which never holds documents without a branch. */
        Filter inScope(Set<String> allowed) {
            List<String> wanted = picked(BRANCH) ? pick(BRANCH).stream().filter(allowed::contains).toList()
                    : List.copyOf(allowed);
            // An empty list means "all branches" to the query builders, so an empty scope must match nothing.
            return with(BRANCH, wanted.isEmpty() ? List.of("-") : wanted);
        }

        /** The same filter over other days. */
        Filter withPeriod(LocalDate f, LocalDate t) {
            return over(f, t, null);
        }

        private Filter over(LocalDate f, LocalDate t, Span s) {
            return new Filter(f, t, s, picks, search, groupBy, dimension, compare, threshold, days, limit, measure, asOf,
                    cap);
        }

        /** The same filter for a file, which holds far more rows than a screen. */
        Filter forFile() {
            return new Filter(from, to, span, picks, search, groupBy, dimension, compare, threshold, days, limit, measure,
                    asOf, FILE_ROWS);
        }

        /** What the period stands for: what the page said, else what its days look like. */
        @Override
        public Span span() {
            return span == null ? Span.of(from, to) : span;
        }

        /**
         * The period before this one ({@link Span#before}), or the same dates a year earlier ({@code compare=previous_year}).
         * Days still to come have no sales, so they are not compared.
         */
        Filter previous() {
            LocalDate end = end();
            LocalDate[] p = "previous_year".equals(compare) ? new LocalDate[] {from.minusYears(1), end.minusYears(1)}
                    : span().before(from, end);
            return over(p[0], p[1], span());
        }

        /** The last day of the period that has come. */
        LocalDate end() {
            LocalDate today = BusinessZone.today();
            return to.isAfter(today) && !from.isAfter(today) ? today : to;
        }

        /** The time grouping chosen, or the report's own. */
        Bucket bucket() {
            return Bucket.of(groupBy, Bucket.MONTH);
        }

        /** The grouping that gives a chart of the period between a few and some forty points. */
        Bucket trend() {
            long days = ChronoUnit.DAYS.between(from, to) + 1;
            return days <= 45 ? Bucket.DAY : days <= 184 ? Bucket.WEEK : days <= 1130 ? Bucket.MONTH : Bucket.QUARTER;
        }

        /** Rows a detailed list shows: the number chosen on the screen, all of them in a file. */
        int rows() {
            return cap == FILE_ROWS || limit == null ? cap : Math.min(limit, cap);
        }

        /** The same filter with only the pickers {@code s} has a column for. */
        Filter within(Scope s) {
            Filter out = this;
            for (String k : picks.keySet()) {
                out = s.knows(k) ? out : out.without(k);
            }
            return out;
        }

        /** Only the picker {@code key} of this filter, over the same days. */
        Filter justPick(String key) {
            Filter plain = new Filter(from, to, span, Map.of(), null, null, null, null, null, days, limit, null, asOf,
                    cap);
            return picked(key) ? plain.with(key, pick(key)) : plain;
        }

        /** The same filter with a top-N, for a report that ranks without offering the choice. */
        Filter withLimit(Integer n) {
            return new Filter(from, to, span, picks, search, groupBy, dimension, compare, threshold, days, n, measure, asOf,
                    cap);
        }

        Filter withoutSearch() {
            return new Filter(from, to, span, picks, null, groupBy, dimension, compare, threshold, days, limit, measure, asOf,
                    cap);
        }
    }

    // ------------------------------------------------------------------ SQL

    /** SQL text and its positional parameters. */
    static final class Sql {
        final StringBuilder text = new StringBuilder();
        final List<Object> params = new ArrayList<>();

        Sql(String start, Object... p) {
            text.append(start);
            params.addAll(Arrays.asList(p));
        }

        /** {@code start}, whose every parameter is the organization; a question mark in a quoted text is none. */
        static Sql ofOrganization(String start) {
            Object[] p = new Object[(int) start.replaceAll("'[^']*'", "").chars().filter(c -> c == '?').count()];
            Arrays.fill(p, SalesDb.org());
            return new Sql(start, p);
        }

        Sql add(String part, Object... p) {
            text.append(part);
            params.addAll(Arrays.asList(p));
            return this;
        }

        /** Another query in this place, with its parameters. */
        Sql add(Sql part) {
            text.append(part.text);
            params.addAll(part.params);
            return this;
        }

        /** {@code AND expr = value}; nothing without a value. */
        Sql eq(String expr, Object value) {
            return value == null || blank(value.toString()) ? this : add(" AND " + expr + " = ?", value);
        }

        /**
         * {@code AND expr IN (values)}; {@link #NONE} among the values takes the rows where {@code expr} is not set.
         * {@code expr} is a column, or a condition with its column in braces:
         * {@code EXISTS (SELECT 1 FROM … WHERE … AND {x."productId"})}. Nothing when no value is chosen.
         */
        Sql in(String expr, List<String> values) {
            if (expr == null || values.isEmpty()) {
                return this;
            }
            int open = expr.indexOf('{');
            int close = expr.lastIndexOf('}');
            return open < 0 ? add(" AND " + oneOf(expr, values))
                    : add(" AND " + expr.substring(0, open) + oneOf(expr.substring(open + 1, close), values)
                            + expr.substring(close + 1));
        }

        /** {@link #in} for a value that is {@link SalesReportKit#workedOut worked out}. */
        Sql inWorkedOut(String expr, List<String> values) {
            return expr == null || values.isEmpty() || expr.indexOf('{') >= 0 ? in(expr, values)
                    : add(" AND " + workedOut(oneOf(expr, values)));
        }

        private String oneOf(String column, List<String> values) {
            List<String> ids = values.stream().filter(v -> !NONE.equals(v)).toList();
            params.addAll(ids);
            String in = ids.isEmpty() ? "" : column + " IN (" + SalesDb.marks(ids.size()) + ")";
            String unset = ids.size() < values.size() ? column + " IS NULL" : "";
            return in.isEmpty() || unset.isEmpty() ? in + unset : "(" + in + " OR " + unset + ")";
        }

        /** Every word of {@code search} appears in one of {@code exprs}. */
        Sql search(String search, List<String> exprs) {
            if (search == null || exprs.isEmpty()) {
                return this;
            }
            for (String word : search.split(" ")) {
                add(" AND " + workedOut(String.join(" OR ", exprs.stream().map(e -> e + " ILIKE ?").toList())));
                String like = "%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                exprs.forEach(e -> params.add(like));
            }
            return this;
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }

    /**
     * What the shared filter means for one kind of document: the date it belongs to, the column (or condition, see
     * {@link Sql#in}) of each picker, and the columns the search looks in. A report must not offer a picker its documents
     * have no column for: {@link #apply} refuses it, so that no filter is ever ignored without a word.
     */
    static final class Scope {
        final String date;
        final Map<String, String> columns = new LinkedHashMap<>();
        final List<String> searched = new ArrayList<>();

        /** @param date the timestamp or date the document is dated by; {@code null} for documents without a period */
        Scope(String date) {
            this.date = date;
        }

        Scope by(String filter, String column) {
            columns.put(filter, column);
            return this;
        }

        Scope search(String... exprs) {
            searched.addAll(Arrays.asList(exprs));
            return this;
        }

        /** The same scope dated by another column. */
        Scope dated(String other) {
            Scope s = new Scope(other);
            s.columns.putAll(columns);
            s.searched.addAll(searched);
            return s;
        }

        /** Whether picker {@code filter} means something for these documents. */
        boolean knows(String filter) {
            return columns.containsKey(filter);
        }
    }

    /**
     * {@code condition} on a value that is worked out, as the branch of a sale: that of the invoice, else of its order, else
     * of the invoice it corrects. Postgres has no statistics for one and expects it in one row of two hundred. With two such
     * conditions it expects a single row, finds thousands and compares each with every row of the next table, for twenty
     * seconds. A CASE it expects in every second row, so a filtered report takes no longer than the whole one.
     */
    static String workedOut(String condition) {
        return "(CASE WHEN " + condition + " THEN true ELSE false END)";
    }

    /** Pickers whose value every document stores itself, so Postgres knows how many rows have it and can use an index. */
    private static final Set<String> STORED = Set.of(CUSTOMER, PRODUCT);

    /** Appends the shared filter for {@code s}; the period applies when {@code withPeriod}. */
    static void apply(Sql sql, Filter f, Scope s, boolean withPeriod) {
        if (withPeriod && s.date != null) {
            sql.add(" AND company_between(" + s.date + ", ?, ?)", f.from(), f.to().plusDays(1));
        }
        for (Map.Entry<String, List<String>> pick : f.picks().entrySet()) {
            if (!s.knows(pick.getKey())) {
                throw new IllegalStateException("These documents cannot be filtered by " + pick.getKey());
            }
            String column = s.columns.get(pick.getKey());
            if (STORED.contains(pick.getKey())) {
                sql.in(column, pick.getValue());
            } else {
                sql.inWorkedOut(column, pick.getValue());
            }
        }
        sql.search(f.search(), s.searched);
    }

    /**
     * A list read from the database: the same query (its columns under the alias {@code x}) gives the rows a table shows
     * and the totals and groups over every match, so a long list is cut and its figures are not.
     */
    static final class Listing {
        private final SalesDb db;
        private final Sql query;

        Listing(SalesDb db, Sql query) {
            this.db = db;
            this.query = query;
        }

        /** The first {@code cap} rows in {@code order}. */
        List<Map<String, Object>> rows(String order, int cap) {
            return read("x.*", " ORDER BY " + order + " LIMIT " + cap);
        }

        /**
         * {@code count} and the named aggregates over every match. An aggregate is {@code "key|SQL"}, or just the name of
         * a column for its sum.
         */
        Map<String, Object> totals(String... aggregates) {
            return numbers(read("count(*) AS count" + select(aggregates), "").getFirst(), aggregates);
        }

        /** {@link #totals} per value of {@code key} (SQL), which is the row's {@code label}; largest count first. */
        List<Map<String, Object>> by(String key, String... aggregates) {
            List<Map<String, Object>> rows = read(key + " AS label, count(*) AS count" + select(aggregates),
                    " GROUP BY 1 ORDER BY 2 DESC, 1");
            rows.forEach(r -> numbers(r, aggregates));
            return rows;
        }

        /** {@link #by} per period, in date order, with the periods in which nothing happened. */
        List<Map<String, Object>> by(Bucket bucket, String date, Filter f, String... aggregates) {
            return fill(by(bucket.sql(date), aggregates), bucket, f, aggregates);
        }

        private List<Map<String, Object>> read(String select, String tail) {
            return db.rows("SELECT " + select + " FROM (" + query + ") x" + tail, query.params);
        }

        private static String select(String... aggregates) {
            StringBuilder s = new StringBuilder();
            for (String a : aggregates) {
                s.append(", ").append(a.contains("|") ? a.substring(a.indexOf('|') + 1) : "COALESCE(sum(x.\"" + a + "\"), 0)")
                        .append(" AS \"").append(key(a)).append('"');
            }
            return s.toString();
        }

        private static String key(String aggregate) {
            return aggregate.contains("|") ? aggregate.substring(0, aggregate.indexOf('|')) : aggregate;
        }

        private static Map<String, Object> numbers(Map<String, Object> row, String... aggregates) {
            for (String a : aggregates) {
                if (row.get(key(a)) instanceof Number n) {
                    row.put(key(a), num(dec(n)));
                }
            }
            return row;
        }

        /** Rows labelled by period key, with a row of zeros for each period that has none. */
        static List<Map<String, Object>> fill(List<Map<String, Object>> rows, Bucket bucket, Filter f,
                String... aggregates) {
            Map<Object, Map<String, Object>> known = new LinkedHashMap<>();
            rows.forEach(r -> known.put(r.get("label"), r));
            List<Map<String, Object>> out = new ArrayList<>();
            for (String k : bucket.keys(f.from(), f.to())) {
                Map<String, Object> r = known.getOrDefault(k, Obj.of("count", 0));
                for (String a : aggregates) {
                    if (r.get(key(a)) == null && !a.contains("avg(")) {
                        r.put(key(a), 0);
                    }
                }
                r.put("label", bucket.label(k));
                out.add(r);
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ numbers

    static Object money(BigDecimal v) {
        return JsNumbers.js((v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP));
    }

    static Object num(BigDecimal v) {
        return JsNumbers.js((v == null ? BigDecimal.ZERO : v).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros());
    }

    /** {@code part / whole × 100} with one decimal, or null when {@code whole} is zero. */
    static Object pct(BigDecimal part, BigDecimal whole) {
        return whole == null || whole.signum() == 0 ? null
                : JsNumbers.js(part.multiply(HUNDRED).divide(whole, 1, RoundingMode.HALF_UP));
    }

    static BigDecimal ratio(BigDecimal part, BigDecimal whole) {
        return whole == null || whole.signum() == 0 ? BigDecimal.ZERO : part.divide(whole, 6, RoundingMode.HALF_UP);
    }

    static BigDecimal sum(List<Map<String, Object>> rows, String key) {
        return rows.stream().map(r -> dec(r.get(key))).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static Comparator<Map<String, Object>> byDesc(String key) {
        return Comparator.comparing((Map<String, Object> r) -> dec(r.get(key))).reversed();
    }

    static Comparator<Map<String, Object>> byAsc(String key) {
        return Comparator.comparing((Map<String, Object> r) -> dec(r.get(key)));
    }

    /** Sets {@code _route} (drill-through to a document screen) on a row. */
    static Map<String, Object> route(Map<String, Object> row, String route) {
        row.put("_route", route);
        return row;
    }

    /** Sets {@code _drill} (drill-down into another report with extra filters) on a row. */
    static Map<String, Object> drill(Map<String, Object> row, String report, Object... params) {
        row.put("_drill", Obj.of("report", report, "params", Obj.of(params)));
        return row;
    }

    /** {@link #drill} into {@code report} for the days of the {@code bucket} with this key, those of {@code f} only. */
    static Map<String, Object> drill(Map<String, Object> row, String report, Bucket bucket, String key, Filter f) {
        LocalDate first = bucket.first(key);
        LocalDate last = bucket.plus(first, 1).minusDays(1);
        return drill(row, report, "from", first.isBefore(f.from()) ? f.from() : first, "to",
                last.isAfter(f.to()) ? f.to() : last);
    }

    /** A stored code in words: {@code not_paid} reads "Not paid", as in the table. */
    static String label(String s) {
        return s == null || s.isEmpty() ? "—" : Character.toUpperCase(s.charAt(0)) + s.substring(1).replace('_', ' ');
    }

    /** Whole days from {@code a} to {@code b} (dates or timestamps), or null. */
    static Long daysBetween(Object a, Object b) {
        LocalDate x = asDate(a);
        LocalDate y = asDate(b);
        return x == null || y == null ? null : ChronoUnit.DAYS.between(x, y);
    }

    static LocalDate asDate(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.time.Instant i) {
            return BusinessZone.day(i);
        }
        return SalesDb.date(v.toString());
    }
}
