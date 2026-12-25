package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.bar;
import static com.inventoryerp.sales.application.SalesReportKit.line;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.num;
import static com.inventoryerp.sales.application.SalesReportKit.pct;
import static com.inventoryerp.sales.application.SalesReportSet.STD;
import static com.inventoryerp.sales.application.SalesReportSet.def;
import static com.inventoryerp.sales.application.SalesReportSet.with;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportFacts.Split;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Revenue reports of the report center (ADR-S057): sales performance, customer, product, salesperson, discount and
 * profitability analyses — all read from {@link SalesReportFacts}, so their totals agree with each other and with the
 * dashboard. Totals always cover every match, also when a table shows only the first rows.
 */
@Component
@Order(1)
class SalesRevenueReports implements SalesReportSet {

    static final String PERF = "performance";
    static final String CUST = "customers";
    static final String PROD = "products";
    static final String TEAMS = "team";
    static final String PROFIT = "profitability";
    static final String DISC = "discounts";

    /** Choices of the {@code dimension} control over the sales fact. */
    static final String[] DIMENSIONS = {"customer|Customer", "product|Product", "category|Product category",
        "itemType|Item type", "customerCategory|Customer type", "branch|Branch", "salesperson|Salesperson",
        "team|Sales team", "channel|Sales channel", "paymentMode|Payment mode"};

    /** Choices of the {@code measure} control. */
    static final String[] MEASURES = {"revenue|Net sales", "quantity|Quantity", "margin|Gross profit",
        "discount|Discounts", "documents|Invoices"};

    private static final String ONLY_SALES = " AND f.type = 'sales_invoice'";

    private final SalesReportFacts facts;
    private final SalesDb db;

    SalesRevenueReports(SalesReportFacts facts, SalesDb db) {
        this.facts = facts;
        this.db = db;
    }

    @Override
    public List<Def> definitions() {
        List<Def> d = new ArrayList<>();
        // ---- performance
        d.add(def("sales-summary", PERF, "Sales Summary",
                "Gross sales, discounts, returns, net sales, tax, orders and average order value against the previous"
                        + " period.", with(STD, "compare"), this::summary));
        d.add(def("daily-sales", PERF, "Daily Sales", "Net sales by day with day-on-day change.", STD,
                f -> period(f, Bucket.DAY)));
        d.add(def("weekly-sales", PERF, "Weekly Sales", "Net sales by ISO week with week-on-week change.", STD,
                f -> period(f, Bucket.WEEK)));
        d.add(def("monthly-sales", PERF, "Monthly Sales", "Gross, discounts, tax and net sales by month with growth.",
                STD, f -> period(f, Bucket.MONTH)));
        d.add(def("quarterly-sales", PERF, "Quarterly Sales", "Sales performance by quarter.", STD,
                f -> period(f, Bucket.QUARTER)));
        d.add(def("annual-sales", PERF, "Annual Sales", "Sales revenue and growth by year.", STD,
                f -> period(f, Bucket.YEAR)));
        d.add(def("sales-comparison", PERF, "Sales Comparison",
                "Current vs previous period (or previous year) by branch, salesperson, product, category or customer.",
                with(STD, "dimension", "compare"), f -> comparison(f, dim(f))).choice("dimension", "branch", DIMENSIONS));
        d.add(def("sales-trend", PERF, "Sales Trend Analysis",
                "Monthly net sales with 3-month moving average, month-on-month and year-on-year growth.", STD,
                this::trend));
        d.add(def("sales-by-branch", PERF, "Sales by Branch", "Sales performance across branches.", STD,
                f -> facts.breakdown(f, Dim.BRANCH, true)));
        d.add(def("sales-by-salesperson", PERF, "Sales by Salesperson", "Sales generated by each representative.",
                STD, f -> facts.breakdown(f, Dim.SALESPERSON, true)));
        d.add(def("sales-by-channel", PERF, "Sales by Channel", "Sales orders, direct sales, point of sale, fleet"
                + " deliveries, projects, fees, recurring, intercompany and manual invoices.", STD,
                f -> facts.breakdown(f, Dim.CHANNEL, true)));
        d.add(def("sales-by-customer-type", PERF, "Sales by Customer Type", "Sales by customer category.", STD,
                f -> facts.breakdown(f, Dim.CUSTOMER_CATEGORY, true)));
        d.add(def("sales-matrix", PERF, "Sales Matrix",
                "Pivot of net sales or quantity: any dimension down, periods across.",
                with(STD, "dimension", "groupBy", "measure", "limit"), f -> facts.matrix(f, dim(f), time(f), f.measure(),
                        0, f.limit())).choice("dimension", "product", DIMENSIONS).choice("measure", "revenue", MEASURES)
                .limit(25));
        d.add(def("invoice-lines", PERF, "Sales Transactions",
                "Every invoiced product line with customer, salesperson, branch, quantity, price, discount and margin.",
                with(STD, "limit"), this::transactions).limit("Rows", 500, SalesReportKit.SCREEN_ROWS));
        // ---- customers
        d.add(def("customer-summary", CUST, "Customer Sales Summary", "Total sales per customer in the period.", STD,
                f -> facts.breakdown(f, Dim.CUSTOMER, false)));
        d.add(def("top-customers", CUST, "Top Customers", "Customers ranked by net sales, quantity or gross profit.",
                with(STD, "limit", "measure"), f -> ranking(f, Dim.CUSTOMER)).choice("measure", "revenue", MEASURES)
                .limit(10));
        d.add(def("least-active-customers", CUST, "Least Active Customers",
                "Customers whose purchases fell against the previous period, largest decline first.",
                with(STD, "compare", "limit"), this::leastActive).limit(50));
        d.add(def("customer-growth", CUST, "Customer Sales Growth", "Customer purchases compared across periods.",
                with(STD, "compare"), f -> comparison(f, Dim.CUSTOMER)));
        d.add(def("customer-frequency", CUST, "Customer Purchase Frequency",
                "Invoices, first and last purchase, average days between purchases and average invoice value.", STD,
                this::frequency));
        d.add(def("customer-products", CUST, "Customer Product Preference",
                "Products and quantities bought by each customer.", with(STD, "limit"),
                f -> pairs(f, Dim.CUSTOMER, Dim.PRODUCT)).limit("Rows", 500, SalesReportKit.SCREEN_ROWS));
        d.add(def("customer-by-branch", CUST, "Customer Sales by Branch", "Sales to each customer across branches.",
                with(STD, "limit"), f -> facts.matrix(f, Dim.CUSTOMER, Dim.BRANCH, "revenue", 8, f.limit())).limit(50));
        // ---- products
        d.add(def("product-sales", PROD, "Sales by Product", "Quantity (in the sales unit) and revenue per product.",
                STD, f -> products(f, false)));
        d.add(def("top-products", PROD, "Top Selling Products", "Products ranked by quantity, value or gross profit.",
                with(STD, "limit", "measure"), f -> ranking(f, Dim.PRODUCT)).choice("measure", "revenue", MEASURES)
                .limit(10));
        d.add(def("slow-moving-products", PROD, "Slow-Moving Products",
                "Products with the lowest sales quantity in the period and days since their last sale.",
                with(STD, "limit"), this::slowMoving).limit(25));
        d.add(def("category-sales", PROD, "Product Category Sales", "Sales grouped by product category.", STD,
                f -> facts.breakdown(f, Dim.CATEGORY, true)));
        d.add(def("product-trend", PROD, "Product Sales Trend", "Product quantity or revenue over time.",
                with(STD, "groupBy", "measure", "limit"), f -> facts.matrix(f, Dim.PRODUCT, time(f), f.measure(), 0,
                        f.limit())).choice("measure", "quantity", MEASURES).limit(15));
        d.add(def("product-customers", PROD, "Product Sales by Customer", "Customers buying each product.",
                with(STD, "limit"), f -> pairs(f, Dim.PRODUCT, Dim.CUSTOMER)).limit("Rows", 500,
                        SalesReportKit.SCREEN_ROWS));
        d.add(def("product-by-branch", PROD, "Product Sales by Branch", "Product quantity across branches.",
                with(STD, "measure", "limit"), f -> facts.matrix(f, Dim.PRODUCT, Dim.BRANCH, f.measure(), 8, f.limit()))
                .choice("measure", "quantity", MEASURES).limit(50));
        d.add(def("product-by-salesperson", PROD, "Product Sales by Salesperson", "Products sold by each representative.",
                with(STD, "measure", "limit"), f -> facts.matrix(f, Dim.PRODUCT, Dim.SALESPERSON, f.measure(), 8,
                        f.limit())).choice("measure", "revenue", MEASURES).limit(50));
        d.add(def("product-quantity", PROD, "Product Quantity Analysis",
                "Quantities sold per unit of measure (tonnes, m³, bags, pieces, trips) with average price per unit.",
                STD, this::quantities));
        d.add(def("product-discounts", PROD, "Product Discount Analysis", "Discounts applied to each product.", STD,
                f -> discounts(f, Dim.PRODUCT)));
        // ---- team
        d.add(def("salesperson-performance", TEAMS, "Salesperson Performance",
                "Net sales, invoices, customers, average order value and margin per representative.", STD,
                f -> facts.breakdown(f, Dim.SALESPERSON, true)));
        d.add(def("salesperson-ranking", TEAMS, "Salesperson Ranking", "Representatives ranked by sales performance.",
                with(STD, "measure", "limit"), f -> ranking(f, Dim.SALESPERSON)).choice("measure", "revenue", MEASURES)
                .limit(10));
        d.add(def("customer-acquisition", TEAMS, "Salesperson Customer Acquisition",
                "Customers whose first ever purchase fell in the period, per representative.", STD, this::acquisition));
        d.add(def("customer-retention", TEAMS, "Salesperson Customer Retention",
                "Customers of the previous period who bought again in this period, per representative.",
                with(STD, "compare"), this::retention));
        d.add(def("salesperson-discounts", TEAMS, "Salesperson Discount Analysis",
                "Discounts granted by each representative.", STD, f -> discounts(f, Dim.SALESPERSON)));
        d.add(def("salesperson-trend", TEAMS, "Salesperson Monthly Trend", "Monthly net sales per representative.",
                with(STD, "groupBy"), f -> facts.matrix(f, Dim.SALESPERSON, time(f), "revenue", 0, null)));
        d.add(def("team-sales", TEAMS, "Sales by Team", "Net sales and margin per sales team.", STD,
                f -> facts.breakdown(f, Dim.TEAM, true)));
        // ---- discounts
        d.add(def("discount-summary", DISC, "Sales Discount Summary", "Gross sales, discounts and discount rate by"
                + " period.", with(STD, "groupBy"), this::discountPeriod));
        d.add(def("discount-by-customer", DISC, "Discount by Customer", "Discounts granted to each customer.", STD,
                f -> discounts(f, Dim.CUSTOMER)));
        d.add(def("discount-by-product", DISC, "Discount by Product", "Discounts applied to each product.", STD,
                f -> discounts(f, Dim.PRODUCT)));
        d.add(def("discount-by-salesperson", DISC, "Discount by Salesperson", "Discounts granted by each salesperson.",
                STD, f -> discounts(f, Dim.SALESPERSON)));
        d.add(def("high-discounts", DISC, "High Discount Transactions",
                "Invoice lines with a discount above the limit you set.", with(STD, "threshold"),
                this::highDiscounts).threshold("Discount above %", 10));
        d.add(def("net-sales", DISC, "Net Sales After Returns", "Gross sales less discounts and returns, by period.",
                with(STD, "groupBy"), this::netSales));
        // ---- profitability
        d.add(def("gross-profit", PROFIT, "Gross Profit by Period", "Net sales less actual cost of goods sold.",
                with(STD, "groupBy"), f -> facts.breakdown(f, time(f), true)));
        d.add(def("gp-product", PROFIT, "Gross Profit by Product", "Profit generated by each product.", STD,
                f -> products(f, true)));
        d.add(def("gp-customer", PROFIT, "Gross Profit by Customer", "Gross profit of each customer.", STD,
                f -> facts.breakdown(f, Dim.CUSTOMER, true)));
        d.add(def("gp-branch", PROFIT, "Gross Profit by Branch", "Profitability by branch.", STD,
                f -> facts.breakdown(f, Dim.BRANCH, true)));
        d.add(def("gp-salesperson", PROFIT, "Gross Profit by Salesperson", "Profitability by representative.", STD,
                f -> facts.breakdown(f, Dim.SALESPERSON, true)));
        d.add(def("gp-category", PROFIT, "Gross Profit by Category", "Profitability by product category.", STD,
                f -> facts.breakdown(f, Dim.CATEGORY, true)));
        d.add(def("margin-analysis", PROFIT, "Sales Margin Analysis",
                "Products grouped into gross-margin bands with their revenue and profit.", STD, this::marginBands));
        d.add(def("cost-analysis", PROFIT, "Sales Cost Analysis",
                "Cost of goods sold against revenue and how much of it comes from actual inventory issues.",
                with(STD, "groupBy"), this::costAnalysis));
        d.add(def("discount-impact", PROFIT, "Discount Impact Analysis",
                "Gross profit before and after discounts, by dimension.", with(STD, "dimension"),
                f -> discountImpact(f, dim(f))).choice("dimension", "category", DIMENSIONS));
        d.add(def("return-impact", PROFIT, "Sales Return Impact",
                "Revenue, cost and gross profit reversed by credit notes, by period.", with(STD, "groupBy"),
                this::returnImpact));
        d.add(def("low-margin-sales", PROFIT, "Low Margin Sales",
                "Invoice lines below the gross margin you set.", with(STD, "threshold"),
                this::lowMargin).threshold("Margin below %", 10));
        d.add(def("price-variance", PROFIT, "Sales Price Variance",
                "Average selling price against the list price per product and the revenue effect.", STD,
                this::priceVariance));
        return d;
    }

