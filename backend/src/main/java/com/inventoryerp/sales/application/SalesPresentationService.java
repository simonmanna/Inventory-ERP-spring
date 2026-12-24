package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.BRANCH;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER_CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.PERIOD;
import static com.inventoryerp.sales.application.SalesReportKit.SALESPERSON;
import static com.inventoryerp.sales.application.SalesReportKit.TEAM;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.pct;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Listing;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Scope;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stakeholder sales presentation: one read-only snapshot of {@code [from, to]} compared with the period of equal length
 * just before it, from which the web client renders a slide deck (PPTX). Every figure is the report center's, so a slide
 * and the report behind it say the same; the commercial funnel counts quotations issued, orders confirmed and orders
 * cancelled in the period; the pipeline is the CRM opportunity book; field activity is the completed CRM activities
 * of the period and the follow-up plan its open activities plus the sales advisor's advisories.
 *
 * <p>The deck can be made for a branch, a salesperson, a team or a customer type. A section that cannot be told apart that
 * way (the pipeline has no branch) is left out and named in {@code leftOut}; it never shows the whole company's figure on
 * somebody's slide.
 */
@Service
public class SalesPresentationService {

    static final int MAX_DAYS = 366;
    private static final int TREND_BUCKETS = 6;
    private static final int TOP_CATEGORIES = 6;
    private static final int TOP_PRODUCTS = 8;
    private static final int TOP_PEOPLE = 10;

    private static final Def FILTERS = SalesReportSet.def("presentation", "analytics", "Sales presentation", "", List.of(
            PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER_CATEGORY), f -> new Report());

    private static final List<Dim> BY_PRODUCT = List.of(Dim.CATEGORY, Dim.PRODUCT);

    private final SalesDb db;
    private final SalesReportFacts facts;
    private final SalesDocumentReports documents;
    private final SalesAnalyticsService analytics;
    private final SalesAdvisorService advisor;
    private final SalesAccess access;

    public SalesPresentationService(SalesDb db, SalesReportFacts facts, SalesDocumentReports documents,
            SalesAnalyticsService analytics, SalesAdvisorService advisor, SalesAccess access) {
        this.db = db;
        this.facts = facts;
        this.documents = documents;
        this.analytics = analytics;
        this.advisor = advisor;
        this.access = access;
    }

    /** Change in percent of the earlier figure; null when there was none. */
    private static Object change(Object current, Object previous) {
        BigDecimal before = dec(previous);
        return before.signum() == 0 ? null : pct(dec(current).subtract(before), before.abs());
    }

    private static Map<String, Object> compare(Object current, Object previous) {
        return Obj.of("current", money(dec(current)), "previous", money(dec(previous)), "changePercent", change(current,
                previous));
    }

    /** The filter of the deck: the last seven days while no period is given. */
    private static Filter filter(Map<String, String> q) {
        LocalDate to = blank(q.get("to")) ? BusinessZone.today() : SalesDb.date(q.get("to"));
        LocalDate from = blank(q.get("from")) ? to.minusDays(6) : SalesDb.date(q.get("from"));
        if (from.isAfter(to)) {
            throw ApiException.badRequest("from must not be after to");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            throw ApiException.badRequest("The presentation period cannot exceed " + MAX_DAYS + " days");
        }
        Map<String, String> p = new LinkedHashMap<>(Map.of("from", from.toString(), "to", to.toString()));
        if (!blank(q.get("span"))) {
            p.put("span", q.get("span"));
        } else if (blank(q.get("from"))) {
            p.put("span", "days");
        }
        for (String k : List.of(BRANCH, SALESPERSON, TEAM, CUSTOMER_CATEGORY)) {
            String param = Filter.PICKS.get(k);
            if (!blank(q.get(param))) {
                p.put(param, q.get(param));
            }
        }
        return Filter.parse(p).forReport(FILTERS);
    }

