package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.BRANCH;
import static com.inventoryerp.sales.application.SalesReportKit.CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.CHANNEL;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER_CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.ITEM_TYPE;
import static com.inventoryerp.sales.application.SalesReportKit.PAYMENT_MODE;
import static com.inventoryerp.sales.application.SalesReportKit.PRODUCT;
import static com.inventoryerp.sales.application.SalesReportKit.SALESPERSON;
import static com.inventoryerp.sales.application.SalesReportKit.TEAM;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.pct;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Scope;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sales analytics (ADR-S011 phase S10): the sales dashboard, revenue / margin analysis by dimension, customer KPIs,
 * customer profitability and a forecast. Every figure is the report center's ({@link SalesReportFacts},
 * {@link SalesBills}, {@link SalesDocumentReports}), and the pickers mean the same here as there.
 *
 * <p>Customer profitability = revenue − cost − freight (transporter freight of the trips of the customer's sales-order
 * deliveries dispatched in the period; own-fleet running cost waits for fleet trip costing, roadmap 1.9) − rebates booked
 * for the customer in the period − commissions computed on the customer's lines.
 *
 * <p>These figures cover the whole organization, so somebody limited to some branches is refused; the report center gives
 * them the same figures for their branches.
 */
@Service
public class SalesAnalyticsService {

    /** What an analysis can be grouped by. */
    static final Map<String, Dim> DIMENSIONS = new LinkedHashMap<>();

    static {
        DIMENSIONS.put("product", Dim.PRODUCT);
        DIMENSIONS.put("productCategory", Dim.CATEGORY);
        DIMENSIONS.put("itemType", Dim.ITEM_TYPE);
        DIMENSIONS.put("customer", Dim.CUSTOMER);
        DIMENSIONS.put("customerCategory", Dim.CUSTOMER_CATEGORY);
        DIMENSIONS.put("branch", Dim.BRANCH);
        DIMENSIONS.put("salesperson", Dim.SALESPERSON);
        DIMENSIONS.put("team", Dim.TEAM);
        DIMENSIONS.put("channel", Dim.CHANNEL);
        DIMENSIONS.put("paymentMode", Dim.PAYMENT_MODE);
        DIMENSIONS.put("day", Dim.DAY);
        DIMENSIONS.put("week", Dim.WEEK);
        DIMENSIONS.put("month", Dim.MONTH);
        DIMENSIONS.put("quarter", Dim.QUARTER);
        DIMENSIONS.put("year", Dim.YEAR);
    }

    /** Rows a table of customers or products shows; its totals cover all of them. */
    private static final int ROWS = 500;

    private static final int MAX_MONTHS = 12;

    /** The filters of every tab but the forecast; described like a report, which it is not. */
    private static final Def FILTERS = SalesReportSet.def("analytics", "analytics", "Sales analytics", "",
            SalesReportSet.without(SalesReportSet.STD, SalesReportKit.SEARCH), f -> new Report());

    /** What a forecast can be narrowed to: who sells and who buys, for orders do not tell what is sold when. */
    private static final Def FORECAST = SalesReportSet.def("forecast", "analytics", "Sales forecast", "", List.of(BRANCH,
            SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY), f -> new Report());

    private final SalesDb db;
    private final SalesReportFacts facts;
    private final SalesDocumentReports documents;
    private final SalesCommissionService commissions;
    private final SalesAccess access;

    public SalesAnalyticsService(SalesDb db, SalesReportFacts facts, SalesDocumentReports documents,
            SalesCommissionService commissions, SalesAccess access) {
        this.db = db;
        this.facts = facts;
        this.documents = documents;
        this.commissions = commissions;
        this.access = access;
    }

    // ------------------------------------------------------------------ filter

    /** The filter in {@code q}; while it gives no start, over the {@code span} that starts {@code start} (of its end). */
    private static Filter filter(Map<String, String> q, String span, UnaryOperator<LocalDate> start) {
        Map<String, String> p = picks(q);
        for (String k : List.of("from", "to", "span")) {
            if (!blank(q.get(k))) {
                p.put(k, q.get(k));
            }
        }
        if (p.get("from") == null) {
            p.put("from", start.apply(p.get("to") == null ? BusinessZone.today() : SalesDb.date(p.get("to"))).toString());
            p.put("span", span);
        }
        return Filter.parse(p).forReport(FILTERS);
    }

