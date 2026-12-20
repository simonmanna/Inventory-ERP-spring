package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiTarget;
import com.inventoryerp.performance.spi.KpiTargetQuery;
import com.inventoryerp.performance.spi.KpiUnit;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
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

    /** What one salesperson did; a null salesperson holds what belongs to nobody (SRC-5). */
    private record Share(String salesperson, BigDecimal part, BigDecimal whole) {}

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
        List<Share> shares = switch (q.key()) {
            case NET_SALES -> sold(q, "sum(f.revenue)", "NULL");
            case UNITS -> sold(q, "sum(f.\"baseQty\")", "NULL");
            case PROFIT -> sold(q, "sum(f.revenue)", "sum(f.cost)");
            case ORDERS -> orders(q);
            case CUSTOMERS -> newCustomers(q);
            case CASH -> cash(q);
            default -> throw new IllegalArgumentException("Unknown sales KPI " + q.key());
        };
        boolean two = PROFIT.equals(q.key());
        Map<String, KpiParts> out = new LinkedHashMap<>();
        for (KpiOwner o : q.owners()) {
            BigDecimal part = BigDecimal.ZERO;
            BigDecimal whole = BigDecimal.ZERO;
            // a salesperson without a login is stored by their employee id
            Set<String> own = new HashSet<>(o.userIds());
            own.addAll(o.employeeIds());
            for (Share s : shares) {
                if (o.wholeCompany() || own.contains(s.salesperson())) {
                    part = part.add(s.part());
                    whole = whole.add(s.whole());
                }
            }
            out.put(o.key(), KpiParts.of(part, two ? whole : null)); // nothing sold is a real zero (CAL-6)
        }
        return out;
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

    private List<Share> shares(String sql, List<Object> params) {
        return db.rows(sql, params).stream().map(r -> new Share(str(r.get("sp")), dec(r.get("part")), dec(r.get("whole"))))
                .toList();
    }

    /** Net sales, units and cost: the sales fact of the report centre. */
    private List<Share> sold(KpiQuery q, String part, String whole) {
        String branch = q.filter(KpiFilter.BRANCH);
        Sql s = facts.base(new Filter(q.from(), q.to(), branch == null ? List.of() : List.of(branch), null, null, null,
                q.filter(KpiFilter.CATEGORY), null, null, null, null, null, null, null, null, null, null, q.to()),
                "SELECT f.\"salespersonId\" AS sp, " + part + " AS part, " + whole + " AS whole");
        s.add(" GROUP BY 1");
        return shares(s.toString(), s.params);
    }

    private List<Share> orders(KpiQuery q) {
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
    private List<Share> newCustomers(KpiQuery q) {
        Sql s = new Sql("""
                WITH sale AS (
                    SELECT d."partnerId", d."issueDate" AS at, d."createdAt" AS made, d.id, d."branchId",
                           COALESCE(d."salespersonId", so."ownerId", p."salespersonId") AS sp
                      FROM "Document" d
                      JOIN "Partner" p ON p.id = d."partnerId"
                      LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
                     WHERE d."organizationId" = ? AND d."documentType" = 'sales_invoice' AND d.status IN ('posted', 'paid')
                    UNION ALL
                    SELECT v."partnerId", v."issueDate", v."createdAt", v.id, v."branchId",
                           COALESCE((SELECT u.id FROM "User" u WHERE u.id = v."waiterId"), p."salespersonId")
                      FROM "Invoice" v JOIN "Partner" p ON p.id = v."partnerId"
                     WHERE v."organizationId" = ? AND v.status::text IN ('posted', 'paid', 'refunded')),
                first AS (SELECT DISTINCT ON ("partnerId") * FROM sale
                           ORDER BY "partnerId", company_day(at), made, id)
                SELECT f.sp, count(*) AS part, NULL AS whole
                  FROM first f JOIN "Partner" p ON p.id = f."partnerId"
                 WHERE company_between(f.at, ?, ?) AND p.code IS DISTINCT FROM ?
                   AND NOT EXISTS (SELECT 1 FROM "Document" o WHERE o."partnerId" = f."partnerId"
                                      AND o."organizationId" = p."organizationId" AND o."sourceKind" = 'opening_balance'
                                      AND o.status <> 'cancelled')""",
                org(), org(), q.from(), until(q), SalesOrderService.WALK_IN_CODE);
        s.eq("f.\"branchId\"", q.filter(KpiFilter.BRANCH)).add(" GROUP BY 1");
        return shares(s.toString(), s.params);
    }

    /**
     * Receipts less refunds. What a receipt paid counts for the salesperson of that invoice, what it has not paid yet for
     * the customer's salesperson. A refund counts against the invoice or credit note it belongs to.
     */
    private List<Share> cash(KpiQuery q) {
        String branch = q.filter(KpiFilter.BRANCH);
        Sql s = new Sql("""
                WITH pay AS (
                    SELECT pm.id, p."salespersonId" AS sp, pm.direction = 'inbound' AS received,
                           CASE WHEN pm.direction = 'inbound' THEN 1 ELSE -1 END
                                * round(pm.amount * pm."exchangeRate", 6) AS amount,
                           CASE WHEN pm.amount > 0 THEN LEAST(pm."allocatedAmount" / pm.amount, 1) ELSE 0 END AS applied
                      FROM "Payment" pm
                      JOIN "Partner" p ON p.id = pm."partnerId"
                     WHERE pm."organizationId" = ? AND pm."voidedAt" IS NULL AND pm.status NOT IN ('draft', 'cancelled')
                       AND pm."paymentMethod" NOT IN ('gift_card', 'store_credit')
                       AND company_between(pm."paymentDate", ?, ?)""", org(), q.from(), until(q));
        s.eq(SalesBillingReports.PAYMENT_BRANCH, branch).add("""
                       AND (pm.direction = 'inbound' AND (p."isCustomer" OR EXISTS (
                                SELECT 1 FROM "PaymentAllocation" a WHERE a."paymentId" = pm.id))
                            OR %s)),
                paid AS (
                    SELECT pay.id, a."documentId", a."invoiceId", a.amount
                      FROM pay JOIN "PaymentAllocation" a ON a."paymentId" = pay.id WHERE pay.received
                    UNION ALL
                    SELECT pay.id, NULL, r."invoiceId", (e ->> 'amount')::numeric
                      FROM "PosRefund" r CROSS JOIN LATERAL jsonb_array_elements(r.payments::jsonb) e
                      JOIN pay ON pay.id = e ->> 'paymentId' WHERE r."organizationId" = ?
                    UNION ALL
                    SELECT pay.id, c."creditNoteId", NULL, c.amount
                      FROM "CreditNoteRefund" c JOIN pay ON pay.id = c."paymentId" WHERE c."organizationId" = ?),
                part AS (
                    SELECT pay.id, pay.amount * CASE WHEN pay.received THEN pay.applied ELSE 1 END
                                * paid.amount / sum(paid.amount) OVER (PARTITION BY paid.id) AS amount,
                           COALESCE(d."salespersonId", so."ownerId", rso."ownerId", u.id, pay.sp) AS sp
                      FROM paid
                      JOIN pay ON pay.id = paid.id
                      LEFT JOIN "Document" d ON d.id = paid."documentId"
                      LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
                      LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
                      LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
                      LEFT JOIN "Invoice" v ON v.id = paid."invoiceId"
                      LEFT JOIN "User" u ON u.id = v."waiterId"
                     WHERE paid.amount > 0)
                SELECT x.sp, sum(x.amount) AS part, NULL AS whole
                  FROM (SELECT sp, amount FROM part
                        UNION ALL
                        SELECT pay.sp, pay.amount - COALESCE((SELECT sum(part.amount) FROM part WHERE part.id = pay.id), 0)
                          FROM pay) x
                 GROUP BY 1""".formatted(SalesBillingReports.CUSTOMER_REFUND), org(), org());
        return shares(s.toString(), s.params);
    }
}
