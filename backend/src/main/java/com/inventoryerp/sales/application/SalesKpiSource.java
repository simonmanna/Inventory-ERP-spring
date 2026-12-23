package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiShare;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiTarget;
import com.inventoryerp.performance.spi.KpiTargetQuery;
import com.inventoryerp.performance.spi.KpiUnit;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The sales figures of the performance module (docs/spec/performance.md section 8). Each one is read once per period for
 * all salespeople, from the same facts and conditions as the report it must equal (SRC-2).
 */
@Component
class SalesKpiSource implements KpiSource {

    static final String NET_SALES = "sales.net_sales";
    static final String UNITS = "sales.units_sold";
    static final String PROFIT = "sales.gross_profit";
    static final String ORDERS = "sales.confirmed_orders";
    static final String CUSTOMERS = "sales.new_customers";
    static final String CASH = "sales.cash_collected";

    private static final Set<KpiFilter> BRANCH = Set.of(KpiFilter.BRANCH);
    private static final Set<KpiFilter> BRANCH_CATEGORY = Set.of(KpiFilter.BRANCH, KpiFilter.CATEGORY);
    private static final Set<String> READ = Set.of(Permissions.SALES__REPORT_READ);

    private final SalesDb db;
    private final SalesReportFacts facts;

    SalesKpiSource(SalesDb db, SalesReportFacts facts) {
        this.db = db;
        this.facts = facts;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        return List.of(
                kpi(NET_SALES, "Net sales", "Posted invoices and till sales less returns, after discount and before tax.",
                        KpiMethod.SUM, KpiUnit.MONEY, BRANCH_CATEGORY, READ, "Sales by Salesperson",
                        "performance?r=sales-by-salesperson"),
                kpi(UNITS, "Units sold", "Quantities sold less returns, in each product's base unit: a carton of 12 counts"
                        + " as 12.", KpiMethod.SUM, KpiUnit.NUMBER, BRANCH_CATEGORY, READ, "Sales by Salesperson",
                        "performance?r=sales-by-salesperson"),
                kpi(PROFIT, "Gross profit", "Net sales less the cost of the goods issued.", KpiMethod.DIFFERENCE,
                        KpiUnit.MONEY, BRANCH_CATEGORY, Set.of(Permissions.SALES__REPORT_READ, Permissions.SALES__COST_READ),
                        "Gross Profit by Salesperson", "profitability?r=gp-salesperson"),
                new KpiDescriptor(ORDERS, "sales", "Confirmed orders", "Sales orders confirmed in the period and not"
                        + " cancelled.", KpiMethod.COUNT, KpiUnit.NUMBER, false, true, true, BRANCH, Set.of(), "week", READ,
                        "Commissions & Targets: number of orders", "/sales/commissions"),
                kpi(CUSTOMERS, "New customers", "Customers whose first invoice or till sale falls in the period. Customers"
                        + " taken over with an opening balance and the walk-in customer are not new.", KpiMethod.COUNT,
                        KpiUnit.NUMBER, BRANCH, READ, "Salesperson Customer Acquisition", "team?r=customer-acquisition"),
                kpi(CASH, "Cash collected", "Money received from customers by payment date, less refunds. Gift cards and"
                        + " store credit are left out, because that money came in earlier. A deposit counts when it pays an"
                        + " invoice.", KpiMethod.SUM, KpiUnit.MONEY, BRANCH, READ,
                        "Sales Collection Summary less Refund Report", "billing?r=collection-summary"));
    }

    private static KpiDescriptor kpi(String key, String name, String description, KpiMethod method, KpiUnit unit,
            Set<KpiFilter> filters, Set<String> permissions, String report, String reportKey) {
        return new KpiDescriptor(key, "sales", name, description, method, unit, false, true, true, filters, Set.of(),
                "week", permissions, report, "/sales/reports/" + reportKey);
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        db.forReports();
        List<KpiShare> shares = switch (q.key()) {
            case NET_SALES -> sold(q, "sum(f.revenue)", "NULL");
            case UNITS -> sold(q, "sum(f.\"baseQty\")", "NULL");
            case PROFIT -> sold(q, "sum(f.revenue)", "sum(f.cost)");
            case ORDERS -> orders(q);
            case CUSTOMERS -> newCustomers(q);
            case CASH -> cash(q);
            default -> throw new IllegalArgumentException("Unknown sales KPI " + q.key());
        };
        // nothing sold is a real zero (CAL-6)
        return KpiShare.perOwner(q.owners(), shares, PROFIT.equals(q.key()));
    }