    /** The pickers in {@code q}. */
    private static Map<String, String> picks(Map<String, String> q) {
        Map<String, String> p = new LinkedHashMap<>();
        Filter.PICKS.values().stream().filter(k -> !blank(q.get(k))).forEach(k -> p.put(k, q.get(k)));
        return p;
    }

    /** The first day of the month two months before {@code to}: a quarter up to now. */
    private static LocalDate threeMonths(LocalDate to) {
        return to.withDayOfMonth(1).minusMonths(2);
    }

    /** The pickers chosen in {@code f} that mean nothing for {@code s}, so that the page can say so. */
    private static List<String> ignored(Filter f, Scope s) {
        return f.picks().keySet().stream().filter(k -> !s.knows(k)).toList();
    }

    private void hideCost(List<Map<String, Object>> rows) {
        if (!access.canSeeCost()) {
            rows.forEach(r -> r.keySet().removeIf(SalesAccess::isCostField));
        }
    }

    // ------------------------------------------------------------------ dashboard

    /**
     * Odoo-style tiles: this month against the same days of last month, pipeline, work queues, overdue receivables and a
     * 12-month chart. {@code topCustomers} is this month, {@code topCustomers12Months} the chart's 12 months (the home
     * dashboard panel).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> dashboard(Map<String, String> q) {
        access.assertAllBranches();
        db.forReports();
        LocalDate today = BusinessZone.today();
        LocalDate first = today.withDayOfMonth(1);
        LocalDate from12 = first.minusMonths(11);
        Filter f = filter(picks(q), "day", to -> to).withPeriod(from12, today);
        Map<Dim, List<Map<String, Object>>> year = facts.aggregateEach(f, Dim.MONTH, Dim.CUSTOMER);
        List<Map<String, Object>> chart = new ArrayList<>(SalesReportFacts.fill(year.get(Dim.MONTH), Bucket.MONTH, from12,
                today).stream().map(m -> Obj.of("month", m.get("k0"), "revenue", m.get("revenue"), "margin",
                        m.get("margin"))).toList());
        hideCost(chart);
        BigDecimal thisMonth = dec(chart.getLast().get("revenue"));
        BigDecimal soFar = dec(facts.totals(f.withPeriod(first.minusMonths(1), sameDay(today))).get("revenue"));
        Map<String, Object> quotes = documents.quoteFigures(f);
        Map<String, Object> orders = documents.orderFigures(f);
        Map<String, Object> owed = SalesBills.receivable(db, f);
        Map<String, Object> out = Obj.of("revenueThisMonth", money(thisMonth), "revenueLastMonth",
                chart.get(chart.size() - 2).get("revenue"), "revenueLastMonthToDate", money(soFar), "growthPercent",
                pct(thisMonth.subtract(soFar), soFar.abs()), "quotationsPending", Obj.of("count", quotes.get("count"),
                        "total", quotes.get("value")), "ordersToDeliver", Obj.of("count", orders.get("toDeliver"), "total",
                                orders.get("toDeliverValue")), "ordersToInvoice", orders.get("toInvoice"),
                "ordersToInvoiceValue", orders.get("toInvoiceValue"),
                "overdueReceivables", Obj.of("customers", owed.get("overdueCustomers"), "total", owed.get("overdue")),
                "chart", chart, "topCustomers", topCustomers(facts.aggregate(f.withPeriod(first, today), Dim.CUSTOMER)),
                "topCustomers12Months", topCustomers(year.get(Dim.CUSTOMER)));
        out.put("applied", facts.applied(FILTERS, f, false));
        out.put("ignores", Obj.of("quotationsPending", ignored(f, SalesDocumentReports.QUOTE_SCOPE), "ordersToDeliver",
                ignored(f, SalesDocumentReports.ORDER_SCOPE), "ordersToInvoice", ignored(f,
                        SalesDocumentReports.ORDER_SCOPE), "overdueReceivables", ignored(f, SalesBills.SCOPE)));
        return out;
    }

    /** The day of last month that this month's figures so far compare with: all of it once this month is over. */
    private static LocalDate sameDay(LocalDate today) {
        return today.getDayOfMonth() == today.lengthOfMonth() ? today.withDayOfMonth(1).minusDays(1)
                : today.minusMonths(1);
    }