    /** The full deck data set of the filter in {@code q}. */
    @Transactional(readOnly = true)
    public Map<String, Object> snapshot(Map<String, String> q) {
        access.assertAllBranches();
        db.forReports();
        Filter f = filter(q);
        Filter before = f.previous();
        long days = ChronoUnit.DAYS.between(f.from(), f.to()) + 1;
        Map<List<Dim>, List<Map<String, Object>>> now = facts.read(f, null, List.of(List.of(Dim.CATEGORY), List.of(
                Dim.CUSTOMER), List.of(Dim.SALESPERSON), BY_PRODUCT, List.of()));
        Map<String, Object> total = now.get(List.of()).getFirst();
        Map<Dim, List<Map<String, Object>>> then = facts.aggregateEach(before, Dim.CATEGORY, Dim.CUSTOMER);
        List<String> leftOut = new ArrayList<>();

        Map<String, Object> out = Obj.of("organization", db.row("SELECT name, \"currencyCode\" FROM \"Organization\" WHERE"
                + " id = ?", org()), "period", Obj.of("from", f.from(), "to", f.to(), "days", days, "span", f.span().id()), "previousPeriod",
                Obj.of("from", before.from(), "to", before.to()), "olderPeriod", Obj.of("from", before.previous().from(), "to",
                        before.previous().to()), "generatedAt", Instant.now(), "applied", facts.applied(
                        FILTERS, f, false));
        out.put("kpis", kpis(total, then.get(null).getFirst(), f, before));
        out.put("categories", categories(now.get(List.of(Dim.CATEGORY)), now.get(BY_PRODUCT), then.get(Dim.CATEGORY)));
        out.put("trend", trend(f, days));
        out.put("topCustomers", topCustomers(now.get(List.of(Dim.CUSTOMER)), then.get(Dim.CUSTOMER), dec(total.get(
                "revenue"))));
        out.put("salespeople", salespeople(now.get(List.of(Dim.SALESPERSON))));
        // a deal has no branch, an activity neither branch nor team, an advisory is about the whole company
        out.put("pipeline", f.picked(BRANCH) ? skip(leftOut, "pipeline") : pipeline(f));
        out.put("lostBusiness", documents.lost(f, TOP_PEOPLE).stream().map(r -> Obj.of("kind", r.get("kind"), "number",
                r.get("number"), "customer", r.get("customer"), "value", money(dec(r.get("value"))), "reason",
                r.get("reason"), "date", r.get("date"))).toList());
        out.put("receivables", receivables(f));
        out.put("activities", f.picked(BRANCH) || f.picked(TEAM) ? skip(leftOut, "activities") : activities(f));
        out.put("forecast", analytics.forecast(3, f));
        out.put("advisories", !f.picks().isEmpty() ? skip(leftOut, "advisories") : advisor.advisories().stream().limit(8)
                .toList());
        out.put("leftOut", leftOut);
        return out;
    }

    private static Object skip(List<String> leftOut, String section) {
        leftOut.add(section);
        return null;
    }

    /** {@code r} without what shows cost, for somebody who may not see it. */
    private Map<String, Object> visible(Map<String, Object> r) {
        if (!access.canSeeCost()) {
            r.keySet().removeIf(SalesAccess::isCostField);
        }
        return r;
    }

    // ------------------------------------------------------------------ KPIs

    private Map<String, Object> kpis(Map<String, Object> t, Map<String, Object> p, Filter f, Filter before) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("revenue", compare(t.get("revenue"), p.get("revenue")));
        out.put("margin", compare(t.get("margin"), p.get("margin")));
        out.put("marginPercent", Obj.of("current", t.get("marginPercent"), "previous", p.get("marginPercent")));
        out.put("invoices", Obj.of("current", t.get("documents"), "previous", p.get("documents")));
        out.put("activeCustomers", Obj.of("current", t.get("customers"), "previous", p.get("customers")));
        out.put("averageInvoice", compare(t.get("aov"), p.get("aov")));
        out.put("quantity", Obj.of("current", t.get("quantity"), "previous", p.get("quantity")));