    /** LIF-11: the sales targets of the same measure, person or team, days, branch and category. */
    @Override
    public List<KpiTarget> targets(KpiTargetQuery q) {
        String metric = switch (q.key()) {
            case NET_SALES, UNITS -> "revenue";
            case PROFIT -> "gross_profit";
            case ORDERS -> "order_count";
            case CUSTOMERS -> "new_customers";
            case CASH -> "collection";
            default -> null;
        };
        boolean fits = switch (q.level()) {
            case "company" -> true;
            case "team" -> q.salesTeamId() != null;
            case "employee" -> q.userId() != null;
            default -> false; // sales targets know no departments
        };
        if (metric == null || !fits) {
            return List.of();
        }
        String amount = UNITS.equals(q.key()) ? "t.quantity" : "t.amount";
        return db.rows("SELECT t.id, " + amount + " AS amount FROM \"SalesTarget\" t WHERE t.\"organizationId\" = ? AND"
                        + " COALESCE(t.metric, 'revenue') = ? AND t.month = ? AND " + SalesTargetService.PERIOD_END + " = ? AND"
                        + " t.\"salespersonId\" IS NOT DISTINCT FROM ?::text AND t.\"teamId\" IS NOT DISTINCT FROM ?::text"
                        + " AND t.\"branchId\" IS NOT DISTINCT FROM ?::text AND t.\"productCategoryId\" IS NOT DISTINCT"
                        + " FROM ?::text AND " + amount + " > 0 ORDER BY t.\"createdAt\", t.id", org(), metric, q.from(), q.to(),
                        q.userId(), q.salesTeamId(), q.filter(KpiFilter.BRANCH), q.filter(KpiFilter.CATEGORY)).stream()
                .map(r -> new KpiTarget(KpiTarget.SALES_TARGET, str(r.get("id")), null, dec(r.get("amount")),
                        Permissions.SALES__REPORT_READ)).toList();
    }

    private List<KpiShare> shares(String sql, List<Object> params) {
        return db.rows(sql, params).stream().map(r -> new KpiShare(str(r.get("sp")), dec(r.get("part")), dec(r.get("whole"))))
                .toList();
    }

    /** The period of {@code q}, in its branch and product category. */
    private static Filter filter(KpiQuery q) {
        Filter f = Filter.of(q.from(), q.to());
        String branch = q.filter(KpiFilter.BRANCH);
        String category = q.filter(KpiFilter.CATEGORY);
        f = branch == null ? f : f.with(SalesReportKit.BRANCH, List.of(branch));
        return category == null ? f : f.with(SalesReportKit.CATEGORY, List.of(category));
    }

    /** Net sales, units and cost: the sales fact of the report centre. */
    private List<KpiShare> sold(KpiQuery q, String part, String whole) {
        String select = "SELECT f.\"salespersonId\" AS sp, " + part + " AS part, " + whole + " AS whole";
        Sql s = ((part + whole).contains("f.cost") ? facts.base(filter(q), select) : facts.plain(filter(q), select)).add(" GROUP BY 1");
        return shares(s.toString(), s.params);
    }

    private List<KpiShare> orders(KpiQuery q) {
        Sql s = new Sql("SELECT \"ownerId\" AS sp, count(*) AS part, NULL AS whole FROM \"SalesOrder\" WHERE"
                + " \"organizationId\" = ? AND " + SalesTargetService.CONFIRMED, org(), q.from(), until(q));
        s.eq("\"branchId\"", q.filter(KpiFilter.BRANCH)).add(" GROUP BY 1");
        return shares(s.toString(), s.params);
    }

    private static LocalDate until(KpiQuery q) {
        return q.to().plusDays(1);
    }

    /**
     * Each customer once, for whoever made their first sale. An office invoice carries a day and no time, so on the same
     * day the sale that was entered first is the first one.
     */
    private List<KpiShare> newCustomers(KpiQuery q) {
        Sql s = SalesReportFacts.newCustomers(filter(q), "SELECT f.sp, count(*) AS part, NULL AS whole").add(" GROUP BY 1");
        return shares(s.toString(), s.params);
    }

    /** Receipts less refunds, see {@link SalesBillingReports#cashCollected}. */
    private List<KpiShare> cash(KpiQuery q) {
        Sql s = new Sql("SELECT x.\"salespersonId\" AS sp, sum(x.amount) AS part, NULL AS whole FROM ").add(SalesBillingReports
                .cashCollected(q.from(), q.to())).add(" x WHERE 1 = 1").eq("x.\"branchId\"", q.filter(KpiFilter.BRANCH))
                .add(" GROUP BY 1");
        return shares(s.toString(), s.params);
    }
}