    /** The five customers with the highest net sales. */
    private static List<Map<String, Object>> topCustomers(List<Map<String, Object>> rows) {
        rows.sort(SalesReportKit.byDesc("revenue"));
        return rows.stream().limit(5).map(r -> Obj.of("partnerId", r.get("k0"), "name", r.get("label"), "revenue",
                r.get("revenue"))).toList();
    }

    // ------------------------------------------------------------------ analysis

    /** Revenue, quantity, cost and margin of the period grouped by {@code groupBy}, compared with nothing. */
    @Transactional(readOnly = true)
    public Map<String, Object> analysis(Map<String, String> q) {
        access.assertAllBranches();
        db.forReports();
        String by = blank(q.get("groupBy")) ? "product" : q.get("groupBy");
        Dim dim = DIMENSIONS.get(by);
        if (dim == null) {
            throw ApiException.badRequest("groupBy must be one of: " + String.join(", ", new java.util.TreeSet<>(
                    DIMENSIONS.keySet())));
        }
        Filter f = filter(q, "days", SalesAnalyticsService::threeMonths);
        Map<Dim, List<Map<String, Object>>> sold = facts.aggregateEach(f, dim);
        Map<String, Object> t = sold.get(null).getFirst();
        List<Map<String, Object>> found = sold.get(dim);
        int all = found.size();
        if (dim.bucket() != null) {
            found = SalesReportFacts.fill(found, dim.bucket(), f.from(), f.to());
        } else {
            found.sort(SalesReportKit.byDesc("revenue"));
            found = SalesReportKit.top(found, ROWS);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : found) {
            Map<String, Object> m = Obj.of("key", r.get("k0"), "label", r.get("k0") == null ? "—" : r.get("label"),
                    "quantity", r.get("quantity"), "revenue", r.get("revenue"), "cost", r.get("cost"), "margin",
                    r.get("margin"), "marginPercent", r.get("marginPercent"), "documents", r.get("documents"), "share",
                    pct(dec(r.get("revenue")), dec(t.get("revenue"))));
            if (dim.bucket() == null) {
                SalesReportFacts.drillFor(m, dim, str(r.get("k0")));
            }
            rows.add(m);
        }
        Map<String, Object> totals = Obj.of("quantity", t.get("quantity"), "revenue", t.get("revenue"), "cost",
                t.get("cost"), "margin", t.get("margin"), "marginPercent", t.get("marginPercent"), "documents",
                t.get("documents"));
        hideCost(rows);
        hideCost(List.of(totals));
        return Obj.of("groupBy", by, "from", f.from(), "to", f.to(), "applied", facts.applied(FILTERS, f, false), "rows",
                rows, "totals", totals, "cut",
                dim.bucket() != null || all <= ROWS ? null : Obj.of("kind", "top", "shown", ROWS, "of", all));
    }

    // ------------------------------------------------------------------ customer KPIs