        Map<String, Object> quotes = documents.quotesIssued(f);
        out.put("quotationsIssued", Obj.of("count", quotes.get("count"), "value", quotes.get("total"), "previousCount",
                documents.quotesIssued(before).get("count"), "converted", quotes.get("converted"), "conversionPercent",
                pct(dec(quotes.get("converted")), dec(quotes.get("count")))));
        Map<String, Object> orders = documents.ordersConfirmed(f);
        Map<String, Object> earlier = documents.ordersConfirmed(before);
        out.put("ordersConfirmed", Obj.of("count", orders.get("count"), "value", orders.get("total"), "previousCount",
                earlier.get("count"), "previousValue", earlier.get("total")));
        Map<String, Object> lost = documents.lostFigures(f);
        out.put("ordersLost", Obj.of("count", lost.get("count"), "value", lost.get("value"), "cancelledOrders",
                lost.get("orders"), "lostQuotations", lost.get("quotations")));
        out.put("collections", compare(collected(f), collected(before)));
        Sql fresh = SalesReportFacts.newCustomers(f, "SELECT count(*) AS n");
        out.put("newCustomers", db.rows(fresh.toString(), fresh.params).getFirst().get("n"));
        return visible(out);
    }

    /** Cash collected, as the collection targets and the performance module count it. */
    private Object collected(Filter f) {
        Sql s = new Sql("SELECT COALESCE(sum(x.amount), 0) AS amount FROM ").add(SalesBillingReports.cashCollected(f.from(),
                f.to())).add(" x WHERE 1 = 1");
        SalesReportKit.apply(s, f, new Scope(null).by(BRANCH, "x.\"branchId\"").by(SALESPERSON, "x.\"salespersonId\"")
                .by(TEAM, "x.\"teamId\"").by(CUSTOMER_CATEGORY, "x.\"customerCategoryId\""), false);
        return db.rows(s.toString(), s.params).getFirst().get("amount");
    }

    // ------------------------------------------------------------------ categories / products

    /**
     * Sales by category with the best of its products ({@code sold}: by category and product); quantities are in each
     * product's base unit.
     */
    private List<Map<String, Object>> categories(List<Map<String, Object>> now, List<Map<String, Object>> sold,
            List<Map<String, Object>> then) {
        BigDecimal total = SalesReportKit.sum(now, "revenue");
        Map<Object, Map<String, Object>> earlier = new HashMap<>();
        then.forEach(r -> earlier.put(r.get("k0"), r));
        Map<Object, List<Map<String, Object>>> items = new HashMap<>();
        sold.sort(SalesReportKit.byDesc("revenue"));
        sold.forEach(r -> items.computeIfAbsent(r.get("k0"), k -> new ArrayList<>()).add(r));
        Map<String, Map<String, Object>> known = items(sold.stream().map(r -> str(r.get("k1"))).toList());

        now.sort(SalesReportKit.byDesc("revenue"));
        List<Map<String, Object>> out = new ArrayList<>();
        boolean more = now.size() > TOP_CATEGORIES;
        for (Map<String, Object> c : more ? now.subList(0, TOP_CATEGORIES - 1) : now) {
            List<Map<String, Object>> rows = items.getOrDefault(c.get("k0"), List.of());
            List<Object> units = rows.stream().map(r -> known.getOrDefault(str(r.get("k1")), Map.of()).get("unit")).filter(
                    u -> u != null).distinct().toList();
            boolean oneUnit = units.size() == 1;
            Object previous = earlier.getOrDefault(c.get("k0"), Map.of()).getOrDefault("revenue", 0);
            Map<String, Object> cat = Obj.of("key", c.get("k0"), "label", c.get("k0") == null ? "Uncategorised" : c.get("label"),
                    "unit", oneUnit ? units.getFirst() : null, "quantity", oneUnit ? c.get("quantity") : null, "revenue",
                    c.get("revenue"), "previousRevenue", previous, "changePercent", change(c.get("revenue"), previous),
                    "margin", c.get("margin"), "marginPercent", c.get("marginPercent"), "sharePercent", pct(dec(c.get(
                            "revenue")), total), "productCount", rows.size());
            cat.put("products", rows.stream().limit(TOP_PRODUCTS).map(r -> {
                Map<String, Object> item = known.getOrDefault(str(r.get("k1")), Map.of());
                return visible(Obj.of("key", r.get("k1"), "label", item.getOrDefault("name", r.get("label1")), "unit",
                        item.get("unit"), "quantity", r.get("quantity"), "revenue", r.get("revenue"), "margin",
                        r.get("margin"), "marginPercent", r.get("marginPercent"), "sharePercent", pct(dec(r.get("revenue")),
                                dec(c.get("revenue")))));
            }).toList());
            out.add(visible(cat));
        }
        if (more) {
            List<Map<String, Object>> rest = now.subList(TOP_CATEGORIES - 1, now.size());
            BigDecimal revenue = SalesReportKit.sum(rest, "revenue");
            BigDecimal margin = SalesReportKit.sum(rest, "margin");
            BigDecimal previous = rest.stream().map(c -> dec(earlier.getOrDefault(c.get("k0"), Map.of()).get("revenue")))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            out.add(visible(Obj.of("key", "__other", "label", "Other categories", "unit", null, "quantity", null, "revenue",
                    money(revenue), "previousRevenue", money(previous), "changePercent", change(revenue, previous), "margin",
                    money(margin), "marginPercent", pct(margin, revenue), "sharePercent", pct(revenue, total),
                    "productCount", rest.stream().mapToInt(c -> items.getOrDefault(c.get("k0"), List.of()).size()).sum(),
                    "products", List.of())));
        }
        return out;
    }

    /** Name and base unit of products, and the names of menu items. */
    private Map<String, Map<String, Object>> items(Collection<String> keys) {
        List<String> ids = keys.stream().filter(k -> k != null && !k.startsWith(SalesReportFacts.CHARGE)).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Object> params = new ArrayList<>(List.of(org(), org()));
        params.addAll(ids);
        Map<String, Map<String, Object>> out = new HashMap<>();
        db.rows("SELECT x.id, x.name, COALESCE(u.symbol, u.name) AS unit FROM (SELECT id, name, \"uomId\" FROM \"Product\" WHERE"
                + " \"organizationId\" = ? UNION ALL SELECT id, name, NULL FROM \"MenuItem\" WHERE \"organizationId\" = ?) x"
                + " LEFT JOIN \"UnitOfMeasure\" u ON u.id = x.\"uomId\" WHERE x.id IN (" + SalesDb.marks(ids.size()) + ")",
                params).forEach(r -> out.put(str(r.get("id")), r));
        return out;
    }

    // ------------------------------------------------------------------ trend

    /**
     * Revenue and margin per bucket: a period of up to 45 days closes a row of {@value #TREND_BUCKETS} periods, each the one
     * before the next (the last six weeks, the last six months); a longer one is split into calendar months.
     */
    private Map<String, Object> trend(Filter f, long days) {
        List<LocalDate[]> buckets = new ArrayList<>();
        boolean periods = days <= 45;
        if (periods) {
            LocalDate[] b = {f.from(), f.to()};
            for (int i = 0; i < TREND_BUCKETS; i++) {
                buckets.addFirst(b);
                b = f.span().before(b[0], b[1]);
            }
        } else {
            for (LocalDate m = f.from().withDayOfMonth(1); !m.isAfter(f.to()); m = m.plusMonths(1)) {
                LocalDate end = m.plusMonths(1).minusDays(1);
                buckets.add(new LocalDate[] {m.isBefore(f.from()) ? f.from() : m, end.isAfter(f.to()) ? f.to() : end});
            }
        }
        List<Map<String, Object>> sold = facts.aggregate(f.withPeriod(buckets.getFirst()[0], buckets.getLast()[1]), Dim.DAY,
                Dim.CATEGORY);
        // stretches of months that are still running leave days between them out
        sold.removeIf(r -> buckets.stream().noneMatch(b -> within(r, b)));
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        Map<String, Object> labels = new HashMap<>();
        sold.forEach(r -> {
            String key = String.valueOf(r.get("k1"));
            totals.merge(key, dec(r.get("revenue")), BigDecimal::add);
            labels.put(key, r.get("k1") == null ? "Uncategorised" : r.get("label1"));
        });
        List<String> top = totals.entrySet().stream().sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                .limit(4).map(Map.Entry::getKey).toList();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LocalDate[] b : buckets) {
            List<Map<String, Object>> in = sold.stream().filter(r -> within(r, b)).toList();
            Map<String, Object> byCategory = new LinkedHashMap<>();
            top.forEach(c -> byCategory.put(c, money(SalesReportKit.sum(in.stream().filter(r -> c.equals(String.valueOf(
                    r.get("k1")))).toList(), "revenue"))));
            rows.add(visible(Obj.of("from", b[0], "to", b[1], "revenue", money(SalesReportKit.sum(in, "revenue")), "margin",
                    money(SalesReportKit.sum(in, "margin")), "byCategory", byCategory)));
        }
        return Obj.of("granularity", periods ? "period" : "month", "series", top.stream().map(c -> Obj.of("key", c, "label",
                labels.get(c))).toList(), "buckets", rows);
    }

    /** Whether the day of {@code r} lies in {@code span}. */
    private static boolean within(Map<String, Object> r, LocalDate[] span) {
        LocalDate d = LocalDate.parse(str(r.get("k0")));
        return !d.isBefore(span[0]) && !d.isAfter(span[1]);
    }

    // ------------------------------------------------------------------ customers / salespeople

    private static List<Map<String, Object>> topCustomers(List<Map<String, Object>> now, List<Map<String, Object>> then,
            BigDecimal total) {
        Map<Object, Object> earlier = new HashMap<>();
        then.forEach(r -> earlier.put(r.get("k0"), r.get("revenue")));
        now.sort(SalesReportKit.byDesc("revenue"));
        return now.stream().limit(TOP_PEOPLE).map(r -> {
            Object before = earlier.getOrDefault(r.get("k0"), 0);
            return Obj.of("partnerId", r.get("k0"), "name", r.get("k0") == null ? "—" : r.get("label"), "revenue",
                    r.get("revenue"), "previousRevenue", before, "changePercent", change(r.get("revenue"), before),
                    "sharePercent", pct(dec(r.get("revenue")), total), "invoices", r.get("documents"));
        }).toList();
    }

    private List<Map<String, Object>> salespeople(List<Map<String, Object>> now) {
        now.sort(SalesReportKit.byDesc("revenue"));
        return now.stream().limit(TOP_PEOPLE).map(r -> visible(Obj.of("userId", r.get("k0"), "name", r.get("k0") == null
                ? "Unassigned" : r.get("label"), "revenue", r.get("revenue"), "margin", r.get("margin"), "marginPercent",
                r.get("marginPercent"), "customers", r.get("customers"), "invoices", r.get("documents")))).toList();
    }

    // ------------------------------------------------------------------ pipeline

    private Map<String, Object> pipeline(Filter f) {
        Listing open = documents.deals(f, SalesDocumentReports.OPEN_DEAL, null);
        Listing won = documents.deals(f, " AND dl.status = 'won'", "dl.\"wonAt\"");
        Listing lost = documents.deals(f, " AND dl.status = 'lost'", "dl.\"lostAt\"");
        Map<String, Object> o = open.totals("amount", "weighted");
        Map<String, Object> w = won.totals("amount");
        Map<String, Object> l = lost.totals("amount");
        Map<String, Object> made = documents.deals(f, "", "dl.\"createdAt\"").totals(
                "leads|count(*) FILTER (WHERE x.kind = 'lead')",
                "opportunities|count(*) FILTER (WHERE x.kind = 'opportunity')");
        List<Map<String, Object>> stages = open.by("COALESCE(x.stage, '(no stage)')", "sequence|min(x.\"stageSequence\")",
                "amount");
        stages.sort(java.util.Comparator.comparing(r -> r.get("sequence") == null ? BigDecimal.valueOf(999) : dec(r.get(
                "sequence"))));
        Map<String, Object> out = Obj.of("open", Obj.of("count", o.get("count"), "value", o.get("amount"), "weighted",
                o.get("weighted")), "won", Obj.of("count", w.get("count"), "value", w.get("amount")), "lost", Obj.of("count",
                        l.get("count"), "value", l.get("amount")), "newLeads", made.get("leads"), "newOpportunities",
                made.get("opportunities"), "winRatePercent", pct(dec(w.get("count")), dec(w.get("count")).add(dec(l.get(
                        "count")))));
        out.put("byStage", stages.stream().map(r -> Obj.of("stage", r.get("label"), "count", r.get("count"), "value",
                r.get("amount"))).toList());
        out.put("lostReasons", lost.by("x.\"lostReason\"", "amount").stream().map(r -> Obj.of("reason", r.get("label"),
                "count", r.get("count"), "value", r.get("amount"))).toList());
        out.put("topOpen", open.rows("x.amount DESC NULLS LAST, x.id", TOP_PRODUCTS).stream().map(r -> Obj.of("id",
                r.get("id"), "name", r.get("name"), "customer", r.get("customer"), "stage", r.get("stage") == null
                        ? "(no stage)" : r.get("stage"), "amount", money(dec(r.get("amount"))), "probability",
                r.get("probability"), "expectedClose", SalesReportKit.asDate(r.get("expectedClose")), "owner",
                r.get("salesperson"))).toList());
        return out;
    }

    // ------------------------------------------------------------------ receivables / activities

    /**
     * What is owed today, whatever the period, aged by due date like the aging report. {@code overdueWaiting} is the
     * part of the overdue debts nobody is asked for yet, because the move from other books is not finished (ADR-S108);
     * only when there is any.
     */
    private Map<String, Object> receivables(Filter f) {
        String late = "company_today() - x.\"dueDate\"";
        Map<String, Object> t = new Listing(db, SalesBills.open(f, SalesBills.INVOICE, null, "")).totals("amountResidual",
                owed("current", "(" + late + " <= 0 OR x.\"dueDate\" IS NULL)"), owed("d30", late
                + " BETWEEN 1 AND 30"),
                owed("d60", late + " BETWEEN 31 AND 60"), owed("d90", late + " BETWEEN 61 AND 90"),
                owed("older", late + " > 90"), owed("waiting", late + " > 0 AND x.\"oldBalance\" AND "
                        + OpeningDocument.waitsById("x.id")),
                "customers|count(DISTINCT x.\"partnerId\") FILTER (WHERE " + late + " > 0)");
        Map<String, Object> out = Obj.of("total", t.get("amountResidual"), "overdue", money(dec(t.get("amountResidual"))
                .subtract(dec(t.get("current")))), "overdueCustomers", t.get("customers"), "aging", List.of(
                        Obj.of("bucket", "Current", "amount", t.get("current")),
                        Obj.of("bucket", "1-30 days", "amount", t.get("d30")),
                        Obj.of("bucket", "31-60 days", "amount", t.get("d60")),
                        Obj.of("bucket", "61-90 days", "amount", t.get("d90")),
                        Obj.of("bucket", "90+ days", "amount", t.get("older"))));
        if (dec(t.get("waiting")).signum() > 0) {
            out.put("overdueWaiting", t.get("waiting"));
        }
        return out;
    }

    private static String owed(String key, String when) {
        return key + "|COALESCE(sum(x.\"amountResidual\") FILTER (WHERE " + when + "), 0)";
    }

    private static final String ACTIVITIES = " FROM \"Activity\" a LEFT JOIN \"Partner\" p ON p.id = a.\"partnerId\" LEFT JOIN"
            + " \"Deal\" d ON d.id = a.\"dealId\" WHERE a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL";

    private static final String DONE_AT = "COALESCE(a.\"completedAt\", a.\"occurredAt\")";

    private List<Map<String, Object>> activities(Filter f, String select, String where, boolean period, String tail) {
        Sql s = new Sql("SELECT " + select + ACTIVITIES + where, org());
        SalesReportKit.apply(s, f, new Scope(DONE_AT).by(SALESPERSON, "COALESCE(a.\"assignedToId\", a.\"createdById\")")
                .by(CUSTOMER_CATEGORY, "p.\"categoryId\""), period);
        return db.rows(s.add(tail).toString(), s.params);
    }

    private Map<String, Object> activities(Filter f) {
        Map<String, Object> counts = new LinkedHashMap<>();
        activities(f, "a.type::text AS type, count(*) AS count", " AND a.type IN ('call', 'email', 'meeting', 'task') AND"
                + " (a.completed OR a.type IN ('call', 'email', 'meeting'))", true, " GROUP BY 1").forEach(r -> counts.put(
                        str(r.get("type")), r.get("count")));
        String cols = "a.type::text AS type, a.title, COALESCE(p.name, d.name) AS subject, company_day(%s) AS date";
        // what is planned up to two weeks after the period; its late ones first
        return Obj.of("counts", counts, "highlights", activities(f, cols.formatted(DONE_AT), " AND a.type IN ('meeting',"
                + " 'call')", true, " ORDER BY (a.type = 'meeting') DESC, 4 DESC, a.id LIMIT 8"), "upcoming", activities(f,
                        cols.formatted("a.\"dueAt\""), " AND NOT a.completed AND a.status NOT IN ('done', 'cancelled') AND"
                                + " a.\"dueAt\" IS NOT NULL AND company_day(a.\"dueAt\") <= DATE '" + f.to().plusDays(14) + "'",
                        false, " ORDER BY a.\"dueAt\", a.id LIMIT 10"));
    }
}