    private static Dim dim(Filter f) {
        return Dim.of(f.dimension(), Dim.PRODUCT);
    }

    private static Dim time(Filter f) {
        return Dim.valueOf(f.bucket().name());
    }

    /** The measures by period, the ones in which nothing was sold included, and their total. */
    private Split byPeriod(Filter f) {
        Split s = facts.split(f, time(f));
        return new Split(SalesReportFacts.periods(s.rows(), f.bucket(), f), s.total());
    }

    // ------------------------------------------------------------------ performance

    private Report summary(Filter f) {
        Bucket b = f.trend();
        Split now = facts.split(f, Dim.valueOf(b.name()));
        Map<String, Object> cur = now.total();
        Filter pf = f.previous();
        Map<String, Object> prev = facts.totals(pf);
        // the last one is the report a figure opens: a list whose total is that figure, whatever the filters
        String[][] metrics = {{"gross", "Gross sales", "money", "net-sales"},
            {"discount", "Discounts", "money", "discount-by-product"},
            {"returns", "Sales returns", "money", "net-sales"},
            {"revenue", "Net sales", "money", "invoice-lines"}, {"tax", "Tax", "money", "net-sales"},
            {"cost", "Cost of sales", "money", "gp-product"}, {"margin", "Gross profit", "money", "gp-product"},
            {"marginPercent", "Gross margin %", "percent", "gp-product"},
            {"documents", "Invoices", "count", "customer-summary"}, {"aov", "Average order value", "money", null},
            {"customers", "Customers", "count", "customer-summary"},
            {"baseQty", "Quantity sold (base units)", "qty", "category-sales"}};
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String[] m : metrics) {
            BigDecimal c = dec(cur.get(m[0]));
            BigDecimal p = dec(prev.get(m[0]));
            Map<String, Object> r = Obj.of("key", m[0], "metric", m[1], "type", m[2], "current", cur.get(m[0]),
                    "previous", prev.get(m[0]), "change", num(c.subtract(p)), "changePercent",
                    "percent".equals(m[2]) ? null : pct(c.subtract(p), p.abs()));
            rows.add(m[3] == null ? r : SalesReportKit.drill(r, m[3]));
        }
        Object growth = pct(dec(cur.get("revenue")).subtract(dec(prev.get("revenue"))), dec(prev.get("revenue")).abs());
        Report r = new Report().col("metric", "Measure", "text").col("current", "This period", "auto")
                .col("previous", "Previous period", "auto").col("change", "Change", "auto")
                .col("changePercent", "Change %", "percent").rows(rows)
                .kpi("gross", "Gross sales", cur.get("gross"), "money")
                .kpi("discount", "Discounts", cur.get("discount"), "money")
                .kpi("returns", "Returns", cur.get("returns"), "money")
                .kpi("revenue", "Net sales", cur.get("revenue"), "money", SalesReportFacts.hint("Growth ", growth,
                        ""))
                .kpi("documents", "Invoices", cur.get("documents"), "count")
                .kpi("aov", "Average order value", cur.get("aov"), "money")
                .kpi("growth", "Sales growth %", growth, "percent").compared(pf);
        r.chart("combo", "label", bar("revenue", "Net sales"), bar("discount", "Discounts"),
                line("margin", "Gross profit")).chartData(SalesReportFacts.fill(now.rows(), b, f.from(), f.to()));
        return costNote(r, cur);
    }

    static Report costNote(Report r, Map<String, Object> t) {
        Object cov = t.get("costCoverage");
        return cov == null || dec(cov).compareTo(BigDecimal.valueOf(100)) >= 0 ? r : r.note("Some lines have no stock"
                + " issue; their cost is the product's current cost price. Sales Cost Analysis shows how many.");
    }

    /** Net sales per day of the filter, from {@code from} on, which may lie before its period. */
    private NavigableMap<LocalDate, BigDecimal> daily(Filter f, LocalDate from) {
        Sql s = facts.plain(f.withPeriod(from, f.to()), "SELECT f.date AS day, sum(f.revenue) AS revenue").add(" GROUP BY 1");
        NavigableMap<LocalDate, BigDecimal> out = new TreeMap<>();
        db.rows(s.toString(), s.params).forEach(r -> out.put(SalesReportKit.asDate(r.get("day")), dec(r.get("revenue"))));
        return out;
    }

    private static BigDecimal between(NavigableMap<LocalDate, BigDecimal> days, LocalDate from, LocalDate to) {
        return from.isAfter(to) ? BigDecimal.ZERO : days.subMap(from, true, to, true).values().stream().reduce(
                BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * What each period of the filter is compared with, by its key: net sales of the one before it, also when that lies
     * before the filter. One that is still running or that the filter cuts short has the same stretch of the one before;
     * one the filter starts in the middle of has nothing.
     */
    private static Map<String, BigDecimal> compared(Filter f, Bucket b, NavigableMap<LocalDate, BigDecimal> days) {
        Map<String, BigDecimal> out = new HashMap<>();
        for (LocalDate d = b.start(f.from()); !d.isAfter(f.end()); d = b.plus(d, 1)) {
            if (!d.isBefore(f.from())) {
                boolean cut = b.plus(d, 1).minusDays(1).isAfter(f.end());
                out.put(b.key(d), between(days, b.plus(d, -1), cut ? b.plus(f.end(), -1) : d.minusDays(1)));
            }
        }
        return out;
    }

    private static final String RUNNING = "The last %s is not over: it is compared with the same days of the one before.";

    /** Whether the last period of the filter is only part of one. */
    private static boolean running(Filter f, Bucket b) {
        return b.plus(b.start(f.end()), 1).minusDays(1).isAfter(f.end());
    }

    private static Object growth(BigDecimal now, BigDecimal before) {
        return before == null ? null : pct(now.subtract(before), before.abs());
    }

    private Report period(Filter f, Bucket b) {
        Split read = facts.split(f, Dim.valueOf(b.name()));
        Report r = facts.breakdown(f, Dim.valueOf(b.name()), true, read);
        Map<String, BigDecimal> before = compared(f, b, daily(f, b.plus(b.start(f.from()), -1)));
        r.rows.forEach(row -> row.put("growth", growth(dec(row.get("revenue")), before.get(str(row.get("k0"))))));
        if (running(f, b)) {
            r.note(RUNNING.formatted(b.id()));
        }
        r.columns.add(r.columns.size() - 1, new SalesReportKit.Column("growth", "Growth %", "percent"));
        r.columns.removeIf(c -> c.key().equals("share"));
        SalesReportFacts.kpis(r, read.total(), true);
        return costNote(r, read.total());
    }

    /** Every key of {@code dim} that sold in the period of {@code f} or in {@code pf}, with both figures. */
    private List<Map<String, Object>> changes(Filter f, Filter pf, Dim dim) {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> c : facts.aggregate(f, dim)) {
            rows.put(String.valueOf(c.get("k0")), Obj.of("k0", c.get("k0"), "label", c.get("label"), "current",
                    c.get("revenue"), "previous", 0, "currentQty", c.get("baseQty"), "previousQty", 0));
        }
        for (Map<String, Object> p : facts.aggregate(pf, dim)) {
            Map<String, Object> r = rows.computeIfAbsent(String.valueOf(p.get("k0")), k -> Obj.of("k0", p.get("k0"),
                    "label", p.get("label"), "current", 0, "currentQty", 0));
            r.put("previous", p.get("revenue"));
            r.put("previousQty", p.get("baseQty"));
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.values());
        for (Map<String, Object> r : out) {
            BigDecimal c = dec(r.get("current"));
            BigDecimal p = dec(r.get("previous"));
            r.put("change", money(c.subtract(p)));
            r.put("changePercent", pct(c.subtract(p), p.abs()));
            r.put("trend", c.compareTo(p) > 0 ? "up" : c.compareTo(p) < 0 ? "down" : "flat");
            SalesReportFacts.drillFor(r, dim, str(r.get("k0")));
        }
        return out;
    }

    private Report comparison(Filter f, Dim dim) {
        Filter pf = f.previous();
        List<Map<String, Object>> out = changes(f, pf, dim);
        out.sort(SalesReportKit.byDesc("current"));
        List<Map<String, Object>> shown = SalesReportKit.top(out, f.cap());
        Report rep = new Report().col("label", dim.title(), "text").col("current", "This period", "money")
                .col("previous", "Previous period", "money").col("change", "Change", "money")
                .col("changePercent", "Change %", "percent").col("currentQty", "Qty now", "qty")
                .col("previousQty", "Qty before", "qty").col("trend", "Trend", "status").rows(out)
                .sumTotals("current", "previous", "change", "currentQty", "previousQty").only(shown).total("label", "Total")
                .compared(pf);
        rep.total("changePercent", pct(dec(rep.totals.get("change")), dec(rep.totals.get("previous")).abs()));
        rep.kpi("current", "This period", rep.totals.get("current"), "money")
                .kpi("previous", "Previous period", rep.totals.get("previous"), "money")
                .kpi("change", "Change %", rep.totals.get("changePercent"), "percent")
                .kpi("up", "Growing", out.stream().filter(r -> "up".equals(r.get("trend"))).count(), "count")
                .kpi("down", "Declining", out.stream().filter(r -> "down".equals(r.get("trend"))).count(), "count");
        return rep.chart("bar", "label", bar("current", "This period"), bar("previous", "Previous period"))
                .chartTop(out, "current", 15);
    }

    /**
     * Each month beside the month before and the same month a year earlier, one that has only just begun beside the same
     * days of them. The average runs over a whole month and the two before it.
     */
    private Report trend(Filter f) {
        NavigableMap<LocalDate, BigDecimal> days = daily(f, f.from().minusYears(1));
        Map<String, BigDecimal> before = compared(f, Bucket.MONTH, days);
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> whole = new ArrayList<>();
        for (String k : Bucket.MONTH.keys(f.from(), f.to())) {
            LocalDate month = LocalDate.parse(k + "-01");
            LocalDate last = month.plusMonths(1).minusDays(1);
            BigDecimal v = inMonth(days, month, f.from(), f.to());
            BigDecimal prev = before.get(k);
            BigDecimal ago = inMonth(days, month.minusYears(1), f.from().minusYears(1), f.end().minusYears(1));
            boolean over = !last.isAfter(f.end());
            Map<String, Object> r = Obj.of("label", k, "revenue", money(v), "movingAverage", !over ? null : money(between(days,
                    month.minusMonths(2), last).divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP)), "lastYear",
                    money(ago), "mom", growth(v, prev), "yoy", growth(v, ago), "direction", prev == null ? null
                            : v.compareTo(prev) > 0 ? "up" : v.compareTo(prev) < 0 ? "down" : "flat");
            rows.add(r);
            if (over && !month.isBefore(f.from())) {
                whole.add(r);
            }
        }
        Report rep = new Report().col("label", "Month", "text").col("revenue", "Net sales", "money")
                .col("movingAverage", "3-month average", "money").col("lastYear", "Same days last year", "money")
                .col("mom", "MoM %", "percent").col("yoy", "YoY %", "percent").col("direction", "Direction", "status")
                .rows(rows).sumTotals("revenue", "lastYear").total("label", "Total");
        rep.total("yoy", pct(dec(rep.totals.get("revenue")).subtract(dec(rep.totals.get("lastYear"))),
                dec(rep.totals.get("lastYear")).abs()));
        Map<String, Object> best = rows.stream().max(SalesReportKit.byAsc("revenue")).orElse(Map.of());
        // a month that is only part of the period is no weak month
        Map<String, Object> worst = whole.stream().min(SalesReportKit.byAsc("revenue")).orElse(Map.of());
        rep.kpi("revenue", "Net sales", rep.totals.get("revenue"), "money")
                .kpi("yoy", "vs last year", rep.totals.get("yoy"), "percent")
                .kpi("best", "Best month", best.get("revenue"), "money", str(best.get("label")))
                .kpi("worst", "Weakest month", worst.get("revenue"), "money", str(worst.get("label")))
                .kpi("growing", "Growing months", rows.stream().filter(r -> "up".equals(r.get("direction"))).count(),
                        "count");
        if (running(f, Bucket.MONTH)) {
            rep.note(RUNNING.formatted("month"));
        }
        return rep.per(Bucket.MONTH).chart("combo", "label", bar("revenue", "Net sales"),
                line("movingAverage", "3-month average"), line("lastYear", "Last year"));
    }

    /** Net sales of the days of {@code month} that lie in {@code [from, to]}. */
    private static BigDecimal inMonth(NavigableMap<LocalDate, BigDecimal> days, LocalDate month, LocalDate from,
            LocalDate to) {
        LocalDate last = month.plusMonths(1).minusDays(1);
        return dec(money(between(days, month.isBefore(from) ? from : month, last.isAfter(to) ? to : last)));
    }

    private static String typeLabel(Map<String, Object> l) {
        boolean credit = "credit_note".equals(l.get("type"));
        if ("pos".equals(l.get("source"))) {
            return credit ? "POS refund" : "POS sale";
        }
        return credit ? "credit note" : "invoice";
    }

    private Report transactions(Filter f) {
        List<Map<String, Object>> lines = facts.lines(f, null, "f.date DESC, f.number DESC, f.\"documentId\", f.\"itemName\"",
                f.rows());
        Bucket b = f.trend();
        Split sold = facts.split(f, Dim.valueOf(b.name()));
        Map<String, Object> t = sold.total();
        Map<String, String> branches = names(Dim.BRANCH, lines, "branchId");
        Map<String, String> units = names(Dim.UOM, lines, "uomId");
        List<Map<String, Object>> rows = named(lines);
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> l = lines.get(i);
            Map<String, Object> r = rows.get(i);
            r.put("type", typeLabel(l));
            r.put("unit", units.get(str(l.get("uomId"))));
            r.put("branch", branches.get(str(l.get("branchId"))));
            r.put("channel", SalesReportFacts.CHANNELS.get(str(l.get("channel"))));
        }
        Report rep = new Report().col("date", "Date", "date").col("number", "Document", "text")
                .col("type", "Type", "status").col("customer", "Customer", "text").col("product", "Product", "text")
                .col("quantity", "Qty", "qty").col("unit", "Unit", "text").col("unitPrice", "Unit price", "money")
                .col("discountPercent", "Disc %", "percent").col("revenue", "Net", "money").col("cost", "Cost", "money")
                .col("margin", "Margin", "money").col("marginPercent", "Margin %", "percent")
                .col("salesperson", "Salesperson", "text").col("branch", "Branch", "text")
                .col("channel", "Channel", "text").rows(rows).total("number", "Total")
                .totals(t, "revenue", "cost", "margin", "marginPercent").latest(rows.size(), dec(t.get("lines")).longValue());
        SalesReportFacts.kpis(rep, t, true);
        rep.chart("combo", "label", bar("revenue", "Net sales"), line("margin", "Gross profit"))
                .chartData(SalesReportFacts.fill(sold.rows(), b, f.from(), f.to()));
        return costNote(rep, t);
    }

    private Map<String, String> names(Dim dim, List<Map<String, Object>> lines, String key) {
        return facts.names(dim, lines.stream().map(l -> str(l.get(key))).toList());
    }

    /** Fact lines as table rows, in order, with the names of their customer and salesperson. */
    private List<Map<String, Object>> named(List<Map<String, Object>> lines) {
        Map<String, String> customers = names(Dim.CUSTOMER, lines, "partnerId");
        Map<String, String> people = names(Dim.SALESPERSON, lines, "salespersonId");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            BigDecimal rev = dec(l.get("revenue"));
            BigDecimal cost = dec(l.get("cost"));
            Map<String, Object> r = Obj.of("date", l.get("date"), "number", l.get("number"), "customer",
                    customers.get(str(l.get("partnerId"))), "product", l.get("itemName"), "salesperson",
                    people.get(str(l.get("salespersonId"))), "quantity", num(dec(l.get("quantity"))), "unitPrice",
                    money(dec(l.get("unitPrice"))), "discountPercent", num(dec(l.get("discountPercent"))));
            r.put("discount", money(dec(l.get("discount"))));
            r.put("revenue", money(rev));
            r.put("cost", money(cost));
            r.put("margin", money(rev.subtract(cost)));
            r.put("marginPercent", pct(rev.subtract(cost), rev));
            rows.add(SalesReportKit.route(r, SalesReportFacts.routeOf(l)));
        }
        return rows;
    }

    // ------------------------------------------------------------------ rankings & customers

    private Report ranking(Filter f, Dim dim) {
        String m = "quantity".equals(f.measure()) ? "baseQty" : f.measure();
        String name = switch (m) {
            case "baseQty" -> "Quantity";
            case "margin" -> "Gross profit";
            case "discount" -> "Discounts";
            case "documents" -> "Invoices";
            default -> "Net sales";
        };
        Split sold = facts.split(f, dim);
        List<Map<String, Object>> rows = sold.rows();
        rows.sort(SalesReportKit.byDesc(m));
        Map<String, Object> t = sold.total();
        BigDecimal total = dec(t.get(m));
        List<Map<String, Object>> top = SalesReportKit.top(rows, f.limit());
        BigDecimal cum = BigDecimal.ZERO;
        int rank = 1;
        for (Map<String, Object> r : top) {
            r.put("rank", rank++);
            cum = cum.add(dec(r.get(m)));
            r.put("share", pct(dec(r.get(m)), total));
            r.put("cumulative", pct(cum, total));
            SalesReportFacts.drillFor(r, dim, str(r.get("k0")));
        }
        Report rep = new Report().col("rank", "#", "count").col("label", dim.title(), "text")
                .col("documents", "Invoices", "count").col("baseQty", "Quantity", "qty")
                .col("revenue", "Net sales", "money").col("discount", "Discounts", "money")
                .col("margin", "Gross profit", "money").col("marginPercent", "Margin %", "percent")
                .col("share", "Share %", "percent").col("cumulative", "Cumulative %", "percent").rows(top)
                .total("label", "Total").totals(t, "documents", "baseQty", "revenue", "discount", "margin", "marginPercent")
                .top(top.size(), rows.size());
        // one invoice holds several products: their shares of the number of invoices do not add up
        boolean adds = !("documents".equals(m) && (dim == Dim.PRODUCT || dim == Dim.CATEGORY));
        if (!adds) {
            rep.columns.removeIf(c -> "cumulative".equals(c.key()));
        }
        rep.kpi("count", "Ranked", rows.size(), "count");
        if (adds) {
            rep.kpi("topShare", "Top " + top.size() + " share", pct(cum, total), "percent");
        }
        rep.kpi("leader", "Leader", top.isEmpty() ? null : top.getFirst().get(m), "baseQty".equals(m) ? "qty"
                : "documents".equals(m) ? "count" : "money", top.isEmpty() ? null : str(top.getFirst().get("label")));
        return rep.chart("hbar", "label", bar(m, name));
    }

    private Report leastActive(Filter f) {
        Filter pf = f.previous();
        List<Map<String, Object>> rows = new ArrayList<>(changes(f, pf, Dim.CUSTOMER).stream()
                .filter(r -> dec(r.get("previous")).signum() > 0 && dec(r.get("change")).signum() < 0).toList());
        rows.sort(SalesReportKit.byAsc("change"));
        List<Map<String, Object>> top = SalesReportKit.top(rows, f.limit());
        Map<String, Object> last = lastPurchase(top.stream().map(r -> str(r.get("k0"))).toList(), f);
        for (Map<String, Object> r : top) {
            Object d = last.get(str(r.get("k0")));
            r.put("lastPurchase", d);
            r.put("daysSince", SalesReportKit.daysBetween(d, f.to()));
            r.put("fall", num(dec(r.get("change")).negate()));
        }
        Report rep = new Report().col("label", "Customer", "text").col("previous", "Previous period", "money")
                .col("current", "This period", "money").col("change", "Change", "money")
                .col("changePercent", "Change %", "percent").col("lastPurchase", "Last purchase", "date")
                .col("daysSince", "Days since", "days").rows(rows).sumTotals("previous", "current", "change").only(top)
                .total("label", "Total").compared(pf);
        rep.total("changePercent", pct(dec(rep.totals.get("change")), dec(rep.totals.get("previous"))));
        rep.kpi("declining", "Declining customers", rows.size(), "count")
                .kpi("lost", "Stopped buying", rows.stream().filter(r -> dec(r.get("current")).signum() == 0).count(),
                        "count")
                .kpi("change", "Revenue at risk", rep.totals.get("change"), "money");
        return rep.chart("bar", "label", bar("previous", "Previous period"), bar("current", "This period"))
                .chartTop(top, "fall", 15);
    }

    /** Day of each customer's last invoice or till sale up to the end of the period, in the branches of the filter. */
    private Map<String, Object> lastPurchase(List<String> partnerIds, Filter f) {
        Map<String, Object> out = new HashMap<>();
        List<String> ids = partnerIds.stream().filter(i -> i != null).toList();
        if (ids.isEmpty()) {
            return out;
        }
        Sql s = new Sql("WITH " + SalesReportFacts.FIRST_SALES + " SELECT s.\"partnerId\", max(company_day(s.at)) AS d FROM"
                + " sale s WHERE company_day(s.at) <= ?", org(), org(), f.to()).in("s.\"partnerId\"", ids)
                .in("s.\"branchId\"", f.pick(SalesReportKit.BRANCH)).add(" GROUP BY 1");
        db.rows(s.toString(), s.params).forEach(r -> out.put(str(r.get("partnerId")), r.get("d")));
        return out;
    }

    /** Whether the customer of this row bought: a return alone is listed, so that the totals agree, and not counted. */
    private static boolean bought(Map<String, Object> r) {
        return dec(r.get("documents")).signum() > 0;
    }

    private Report frequency(Filter f) {
        List<Map<String, Object>> rows = facts.aggregate(f, Dim.CUSTOMER);
        long months = Math.max(1, java.time.temporal.ChronoUnit.MONTHS.between(f.from().withDayOfMonth(1),
                f.to().withDayOfMonth(1)) + 1);
        for (Map<String, Object> r : rows) {
            long docs = ((Number) r.get("documents")).longValue();
            Long span = SalesReportKit.daysBetween(r.get("firstDate"), r.get("lastDate"));
            r.put("avgDaysBetween", docs > 1 && span != null ? BigDecimal.valueOf(span)
                    .divide(BigDecimal.valueOf(docs - 1), 1, RoundingMode.HALF_UP) : null);
            r.put("perMonth", BigDecimal.valueOf(docs).divide(BigDecimal.valueOf(months), 2, RoundingMode.HALF_UP));
            r.put("daysSince", SalesReportKit.daysBetween(r.get("lastDate"), f.to()));
            SalesReportFacts.drillFor(r, Dim.CUSTOMER, str(r.get("k0")));
        }
        rows.sort(SalesReportKit.byDesc("documents"));
        Report rep = new Report().col("label", "Customer", "text").col("documents", "Invoices", "count")
                .col("firstDate", "First purchase", "date").col("lastDate", "Last purchase", "date")
                .col("avgDaysBetween", "Avg days between", "days").col("perMonth", "Purchases / month", "number")
                .col("aov", "Avg invoice value", "money").col("revenue", "Net sales", "money")
                .col("daysSince", "Days since last", "days").rows(rows).sumTotals("documents", "revenue")
                .only(SalesReportKit.top(rows, f.cap())).total("label", "Total");
        List<BigDecimal> gaps = rows.stream().map(r -> r.get("avgDaysBetween")).filter(v -> v != null).map(SalesDb::dec)
                .toList();
        rep.kpi("customers", "Buying customers", rows.stream().filter(SalesRevenueReports::bought).count(), "count")
                .kpi("repeat", "Repeat customers", rows.stream().filter(r -> ((Number) r.get("documents")).longValue() > 1)
                        .count(), "count")
                .kpi("gap", "Avg days between purchases", gaps.isEmpty() ? null : gaps.stream()
                        .reduce(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(gaps.size()), 1,
                                RoundingMode.HALF_UP), "days");
        return rep.chart("hbar", "label", bar("documents", "Invoices")).chartTop(rows, "documents", 15);
    }

    /** Two-level breakdown ({@code a} then {@code b}), by the unit sold in. */
    private Report pairs(Filter f, Dim a, Dim b) {
        List<Dim> pair = List.of(a, b, Dim.UOM);
        Map<List<Dim>, List<Map<String, Object>>> sold = facts.read(f, null, List.of(pair, List.of(b)));
        List<Map<String, Object>> rows = sold.get(pair);
        rows.sort(java.util.Comparator.comparing((Map<String, Object> r) -> String.valueOf(r.get("label")))
                .thenComparing(SalesReportKit.byDesc("revenue")));
        rows.forEach(r -> SalesReportFacts.drillFor(r, b, str(r.get("k1"))));
        List<Map<String, Object>> shown = SalesReportKit.top(rows, f.rows());
        Report rep = new Report().col("label", a.title(), "text").col("label1", b.title(), "text")
                .col("soldQty", "Quantity", "qty").col("label2", "Unit", "text").col("documents", "Invoices", "count")
                .col("revenue", "Net sales", "money").col("discount", "Discounts", "money")
                .col("lastDate", "Last purchase", "date").rows(rows).sumTotals("revenue", "discount").only(shown)
                .total("label", "Total");
        rep.kpi("pairs", "Combinations", rows.size(), "count").kpi("revenue", "Net sales", rep.totals.get("revenue"),
                "money");
        return rep.first(shown.size(), rows.size()).chart("hbar", "label", bar("revenue", "Net sales"))
                .chartTop(sold.get(List.of(b)), "revenue", 15);
    }

    /**
     * Customers served and, of those, the new ones: first sale in the period, on an invoice or at the till, counted once
     * for whoever made it (the same people as the performance module's New customers).
     */
    private Report acquisition(Filter f) {
        Map<String, Map<String, Object>> first = new HashMap<>();
        Sql fresh = SalesReportFacts.newCustomers(Filter.of(f.from(), f.to()), "SELECT f.\"partnerId\", f.sp");
        for (Map<String, Object> r : db.rows(fresh.toString(), fresh.params)) {
            first.put(str(r.get("partnerId")), r);
        }
        Map<String, Map<String, Object>> sp = new LinkedHashMap<>();
        Set<String> served = new HashSet<>();
        Set<String> met = new HashSet<>();
        for (Map<String, Object> r : facts.aggregate(f, Dim.SALESPERSON, Dim.CUSTOMER)) {
            Map<String, Object> s = sp.computeIfAbsent(String.valueOf(r.get("k0")), k -> Obj.of("k0", r.get("k0"),
                    "label", r.get("label"), "customers", 0, "newCustomers", 0, "newRevenue", 0, "revenue", 0));
            String customer = str(r.get("k1"));
            if (bought(r)) {
                served.add(customer);
                s.put("customers", ((Number) s.get("customers")).intValue() + 1);
            }
            s.put("revenue", money(dec(s.get("revenue")).add(dec(r.get("revenue")))));
            Map<String, Object> one = first.get(customer);
            if (one != null) {
                s.put("newRevenue", money(dec(s.get("newRevenue")).add(dec(r.get("revenue")))));
                if (java.util.Objects.equals(str(one.get("sp")), str(r.get("k0"))) && met.add(customer)) {
                    s.put("newCustomers", ((Number) s.get("newCustomers")).intValue() + 1);
                }
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>(sp.values());
        rows.forEach(r -> {
            r.put("newShare", pct(dec(r.get("newRevenue")), dec(r.get("revenue"))));
            SalesReportFacts.drillFor(r, Dim.SALESPERSON, str(r.get("k0")));
        });
        rows.sort(SalesReportKit.byDesc("newCustomers"));
        Report rep = new Report().col("label", "Salesperson", "text").col("customers", "Customers served", "count")
                .col("newCustomers", "New customers", "count").col("newRevenue", "Sales to new customers", "money")
                .col("revenue", "Total net sales", "money").col("newShare", "New-customer share %", "percent")
                .rows(rows).sumTotals("newCustomers", "newRevenue", "revenue").total("customers", served.size())
                .total("label", "Total");
        rep.total("newShare", pct(dec(rep.totals.get("newRevenue")), dec(rep.totals.get("revenue"))));
        rep.kpi("new", "New customers", rep.totals.get("newCustomers"), "count")
                .kpi("newRevenue", "Sales to new customers", rep.totals.get("newRevenue"), "money");
        rep.chart("bar", "label", bar("newCustomers", "New customers"));
        return rep.note("Walk-in customers and customers taken over with an opening balance are not new.");
    }

    private Report retention(Filter f) {
        Filter pf = f.previous();
        Map<String, Set<String>> before = new HashMap<>();
        facts.aggregate(pf, Dim.SALESPERSON, Dim.CUSTOMER).stream().filter(SalesRevenueReports::bought).forEach(r ->
                before.computeIfAbsent(str(r.get("k0")), k -> new HashSet<>()).add(str(r.get("k1"))));
        Set<String> buyingNow = new HashSet<>();
        facts.aggregate(f, Dim.CUSTOMER).stream().filter(SalesRevenueReports::bought).forEach(r -> buyingNow.add(str(
                r.get("k0"))));
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> all = new HashSet<>();
        before.forEach((sp, customers) -> {
            all.addAll(customers);
            long kept = customers.stream().filter(buyingNow::contains).count();
            rows.add(Obj.of("k0", sp, "previousCustomers", customers.size(), "retained", kept, "lost",
                    customers.size() - kept, "retention", pct(BigDecimal.valueOf(kept), BigDecimal.valueOf(
                            customers.size()))));
        });
        facts.label(rows, Dim.SALESPERSON, "k0", "label");
        rows.forEach(r -> SalesReportFacts.drillFor(r, Dim.SALESPERSON, str(r.get("k0"))));
        rows.sort(SalesReportKit.byDesc("retention"));
        // a customer served by two people is one customer in the total
        long kept = all.stream().filter(buyingNow::contains).count();
        Object rate = pct(BigDecimal.valueOf(kept), BigDecimal.valueOf(all.size()));
        Report rep = new Report().col("label", "Salesperson", "text")
                .col("previousCustomers", "Customers last period", "count").col("retained", "Retained", "count")
                .col("lost", "Not returned", "count").col("retention", "Retention %", "percent").rows(rows)
                .total("label", "Total").total("previousCustomers", all.size()).total("retained", kept)
                .total("lost", all.size() - kept).total("retention", rate).compared(pf);
        rep.kpi("retention", "Retention rate", rate, "percent").kpi("retained", "Retained customers", kept, "count")
                .kpi("lost", "Not returned", all.size() - kept, "count");
        return rep.stacked("bar", "label", bar("retained", "Retained"), bar("lost", "Not returned"));
    }

    // ------------------------------------------------------------------ products

    /** Average price of one unit sold; none when as much came back. */
    private static Object averagePrice(Map<String, Object> r) {
        BigDecimal q = dec(r.get("soldQty"));
        return q.signum() == 0 ? null : money(dec(r.get("revenue")).divide(q, 4, RoundingMode.HALF_UP));
    }

    private Report products(Filter f, boolean profit) {
        List<Dim> byUnit = List.of(Dim.PRODUCT, Dim.UOM);
        List<Dim> byCategory = List.of(Dim.PRODUCT, Dim.CATEGORY);
        Map<List<Dim>, List<Map<String, Object>>> sold = facts.read(f, null, List.of(byUnit, byCategory, List.of()));
        List<Map<String, Object>> rows = sold.get(byUnit);
        Map<String, Object> t = sold.get(List.of()).getFirst();
        Map<String, String> categories = new HashMap<>();
        sold.get(byCategory).forEach(r -> categories.put(str(r.get("k0")), r.get("k1") == null ? null : str(r.get("label1"))));
        for (Map<String, Object> r : rows) {
            r.put("unit", r.get("label1"));
            r.put("category", categories.get(str(r.get("k0"))));
            r.put("avgPrice", averagePrice(r));
            r.put("share", pct(dec(r.get("revenue")), dec(t.get("revenue"))));
            SalesReportFacts.drillFor(r, Dim.PRODUCT, str(r.get("k0")));
        }
        String key = profit ? "margin" : "revenue";
        rows.sort(SalesReportKit.byDesc(key));
        Report rep = new Report().col("label", "Product", "text").col("category", "Category", "text")
                .col("soldQty", "Quantity", "qty").col("unit", "Unit", "text").col("avgPrice", "Avg price", "money")
                .col("documents", "Invoices", "count").col("revenue", "Net sales", "money");
        if (profit) {
            rep.col("cost", "Cost of sales", "money").col("margin", "Gross profit", "money")
                    .col("marginPercent", "Margin %", "percent");
        } else {
            rep.col("discount", "Discounts", "money");
        }
        rep.col("share", "Share %", "percent").rows(SalesReportKit.top(rows, f.cap())).total("label", "Total")
                .totals(t, "documents", "revenue", "cost", "margin", "marginPercent", "discount")
                .top(Math.min(rows.size(), f.cap()), rows.size());
        SalesReportFacts.kpis(rep, t, profit);
        if (profit) {
            costNote(rep, t);
        }
        return rep.chart("hbar", "label", bar(key, profit ? "Gross profit" : "Net sales")).chartTop(rows, key, 15);
    }

    private Report slowMoving(Filter f) {
        List<Map<String, Object>> rows = facts.aggregate(f, Dim.PRODUCT);
        rows.removeIf(r -> str(r.get("k0")) == null || str(r.get("k0")).startsWith(SalesReportFacts.CHARGE));
        rows.sort(SalesReportKit.byAsc("baseQty"));
        List<Map<String, Object>> out = SalesReportKit.top(rows, f.limit());
        Map<String, Object> units = new HashMap<>();
        db.rows("SELECT pr.id, COALESCE(u.symbol, u.name) AS unit FROM \"Product\" pr JOIN \"UnitOfMeasure\" u ON u.id ="
                + " pr.\"uomId\" WHERE pr.\"organizationId\" = ?", org()).forEach(r -> units.put(str(r.get("id")), r.get("unit")));
        for (Map<String, Object> r : out) {
            r.put("unit", units.get(str(r.get("k0"))));
            r.put("daysSince", SalesReportKit.daysBetween(r.get("lastDate"), f.to()));
            SalesReportFacts.drillFor(r, Dim.PRODUCT, str(r.get("k0")));
        }
        Report rep = new Report().col("label", "Product", "text").col("baseQty", "Quantity", "qty")
                .col("unit", "Unit", "text").col("documents", "Invoices", "count").col("customers", "Customers", "count")
                .col("revenue", "Net sales", "money").col("lastDate", "Last sale", "date")
                .col("daysSince", "Days since", "days").rows(out).total("label", "Total")
                .total("revenue", num(SalesReportKit.sum(rows, "revenue"))).first(out.size(), rows.size());
        rep.kpi("selling", "Products selling", rows.size(), "count")
                .kpi("listed", "Slowest listed", out.size(), "count");
        rep.chart("hbar", "label", bar("baseQty", "Quantity (base unit)"));
        return rep.note("Products that sold nothing are in Non-Moving Products.");
    }

    private Report quantities(Filter f) {
        List<Dim> byProduct = List.of(Dim.UOM, Dim.PRODUCT);
        Map<List<Dim>, List<Map<String, Object>>> sold = facts.read(f, null, List.of(byProduct, List.of(Dim.UOM)));
        List<Map<String, Object>> rows = sold.get(byProduct);
        for (Map<String, Object> r : rows) {
            r.put("unit", r.get("label"));
            r.put("product", r.get("label1"));
            r.put("avgPrice", averagePrice(r));
            SalesReportFacts.drillFor(r, Dim.PRODUCT, str(r.get("k1")));
        }
        rows.sort(java.util.Comparator.comparing((Map<String, Object> r) -> String.valueOf(r.get("unit")))
                .thenComparing(SalesReportKit.byDesc("soldQty")));
        List<Map<String, Object>> byUnit = sold.get(List.of(Dim.UOM));
        byUnit.sort(SalesReportKit.byDesc("revenue"));
        Report rep = new Report().col("unit", "Unit", "text").col("product", "Product", "text")
                .col("soldQty", "Quantity", "qty").col("documents", "Invoices", "count")
                .col("revenue", "Net sales", "money").col("avgPrice", "Avg price per unit", "money").rows(rows)
                .sumTotals("revenue").only(SalesReportKit.top(rows, f.cap())).total("unit", "Total");
        for (Map<String, Object> u : byUnit.subList(0, Math.min(5, byUnit.size()))) {
            rep.kpi("u_" + u.get("k0"), str(u.get("label")), u.get("soldQty"), "qty");
        }
        return rep.chart("bar", "label", bar("revenue", "Net sales")).chartTop(byUnit, "revenue", 15)
                .note("Quantities are not comparable across units, so the chart shows net sales per unit of measure.");
    }

    // ------------------------------------------------------------------ discounts

    private Report discountTable(List<Map<String, Object>> rows, String title, Map<String, Object> t) {
        Report rep = new Report().col("label", title, "text").col("gross", "Gross sales", "money")
                .col("discount", "Discounts", "money").col("discountPercent", "Discount %", "percent")
                .col("discountedLines", "Discounted lines", "count").col("maxDiscountPercent", "Max discount %",
                        "percent")
                .col("revenue", "Net sales", "money").rows(rows).total("label", "Total")
                .totals(t, "gross", "discount", "discountPercent", "discountedLines", "maxDiscountPercent", "revenue");
        return rep.kpi("discount", "Discounts granted", t.get("discount"), "money")
                .kpi("rate", "Discount rate", t.get("discountPercent"), "percent")
                .kpi("lines", "Discounted lines", t.get("discountedLines"), "count");
    }

    private Report discounts(Filter f, Dim dim) {
        Split sold = facts.split(f, dim);
        List<Map<String, Object>> rows = sold.rows();
        rows.sort(SalesReportKit.byDesc("discount"));
        String pick = dim == Dim.CUSTOMER ? "partnerId" : dim == Dim.PRODUCT ? "productId" : "salespersonId";
        rows.forEach(r -> {
            String id = str(r.get("k0"));
            if (dec(r.get("discount")).signum() == 0) {
                SalesReportFacts.drillFor(r, dim, id);
            } else { // the lines whose discounts add up to it
                SalesReportKit.drill(r, "high-discounts", pick, id == null ? SalesReportKit.NONE : id, "threshold", "0");
            }
        });
        return discountTable(rows, dim.title(), sold.total()).only(SalesReportKit.top(rows, f.cap()))
                .chart("hbar", "label", bar("discount", "Discounts")).chartTop(rows, "discount", 15);
    }

    private Report discountPeriod(Filter f) {
        Split sold = byPeriod(f);
        return discountTable(sold.rows(), "Period", sold.total()).per(f.bucket()).chart("combo", "label",
                bar("discount", "Discounts"), line("discountPercent", "Discount %"));
    }

    private Report highDiscounts(Filter f) {
        String t = f.threshold().toPlainString();
        Report rep = lineList(f, ONLY_SALES + " AND f.\"discountPercent\" > " + t,
                "f.\"discountPercent\" DESC, f.date DESC, f.number");
        rep.kpis.addFirst(new SalesReportKit.Kpi("count", "Lines above the limit", rep.totals.remove("lines"), "count",
                t + "%"));
        rep.kpi("discount", "Discount on these lines", rep.totals.get("discount"), "money");
        return rep.chart("hbar", "number", bar("discountPercent", "Discount %")).chartTop(rep.rows, "discountPercent", 15);
    }

    /** The invoice lines matching {@code where}; their number is left in the totals as {@code lines}. */
    private Report lineList(Filter f, String where, String order) {
        List<Map<String, Object>> rows = named(facts.lines(f, where, order, f.cap()));
        Map<String, Object> t = facts.totalsWhere(f, where);
        return new Report().col("date", "Date", "date").col("number", "Invoice", "text")
                .col("customer", "Customer", "text").col("product", "Product", "text")
                .col("salesperson", "Salesperson", "text").col("quantity", "Qty", "qty")
                .col("unitPrice", "Unit price", "money").col("discountPercent", "Disc %", "percent")
                .col("discount", "Discount", "money").col("revenue", "Net", "money").col("cost", "Cost", "money")
                .col("margin", "Margin", "money").col("marginPercent", "Margin %", "percent").rows(rows)
                .total("number", "Total").totals(t, "lines", "discount", "revenue", "cost", "margin", "marginPercent")
                .first(rows.size(), dec(t.get("lines")).longValue());
    }

    private Report netSales(Filter f) {
        Split sold = byPeriod(f);
        Map<String, Object> t = sold.total();
        Report rep = new Report().col("label", "Period", "text").col("gross", "Gross sales", "money")
                .col("discount", "Discounts", "money").col("returns", "Returns", "money")
                .col("revenue", "Net sales", "money").col("tax", "Tax", "money").rows(sold.rows()).total("label", "Total")
                .totals(t, "gross", "discount", "returns", "revenue", "tax");
        rep.kpi("gross", "Gross sales", t.get("gross"), "money").kpi("discount", "Discounts", t.get("discount"), "money")
                .kpi("returns", "Returns", t.get("returns"), "money").kpi("revenue", "Net sales", t.get("revenue"),
                        "money", SalesReportFacts.hint("", pct(dec(t.get("revenue")), dec(t.get("gross"))), " of gross"));
        return rep.per(f.bucket()).stacked("bar", "label", bar("revenue", "Net sales"), bar("discount", "Discounts"),
                bar("returns", "Returns"));
    }

    // ------------------------------------------------------------------ profitability

    private Report marginBands(Filter f) {
        String[][] bands = {{"loss", "Below 0 %"}, {"0-10", "0 – 10 %"}, {"10-20", "10 – 20 %"},
            {"20-30", "20 – 30 %"}, {"30-40", "30 – 40 %"}, {"40+", "40 % and above"}};
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (String[] b : bands) {
            rows.put(b[0], Obj.of("band", b[1], "products", 0, "revenue", 0, "cost", 0, "margin", 0));
        }
        Split sold = facts.split(f, Dim.PRODUCT);
        for (Map<String, Object> p : sold.rows()) {
            BigDecimal m = p.get("marginPercent") == null ? dec(p.get("margin")).signum() < 0 ? BigDecimal.ONE.negate()
                    : BigDecimal.ZERO : dec(p.get("marginPercent"));
            String k = m.signum() < 0 ? "loss" : m.compareTo(BigDecimal.TEN) < 0 ? "0-10"
                    : m.compareTo(BigDecimal.valueOf(20)) < 0 ? "10-20" : m.compareTo(BigDecimal.valueOf(30)) < 0
                            ? "20-30" : m.compareTo(BigDecimal.valueOf(40)) < 0 ? "30-40" : "40+";
            Map<String, Object> r = rows.get(k);
            r.put("products", ((Number) r.get("products")).intValue() + 1);
            for (String key : List.of("revenue", "cost", "margin")) {
                r.put(key, money(dec(r.get(key)).add(dec(p.get(key)))));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.values());
        Map<String, Object> t = sold.total();
        out.forEach(r -> {
            r.put("marginPercent", pct(dec(r.get("margin")), dec(r.get("revenue"))));
            r.put("share", pct(dec(r.get("revenue")), dec(t.get("revenue"))));
        });
        Report rep = new Report().col("band", "Margin band", "text").col("products", "Products", "count")
                .col("revenue", "Net sales", "money").col("cost", "Cost of sales", "money")
                .col("margin", "Gross profit", "money").col("marginPercent", "Margin %", "percent")
                .col("share", "Revenue share %", "percent").rows(out).sumTotals("products").total("band", "Total")
                .totals(t, "revenue", "cost", "margin", "marginPercent");
        SalesReportFacts.kpis(rep, t, true);
        return costNote(rep.chart("bar", "band", bar("revenue", "Net sales"), bar("margin", "Gross profit")), t);
    }

    private Report costAnalysis(Filter f) {
        Split sold = byPeriod(f);
        List<Map<String, Object>> rows = sold.rows();
        rows.forEach(r -> r.put("costRatio", pct(dec(r.get("cost")), dec(r.get("revenue")))));
        Map<String, Object> t = sold.total();
        t.put("costRatio", pct(dec(t.get("cost")), dec(t.get("revenue"))));
        Report rep = new Report().col("label", "Period", "text").col("revenue", "Net sales", "money")
                .col("cost", "Cost of sales", "money").col("costRatio", "Cost / sales %", "percent")
                .col("margin", "Gross profit", "money").col("marginPercent", "Margin %", "percent")
                .col("costCoverage", "Actual-cost lines %", "percent").rows(rows).total("label", "Total")
                .totals(t, "revenue", "cost", "costRatio", "margin", "marginPercent", "costCoverage");
        rep.kpi("cost", "Cost of sales", t.get("cost"), "money").kpi("ratio", "Cost / sales", t.get("costRatio"),
                "percent").kpi("coverage", "Actual-cost coverage", t.get("costCoverage"), "percent",
                        "Lines costed from inventory issues");
        return costNote(rep.per(f.bucket()).chart("combo", "label", bar("revenue", "Net sales"),
                bar("cost", "Cost of sales"), line("costRatio", "Cost / sales %")), t);
    }

    /** Sales and profit had nothing been discounted, beside what they were. */
    private static Map<String, Object> beforeDiscount(Map<String, Object> r) {
        BigDecimal list = dec(r.get("revenue")).add(dec(r.get("discount")));
        BigDecimal before = list.subtract(dec(r.get("cost")));
        Object marginBefore = pct(before, list);
        r.put("listValue", money(list));
        r.put("profitBefore", money(before));
        r.put("marginBefore", marginBefore);
        r.put("points", marginBefore == null || r.get("marginPercent") == null ? null : num(dec(r.get("marginPercent"))
                .subtract(dec(marginBefore))));
        return r;
    }

    private Report discountImpact(Filter f, Dim dim) {
        Split sold = facts.split(f, dim);
        List<Map<String, Object>> rows = sold.rows();
        rows.forEach(r -> SalesReportFacts.drillFor(beforeDiscount(r), dim, str(r.get("k0"))));
        rows.sort(SalesReportKit.byDesc("discount"));
        Map<String, Object> t = beforeDiscount(sold.total());
        List<Map<String, Object>> shown = SalesReportKit.top(rows, f.cap());
        Report rep = new Report().col("label", dim.title(), "text").col("listValue", "Sales before discount", "money")
                .col("discount", "Discounts", "money").col("cost", "Cost of sales", "money")
                .col("profitBefore", "Profit before discount", "money").col("margin", "Profit after discount", "money")
                .col("marginBefore", "Margin before %", "percent").col("marginPercent", "Margin after %", "percent")
                .col("points", "Margin points lost", "number").rows(shown).total("label", "Total")
                .totals(t, "listValue", "discount", "cost", "profitBefore", "margin", "marginBefore", "marginPercent",
                        "points").top(shown.size(), rows.size());
        rep.kpi("discount", "Discounts", t.get("discount"), "money")
                .kpi("profitBefore", "Profit before discount", t.get("profitBefore"), "money")
                .kpi("margin", "Profit after discount", t.get("margin"), "money")
                .kpi("erosion", "Profit eroded by discounts", pct(dec(t.get("discount")), dec(t.get("profitBefore"))),
                        "percent");
        return rep.chart("bar", "label", bar("profitBefore", "Before discount"), bar("margin", "After discount"))
                .chartTop(rows, "discount", 15);
    }

    private Report returnImpact(Filter f) {
        Split credits = facts.splitWhere(f, " AND f.type = 'credit_note'", time(f));
        Map<String, Map<String, Object>> cn = new HashMap<>();
        credits.rows().forEach(r -> cn.put(str(r.get("k0")), r));
        Split sold = byPeriod(f);
        List<Map<String, Object>> rows = sold.rows();
        rows.forEach(r -> returned(r, cn.getOrDefault(str(r.get("k0")), Map.of())));
        Map<String, Object> t = returned(sold.total(), credits.total());
        Report rep = new Report().col("label", "Period", "text").col("gross", "Gross sales", "money")
                .col("creditNotes", "Credit notes", "count").col("returnedRevenue", "Revenue returned", "money")
                .col("returnedCost", "Cost returned", "money").col("profitLost", "Gross profit lost", "money")
                .col("returnRate", "Return rate %", "percent").col("revenue", "Net sales", "money")
                .col("margin", "Gross profit", "money").rows(rows).total("label", "Total").totals(t, "gross",
                        "creditNotes", "returnedRevenue", "returnedCost", "profitLost", "returnRate", "revenue", "margin");
        rep.kpi("returned", "Revenue returned", t.get("returnedRevenue"), "money")
                .kpi("profitLost", "Gross profit lost", t.get("profitLost"), "money")
                .kpi("rate", "Return rate", t.get("returnRate"), "percent");
        return rep.per(f.bucket()).chart("combo", "label", bar("returnedRevenue", "Revenue returned"),
                line("returnRate", "Return rate %"));
    }

    private static Map<String, Object> returned(Map<String, Object> r, Map<String, Object> credits) {
        BigDecimal revenue = dec(credits.get("revenue")).negate();
        BigDecimal cost = dec(credits.get("cost")).negate();
        r.put("returnedRevenue", money(revenue));
        r.put("returnedCost", money(cost));
        r.put("profitLost", money(revenue.subtract(cost)));
        r.put("returnRate", pct(revenue, dec(r.get("gross"))));
        return r;
    }

    private Report lowMargin(Filter f) {
        String t = f.threshold().toPlainString();
        // what was given away has no margin at all: it comes first
        Report rep = lineList(f, ONLY_SALES + " AND f.revenue >= 0 AND (f.revenue - f.cost) * 100 < " + t
                + " * f.revenue", "(f.revenue - f.cost) / NULLIF(f.revenue, 0) NULLS FIRST, f.date DESC, f.number");
        rep.kpis.addFirst(new SalesReportKit.Kpi("count", "Lines below the limit", rep.totals.remove("lines"), "count",
                t + "%"));
        rep.kpi("revenue", "Revenue on these lines", rep.totals.get("revenue"), "money")
                .kpi("margin", "Their gross profit", rep.totals.get("margin"), "money");
        return rep.chart("hbar", "number", bar("marginPercent", "Margin %")).chartData(SalesReportKit.top(rep.rows, 15));
    }

    /** What was sold and not returned, at the price it went for and at the list price of today. */
    private Report priceVariance(Filter f) {
        List<Map<String, Object>> rows = facts.aggregate(f, Dim.PRODUCT);
        Map<String, BigDecimal> list = new HashMap<>();
        db.rows("""
                SELECT pr.id, pr."salesPrice" / (1 + CASE WHEN pr."taxInclusive" OR t."isInclusive" THEN COALESCE(t.rate, 0)
                       ELSE 0 END / 100) AS price
                  FROM "Product" pr LEFT JOIN "Tax" t ON t.id = pr."taxId" WHERE pr."organizationId" = ?
                UNION ALL
                SELECT mi.id, mi."basePrice" / (1 + CASE WHEN t."isInclusive" THEN t.rate ELSE 0 END / 100)
                  FROM "MenuItem" mi LEFT JOIN "Tax" t ON t.id = mi."taxId" WHERE mi."organizationId" = ?""", org(), org())
                .forEach(r -> list.put(str(r.get("id")), dec(r.get("price"))));
        BigDecimal unlisted = BigDecimal.ZERO;
        List<Map<String, Object>> priced = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            BigDecimal lp = list.getOrDefault(str(r.get("k0")), BigDecimal.ZERO);
            BigDecimal rev = dec(r.get("revenue"));
            if (lp.signum() <= 0) {
                unlisted = unlisted.add(rev);
                continue;
            }
            BigDecimal q = dec(r.get("baseQty"));
            BigDecimal avg = q.signum() == 0 ? null : rev.divide(q, 4, RoundingMode.HALF_UP);
            r.put("listPrice", money(lp));
            r.put("avgPrice", avg == null ? null : money(avg));
            r.put("variance", avg == null ? null : money(avg.subtract(lp)));
            r.put("variancePercent", avg == null ? null : pct(avg.subtract(lp), lp));
            r.put("impact", money(rev.subtract(lp.multiply(q))));
            SalesReportFacts.drillFor(r, Dim.PRODUCT, str(r.get("k0")));
            priced.add(r);
        }
        priced.sort(SalesReportKit.byAsc("impact"));
        Report rep = new Report().col("label", "Product", "text").col("quantity", "Quantity", "qty")
                .col("listPrice", "List price", "money").col("avgPrice", "Avg selling price", "money")
                .col("variance", "Variance / unit", "money").col("variancePercent", "Variance %", "percent")
                .col("impact", "Revenue effect", "money").col("revenue", "Net sales", "money").rows(priced)
                .sumTotals("impact", "revenue").only(SalesReportKit.top(priced, f.cap())).total("label", "Total");
        rep.kpi("impact", "Revenue effect vs list", rep.totals.get("impact"), "money")
                .kpi("below", "Sold below list", priced.stream().filter(r -> dec(r.get("variance")).signum() < 0).count(),
                        "count")
                .kpi("unlisted", "Sales without a list price", money(unlisted), "money");
        return rep.chart("hbar", "label", bar("impact", "Revenue effect")).chartData(SalesReportKit.top(priced, 15))
                .note("List price is the item's current sales price. Both prices are without tax, and the selling price is"
                        + " what was paid after discounts.");
    }
}