    /**
     * Average order value, lifetime value, churn and bad debt of the period. Churn is the customers of the period of the
     * same length just before it that did not buy in this one; the lifetime value is what a customer bought on average
     * since the first sale.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> kpis(Map<String, String> q) {
        access.assertAllBranches();
        db.forReports();
        Filter f = filter(q, "month", to -> to.withDayOfMonth(1));
        SalesReportFacts.Split sold = facts.split(f, Dim.CUSTOMER);
        Map<String, Object> t = sold.total();
        Set<String> customers = new HashSet<>();
        sold.rows().stream().filter(r -> r.get("k0") != null && dec(r.get("documents")).signum() > 0).forEach(r -> customers.add(
                str(r.get("k0"))));
        Set<String> earlier = buyers(f.previous());
        long lost = earlier.stream().filter(c -> !customers.contains(c)).count();
        LocalDate start = facts.firstSale();
        BigDecimal lifetime = null;
        if (start != null && !start.isAfter(f.to())) {
            // the walk-in customer is many people, so what they bought says nothing about one
            Sql s = facts.plain(f.withPeriod(start, f.to()), "SELECT sum(f.revenue) AS revenue, count(DISTINCT f.\"partnerId\")"
                    + " FILTER (WHERE f.type = 'sales_invoice') AS customers").add(" AND f.\"partnerId\" IN (SELECT p.id FROM"
                            + " \"Partner\" p WHERE p.code IS DISTINCT FROM ?)", SalesOrderService.WALK_IN_CODE);
            Map<String, Object> life = db.rows(s.toString(), s.params).getFirst();
            long served = dec(life.get("customers")).longValue();
            lifetime = served == 0 ? null : dec(life.get("revenue")).divide(BigDecimal.valueOf(served), 2,
                    RoundingMode.HALF_UP);
        }
        Sql fresh = SalesReportFacts.newCustomers(f, "SELECT count(*) AS n");
        Map<String, Object> out = Obj.of("from", f.from(), "to", f.to(), "revenue", t.get("revenue"), "grossProfit",
                t.get("margin"), "invoices", t.get("documents"), "averageOrderValue", t.get("aov"), "activeCustomers",
                customers.size(), "newCustomers", db.rows(fresh.toString(), fresh.params).getFirst().get("n"),
                "lifetimeValue", lifetime == null ? null : money(lifetime), "lostCustomers", lost, "churnPercent",
                pct(BigDecimal.valueOf(lost), BigDecimal.valueOf(earlier.size())), "badDebt", money(badDebt(f)));
        out.put("compared", Obj.of("from", f.previous().from(), "to", f.previous().to()));
        out.put("applied", facts.applied(FILTERS, f, false));
        out.put("ignores", Obj.of("newCustomers", ignored(f, SalesReportFacts.FIRST_SCOPE), "badDebt", ignored(f,
                SalesBills.SCOPE)));
        hideCost(List.of(out));
        return out;
    }

    /** Who was invoiced in the period; a customer who only returned goods did not buy. */
    private Set<String> buyers(Filter f) {
        Sql s = facts.plain(f, "SELECT DISTINCT f.\"partnerId\" AS id").add(" AND f.type = 'sales_invoice' AND"
                + " f.\"partnerId\" IS NOT NULL");
        Set<String> out = new HashSet<>();
        db.rows(s.toString(), s.params).forEach(r -> out.add(str(r.get("id"))));
        return out;
    }

    /** Invoices and till sales written off in the period, tax included. */
    private BigDecimal badDebt(Filter f) {
        Sql s = new Sql("SELECT COALESCE(sum(w.amount), 0) AS amount FROM " + SalesBills.view(null) + " b JOIN ("
                + "SELECT d.id AS bill, d.\"issueDate\" AS at, d.\"totalAmount\" * " + SalesReportFacts.docRate("d") + " AS amount"
                + " FROM \"Document\" d WHERE d.\"organizationId\" = ? AND d.\"documentType\" = 'credit_note' AND d.status IN"
                + " ('posted', 'paid') AND d.data ->> 'creditType' = 'write_off' UNION ALL SELECT e.\"sourceId\","
                + " e.\"postingDate\", (SELECT sum(l.\"baseCredit\") FROM \"JournalLine\" l WHERE l.\"journalEntryId\" = e.id)"
                + " FROM \"JournalEntry\" e WHERE e.\"organizationId\" = ? AND e.\"sourceType\" = 'pos_invoice_writeoff' AND"
                + " e.\"reversedEntryId\" IS NULL AND e.\"reversalOfId\" IS NULL) w ON w.bill = b.id WHERE 1 = 1",
                SalesBills.params(org(), org()));
        SalesReportKit.apply(s, f.within(SalesBills.SCOPE), SalesBills.SCOPE.dated("w.at"), true);
        return dec(db.rows(s.toString(), s.params).getFirst().get("amount"));
    }

    // ------------------------------------------------------------------ profitability

    /** What a commission line is known by, for the pickers. */
    private static final Map<String, String> COMMISSION_KEYS = Map.of(BRANCH, "branchId", SALESPERSON, "salespersonId", TEAM,
            "customerTeamId", CUSTOMER, "partnerId", CUSTOMER_CATEGORY, "partnerCategoryId", PRODUCT, "productId", CATEGORY,
            "productCategoryId", CHANNEL, "channel", PAYMENT_MODE, "paymentMode", ITEM_TYPE, "itemType");

    /** The freight of a trip belongs to its order; one trip may carry several products. */
    private static final Set<String> FREIGHT_PICKS = Set.of(BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, CHANNEL,
            PAYMENT_MODE);

    /** A rebate belongs to a customer and all they bought. */
    private static final Set<String> REBATE_PICKS = Set.of(CUSTOMER, CUSTOMER_CATEGORY);

    /**
     * Per customer: revenue − cost − freight − rebates − commissions. A cost that cannot be told apart by the chosen
     * filters is left out of every row and named in {@code leftOut}, never shown in part.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> profitability(Map<String, String> q) {
        access.assertAllBranches();
        access.assertCost();
        db.forReports();
        Filter f = filter(q, "days", SalesAnalyticsService::threeMonths);
        boolean rebates = REBATE_PICKS.containsAll(f.picks().keySet());
        boolean freight = FREIGHT_PICKS.containsAll(f.picks().keySet());
        Map<String, Costs> by = new LinkedHashMap<>();
        for (Map<String, Object> r : facts.aggregate(f, Dim.CUSTOMER)) {
            Costs c = by.computeIfAbsent(str(r.get("k0")), k -> new Costs());
            c.revenue = dec(r.get("revenue"));
            c.cost = dec(r.get("cost"));
        }
        if (rebates) {
            // the rebate cost booked in the period, and not the whole accrual of a year that reaches into it
            Sql s = new Sql("SELECT a.\"partnerId\", sum(l.\"baseDebit\" - l.\"baseCredit\") AS amount FROM \"RebateAccrual\" a"
                    + " JOIN \"JournalEntry\" e ON e.\"organizationId\" = a.\"organizationId\" AND e.\"sourceType\" ="
                    + " 'rebate_accrual' AND e.\"sourceId\" = a.id JOIN \"JournalLine\" l ON l.\"journalEntryId\" = e.id JOIN"
                    + " \"Account\" ac ON ac.id = l.\"accountId\" JOIN \"AccountCategory\" g ON g.id = ac.\"categoryId\" LEFT JOIN"
                    + " \"Partner\" p ON p.id = a.\"partnerId\" WHERE a.\"organizationId\" = ? AND g.classification <> 'liability'",
                    org());
            SalesReportKit.apply(s, f, new Scope("e.\"postingDate\"").by(CUSTOMER, "a.\"partnerId\"").by(CUSTOMER_CATEGORY,
                    "p.\"categoryId\""), true);
            db.rows(s.add(" GROUP BY 1").toString(), s.params).forEach(r -> by.computeIfAbsent(str(r.get("partnerId")),
                    k -> new Costs()).rebates = dec(r.get("amount")));
        }
        if (freight) {
            Sql s = new Sql("SELECT o.\"partnerId\", sum(t.\"freightAmount\") AS amount FROM \"FleetLoad\" t JOIN"
                    + " \"FleetDeliveryOrder\" d ON d.id = t.\"deliveryOrderId\" JOIN \"SalesOrder\" o ON d.\"sourceType\" ="
                    + " 'sales_order' AND o.id = d.\"sourceId\" LEFT JOIN \"Partner\" p ON p.id = o.\"partnerId\" WHERE"
                    + " t.\"organizationId\" = ? AND t.\"cancelledAt\" IS NULL AND t.\"freightAmount\" IS NOT NULL", org());
            SalesReportKit.apply(s, f, SalesDocumentReports.ORDER_SCOPE.dated("t.\"dispatchedAt\""), true);
            db.rows(s.add(" GROUP BY 1").toString(), s.params).forEach(r -> by.computeIfAbsent(str(r.get("partnerId")),
                    k -> new Costs()).freight = dec(r.get("amount")));
        }
        for (Map<String, Object> c : commissions.compute(null, f.from(), f.to(), sold(f))) {
            Costs a = by.computeIfAbsent(str(c.get("partnerId")), k -> new Costs());
            a.commissions = a.commissions.add(dec(c.get("amount")));
        }
        Map<String, String> names = facts.names(Dim.CUSTOMER, by.keySet());
        List<Map<String, Object>> rows = new ArrayList<>();
        Costs total = new Costs();
        by.forEach((id, c) -> {
            total.add(c);
            rows.add(c.row(Obj.of("partnerId", id, "name", id == null ? "—" : names.getOrDefault(id, id)), rebates, freight));
        });
        rows.sort(SalesReportKit.byDesc("netContribution"));
        rows.forEach(r -> SalesReportFacts.drillFor(r, Dim.CUSTOMER, str(r.get("partnerId"))));
        List<String> leftOut = new ArrayList<>();
        if (!rebates) {
            leftOut.add("rebates");
        }
        if (!freight) {
            leftOut.add("freight");
        }
        return Obj.of("from", f.from(), "to", f.to(), "applied", facts.applied(FILTERS, f, false), "rows",
                SalesReportKit.top(rows, ROWS), "totals", total.row(Obj.of(),
                rebates, freight), "leftOut", leftOut, "cut", rows.size() <= ROWS ? null : Obj.of("kind", "top", "shown",
                        ROWS, "of", rows.size()));
    }

    /** The commission lines of what {@code f} covers. */
    private static Predicate<Map<String, Object>> sold(Filter f) {
        return l -> f.picks().entrySet().stream().allMatch(pick -> {
            Object v = l.get(COMMISSION_KEYS.get(pick.getKey()));
            return pick.getValue().contains(v == null ? SalesReportKit.NONE : v.toString());
        });
    }

    /** What a customer brought in and cost. */
    private static final class Costs {
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal freight = BigDecimal.ZERO;
        BigDecimal rebates = BigDecimal.ZERO;
        BigDecimal commissions = BigDecimal.ZERO;

        void add(Costs c) {
            revenue = revenue.add(c.revenue);
            cost = cost.add(c.cost);
            freight = freight.add(c.freight);
            rebates = rebates.add(c.rebates);
            commissions = commissions.add(c.commissions);
        }

        Map<String, Object> row(Map<String, Object> r, boolean withRebates, boolean withFreight) {
            BigDecimal gross = revenue.subtract(cost);
            BigDecimal net = gross.subtract(freight).subtract(rebates).subtract(commissions);
            r.putAll(Obj.of("revenue", money(revenue), "cost", money(cost), "grossMargin", money(gross), "rebates",
                    withRebates ? money(rebates) : null, "commissions", money(commissions), "freight",
                    withFreight ? money(freight) : null, "netContribution", money(net), "netPercent", pct(net, revenue)));
            return r;
        }
    }

    // ------------------------------------------------------------------ forecast

    /** {@link #forecast(int, Filter)} for the whole organization or the pickers in {@code q}. */
    @Transactional(readOnly = true)
    public Map<String, Object> forecast(int months, Map<String, String> q) {
        access.assertAllBranches();
        db.forReports();
        Filter f = Filter.parse(picks(q)).forReport(FORECAST);
        Map<String, Object> out = forecast(months, f);
        out.put("applied", facts.applied(FORECAST, f, false));
        return out;
    }

    /**
     * Revenue forecast from this month on: what this month has invoiced so far, the run rate (average net revenue of the
     * last three full months, or of the ones since the first sale), confirmed order value not yet invoiced (by commitment
     * / requested date, else this month), open quotations weighted by the 90-day conversion rate (by validity date) and
     * agreement balances spread evenly to their end date. The components are reported separately; {@code expected} = max(run
     * rate, invoiced + orders + quotations + agreements). Agreements have no branch: a branch's forecast has none.
     */
    Map<String, Object> forecast(int monthsRaw, Filter f) {
        int months = Math.max(1, Math.min(MAX_MONTHS, monthsRaw));
        LocalDate today = BusinessZone.today();
        LocalDate first = today.withDayOfMonth(1);
        List<LocalDate> buckets = new ArrayList<>();
        Map<LocalDate, BigDecimal[]> by = new LinkedHashMap<>();
        for (int i = 0; i < months; i++) {
            buckets.add(first.plusMonths(i));
            by.put(first.plusMonths(i), new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
        }
        by.get(first)[3] = dec(facts.totals(f.withPeriod(first, today)).get("revenue")).max(BigDecimal.ZERO);
        BigDecimal runRate = runRate(f, first);

        // Open order value still to invoice; goods returned and credited or written off will never be (ADR-S094 §4.5).
        Sql orders = new Sql("SELECT COALESCE(o.\"commitmentDate\", o.\"requestedDate\") AS due, sum(GREATEST(l.quantity -"
                + " l.\"qtyCancelled\" - l.\"qtyReturnCredited\" - l.\"qtyWrittenOff\" - (l.\"qtyInvoiced\" - l.\"qtyCredited\"), 0)"
                + " * l.\"lineSubtotal\" / NULLIF(l.quantity, 0) * " + SalesReportFacts.offerRate("o",
                        "company_day(o.\"confirmedAt\")") + ") AS value FROM \"SalesOrder\" o JOIN \"SalesOrderLine\" l ON"
                + " l.\"orderId\" = o.id LEFT JOIN \"Partner\" p ON p.id = o.\"partnerId\" WHERE o.\"organizationId\" = ? AND"
                + " o.status = 'confirmed' AND o.\"deletedAt\" IS NULL", org());
        SalesReportKit.apply(orders, f, SalesDocumentReports.ORDER_SCOPE, false);
        db.rows(orders.add(" GROUP BY 1").toString(), orders.params).forEach(r -> add(by, first, r, 0, BigDecimal.ONE));

        Sql sent = new Sql("SELECT count(*) FILTER (WHERE q.status NOT IN ('draft', 'cancelled')) AS quotes, count(*) FILTER"
                + " (WHERE q.status = 'converted') AS converted FROM \"SalesQuotation\" q LEFT JOIN \"Partner\" p ON p.id ="
                + " q.\"partnerId\" WHERE q.\"organizationId\" = ? AND q.\"deletedAt\" IS NULL AND q.\"issueDate\" >="
                + " company_today() - 90", org());
        SalesReportKit.apply(sent, f, SalesDocumentReports.QUOTE_SCOPE, false);
        Map<String, Object> won = db.rows(sent.toString(), sent.params).getFirst();
        BigDecimal rate = dec(won.get("quotes")).signum() == 0 ? BigDecimal.ZERO : dec(won.get("converted")).divide(
                dec(won.get("quotes")), 4, RoundingMode.HALF_UP);
        Sql quotes = new Sql("SELECT q.\"validUntil\" AS due, sum(q.subtotal * " + SalesReportFacts.offerRate("q",
                "q.\"issueDate\"") + ") AS value FROM \"SalesQuotation\" q LEFT JOIN \"Partner\" p ON p.id = q.\"partnerId\" WHERE"
                + " q.\"organizationId\" = ? AND q.status IN ('approved', 'sent', 'accepted') AND q.\"deletedAt\" IS NULL AND"
                + " (q.\"validUntil\" IS NULL OR q.\"validUntil\" >= company_today())", org());
        SalesReportKit.apply(quotes, f, SalesDocumentReports.QUOTE_SCOPE, false);
        db.rows(quotes.add(" GROUP BY 1").toString(), quotes.params).forEach(r -> add(by, first, r, 1, rate));

        for (Map<String, Object> a : agreements(f)) {
            LocalDate end = SalesReportKit.asDate(a.get("endDate"));
            long span = Math.max(1, ChronoUnit.MONTHS.between(first, end.withDayOfMonth(1)) + 1);
            BigDecimal perMonth = dec(a.get("balance")).divide(BigDecimal.valueOf(span), 2, RoundingMode.HALF_UP);
            buckets.stream().filter(b -> !b.isAfter(end)).forEach(b -> by.get(b)[2] = by.get(b)[2].add(perMonth));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        by.forEach((month, v) -> rows.add(Obj.of("month", Bucket.MONTH.key(month), "runRate", money(runRate), "invoiced",
                money(v[3]), "openOrders", money(v[0]), "weightedQuotations", money(v[1]), "agreements", money(v[2]),
                "expected", money(v[0].add(v[1]).add(v[2]).add(v[3]).max(runRate)))));
        return Obj.of("horizon", first.plusMonths(months).minusDays(1), "conversionRate", JsNumbers.js(rate.multiply(
                SalesReportKit.HUNDRED).setScale(1, RoundingMode.HALF_UP)), "months", rows);
    }

    /** Average net revenue of the last three whole months; of fewer when the first sale is more recent. */
    private BigDecimal runRate(Filter f, LocalDate thisMonth) {
        LocalDate start = facts.firstSale();
        LocalDate from = thisMonth.minusMonths(3);
        if (start != null && start.withDayOfMonth(1).isAfter(from)) {
            from = start.withDayOfMonth(1);
        }
        if (start == null || !from.isBefore(thisMonth)) {
            return BigDecimal.ZERO;
        }
        BigDecimal sold = dec(facts.totals(f.withPeriod(from, thisMonth.minusDays(1))).get("revenue"));
        return sold.divide(BigDecimal.valueOf(ChronoUnit.MONTHS.between(from, thisMonth)), 2, RoundingMode.HALF_UP);
    }

    /** Adds {@code r.value × share} to the month {@code r.due} is in; what is late or has no date is due this month. */
    private static void add(Map<LocalDate, BigDecimal[]> by, LocalDate first, Map<String, Object> r, int i,
            BigDecimal share) {
        LocalDate due = SalesReportKit.asDate(r.get("due"));
        BigDecimal[] slot = by.get(due == null || due.isBefore(first) ? first : due.withDayOfMonth(1));
        if (slot != null) {
            slot[i] = slot[i].add(dec(r.get("value")).multiply(share));
        }
    }

    /** Value not yet released of the active agreements (balance × agreed net price); releases matched per line, variant first. */
    private List<Map<String, Object>> agreements(Filter f) {
        if (f.picked(BRANCH)) {
            return List.of();
        }
        Sql s = new Sql("SELECT a.\"endDate\", sum(GREATEST(al.\"contractQty\" - COALESCE(rel.qty, 0), 0) * al.\"unitPrice\""
                + " * (1 - al.\"discountPercent\" / 100)) * " + SalesReportFacts.dealRate("a", "company_today()") + " AS balance"
                + " FROM \"SalesAgreement\" a JOIN \"SalesAgreementLine\" al ON al.\"agreementId\" = a.id LEFT JOIN \"Partner\" p ON"
                + " p.id = a.\"partnerId\" LEFT JOIN LATERAL (SELECT sum((l.quantity - l.\"qtyCancelled\") * l.\"uomFactor\") AS"
                + " qty FROM \"SalesOrderLine\" l JOIN \"SalesOrder\" o ON o.id = l.\"orderId\" WHERE o.\"agreementId\" = a.id AND"
                + " o.\"deletedAt\" IS NULL AND o.status IN ('confirmed', 'done') AND " + SalesAgreementService.RELEASE_MATCH
                + ") rel ON true WHERE a.\"organizationId\" = ? AND a.status = 'active' AND a.\"endDate\" >= company_today()",
                org());
        SalesReportKit.apply(s, f, new Scope(null).by(SALESPERSON, "p.\"salespersonId\"").by(TEAM, "p.\"salesTeamId\"")
                .by(CUSTOMER, "a.\"partnerId\"").by(CUSTOMER_CATEGORY, "p.\"categoryId\""), false);
        return db.rows(s.add(" GROUP BY a.id").toString(), s.params).stream().filter(r -> dec(r.get("balance")).signum() > 0
                && !Objects.isNull(r.get("endDate"))).toList();
    }
}
