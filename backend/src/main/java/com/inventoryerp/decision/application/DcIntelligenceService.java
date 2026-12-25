package com.inventoryerp.decision.application;

import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.accounting.application.InventoryValuationService;
import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.inventory.application.AbcClassifier;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.procurement.application.PurchaseRequestsService;
import com.inventoryerp.reporting.application.OpenItems;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.sales.application.SalesReportFacts;
import com.inventoryerp.sales.application.SalesReportFacts.CustomerDay;
import com.inventoryerp.sales.application.SalesReportFacts.ProductMonth;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * DC-4 demand and customer intelligence (ADR-S107, DC-DEM-1..6, DC-CUS-1..7): a scoring job computes
 * {@link DemandEngine} per product and {@link CustomerScoring} per customer from the inventory, sales, receivables,
 * payments and credit of the company, then the DC-5 insights and health scorecard ({@link DcInsightService}); the
 * screens read the latest job. A reorder suggestion becomes a DRAFT purchase
 * request only through procurement's own {@code PurchaseRequestsService.create} (DC-DEM-6).
 */
@Service
public class DcIntelligenceService {

    public static final String KIND = "scores";

    public record DemandRow(String productId, String productName, BigDecimal onHand, BigDecimal reserved,
            BigDecimal stockValue, BigDecimal unitsWindow, BigDecimal dailyVelocity, BigDecimal coverDays,
            LocalDate stockOutDate, int leadTimeDays, BigDecimal reorderPoint, BigDecimal suggestedQty, boolean hasRule,
            String lastSaleMonth, String abcClass, String status, Map<String, Object> evidence) {}

    public record CustomerRow(String partnerId, String partnerName, int paidInvoices, BigDecimal avgDaysLate,
            Integer riskScore, String riskBand, BigDecimal creditLimit, BigDecimal exposure,
            BigDecimal projectedExposure30, boolean breach30, BigDecimal revenue12m, BigDecimal grossProfit12m,
            int purchases12m, LocalDate lastPurchase, String churnBand, BigDecimal value12m, String segment,
            Map<String, Object> factors, Map<String, Object> evidence) {}

    public record Demand(DcJobs.Job lastJob, LocalDate asOf, Map<String, Integer> counts, List<DemandRow> items) {}

    public record Customers(DcJobs.Job lastJob, LocalDate asOf, Map<String, Integer> bands,
            Map<String, Integer> segments, List<CustomerRow> customers) {}

    /** One line of a draft requisition. */
    public record RequisitionLine(String productId, BigDecimal quantity) {}

    private final DcDb db;
    private final DcJobs jobs;
    private final LedgerFacts facts;
    private final SalesReportFacts sales;
    private final InventoryValuationService valuation;
    private final CreditService credit;
    private final PurchaseRequestsService requests;
    private final DcAudit audit;
    private final DcInsightService insights;
    private final DcActionService actions;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;

    DcIntelligenceService(DcDb db, DcJobs jobs, LedgerFacts facts, SalesReportFacts sales,
            InventoryValuationService valuation, CreditService credit, PurchaseRequestsService requests, DcAudit audit,
            DcInsightService insights, DcActionService actions, PlatformTransactionManager tm) {
        this.insights = insights;
        this.actions = actions;
        this.db = db;
        this.jobs = jobs;
        this.facts = facts;
        this.sales = sales;
        this.valuation = valuation;
        this.credit = credit;
        this.requests = requests;
        this.audit = audit;
        this.tx = new TransactionTemplate(tm);
        this.readTx = new TransactionTemplate(tm);
        this.readTx.setReadOnly(true);
    }

    /** DC-JOB-1: queues a scoring job; one at a time per company. */
    @Transactional
    public DcJobs.Job request() {
        if (jobs.active(KIND)) {
            throw ApiException.conflict("A scoring run is already queued or running");
        }
        String id = jobs.enqueue(KIND, Map.of());
        audit.record("DcJob", id, "request_scores", Map.of());
        return jobs.get(id);
    }

    /** Runs a claimed scoring job: computes first, then writes in one transaction held by the lease token. */
    public Map<String, Object> execute(DcJobs.Claimed job) {
        LocalDate asOf = facts.context(BusinessZone.today(), BusinessZone.today(), List.of()).today();
        List<DemandRow> demand = readTx.execute(s -> demand(asOf));
        List<CustomerRow> customers = readTx.execute(s -> customers(asOf));
        DcInsightService.Computed found = readTx.execute(s -> insights.compute(asOf, demand, customers));
        return tx.execute(status -> {
            jobs.lock(job.id(), job.token());
            for (DemandRow d : demand) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("jobId", job.id());
                row.put("asOf", asOf);
                row.put("productId", d.productId());
                row.put("productName", d.productName());
                row.put("onHand", d.onHand());
                row.put("reserved", d.reserved());
                row.put("stockValue", d.stockValue());
                row.put("unitsWindow", d.unitsWindow());
                row.put("dailyVelocity", d.dailyVelocity());
                row.put("coverDays", d.coverDays());
                row.put("stockOutDate", d.stockOutDate());
                row.put("leadTimeDays", d.leadTimeDays());
                row.put("reorderPoint", d.reorderPoint());
                row.put("suggestedQty", d.suggestedQty());
                row.put("hasRule", d.hasRule());
                row.put("lastSaleMonth", d.lastSaleMonth());
                row.put("abcClass", d.abcClass());
                row.put("status", d.status());
                row.put("evidence", DcDb.jsonb(DcHash.canonical(d.evidence())));
                row.put("formulaVersion", DemandEngine.VERSION);
                db.insert("DcItemDemand", row);
            }
            for (CustomerRow c : customers) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("jobId", job.id());
                row.put("asOf", asOf);
                row.put("partnerId", c.partnerId());
                row.put("partnerName", c.partnerName());
                row.put("paidInvoices", c.paidInvoices());
                row.put("avgDaysLate", c.avgDaysLate());
                row.put("riskScore", c.riskScore());
                row.put("riskBand", c.riskBand());
                row.put("creditLimit", c.creditLimit());
                row.put("exposure", c.exposure());
                row.put("projectedExposure30", c.projectedExposure30());
                row.put("breach30", c.breach30());
                row.put("revenue12m", c.revenue12m());
                row.put("grossProfit12m", c.grossProfit12m());
                row.put("purchases12m", c.purchases12m());
                row.put("lastPurchase", c.lastPurchase());
                row.put("churnBand", c.churnBand());
                row.put("value12m", c.value12m());
                row.put("segment", c.segment());
                row.put("factors", DcDb.jsonb(DcHash.canonical(c.factors())));
                row.put("evidence", DcDb.jsonb(DcHash.canonical(c.evidence())));
                row.put("formulaVersion", CustomerScoring.VERSION);
                db.insert("DcCustomerScore", row);
            }
            insights.write(job.id(), asOf, found);
            actions.refresh(job.id(), found, insights.weights());
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("asOf", asOf.toString());
            result.put("products", demand.size());
            result.put("customers", customers.size());
            result.put("insights", found.insights().size());
            jobs.finish(job.id(), job.token(), result);
            return result;
        });
    }

    // ------------------------------------------------------------------------------------------------ demand

    List<DemandRow> demand(LocalDate asOf) {
        String org = DcDb.org();
        Map<String, String> names = new HashMap<>();
        for (Map<String, Object> p : db.rows("SELECT id, name FROM \"Product\" WHERE \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL AND \"productType\"::text IN ('stockable', 'consumable')", org)) {
            names.put((String) p.get("id"), DcDb.str(p.get("name")));
        }
        Map<String, BigDecimal> onHand = sums("SELECT si.\"productId\" AS k, sum(si.quantity) AS v FROM \"StockItem\" si"
                + " JOIN \"InventoryLocation\" l ON l.id = si.\"locationId\" WHERE si.\"organizationId\" = ? AND"
                + " l.type::text <> 'virtual' AND l.\"deletedAt\" IS NULL GROUP BY 1", org);
        Map<String, BigDecimal> reserved = sums("SELECT \"productId\" AS k, sum(quantity) AS v FROM \"StockReservation\""
                + " WHERE \"organizationId\" = ? AND status::text = 'active' GROUP BY 1", org);
        Map<String, Map<String, Object>> rules = new HashMap<>();
        for (Map<String, Object> r : db.rows("""
                SELECT "productId" AS k, sum("minQty") AS mn, bool_or("maxQty" IS NULL) AS nomax, sum("maxQty") AS mx,
                       bool_or("reorderQty" IS NULL) AS noqty, sum("reorderQty") AS rq, max("leadTimeDays") AS lead,
                       count(*) AS n, min("locationId") AS loc, min("supplierId") AS sup,
                       count(DISTINCT "locationId") AS locs, count(DISTINCT "supplierId") AS sups
                  FROM "InventoryReplenishmentRule"
                 WHERE "organizationId" = ? AND "isActive" AND "deletedAt" IS NULL
                 GROUP BY 1""", org)) {
            rules.put((String) r.get("k"), r);
        }
        Map<String, BigDecimal> window = units(sales.productMonths(asOf.minusDays(DemandEngine.WINDOW_DAYS - 1L), asOf,
                List.of(), null), null);
        Map<String, String> lastSale = new HashMap<>();
        Map<String, BigDecimal> dead = units(sales.productMonths(asOf.minusDays(DemandEngine.DEAD_DAYS - 1L), asOf,
                List.of(), null), lastSale);

        Set<String> ids = new TreeSet<>();
        onHand.forEach((k, v) -> {
            if (v.signum() != 0) {
                ids.add(k);
            }
        });
        dead.forEach((k, v) -> {
            if (v.signum() != 0) {
                ids.add(k);
            }
        });
        ids.addAll(rules.keySet());
        ids.retainAll(names.keySet());
        Map<String, BigDecimal[]> values = ids.isEmpty() ? Map.of() : valuation.qtyAndValueByProduct(ids, null);

        List<AbcClassifier.Item> abcItems = new ArrayList<>();
        for (String id : ids) {
            BigDecimal[] qv = values.get(id);
            abcItems.add(new AbcClassifier.Item(id, qv == null ? BigDecimal.ZERO : qv[1].max(BigDecimal.ZERO)));
        }
        Map<String, Character> abc = new HashMap<>();
        for (AbcClassifier.Classified c : AbcClassifier.classify(abcItems, new BigDecimal("80"), new BigDecimal("95"))) {
            abc.put(c.id(), c.abcClass());
        }

        List<DemandRow> out = new ArrayList<>();
        for (String id : ids) {
            Map<String, Object> r = rules.get(id);
            BigDecimal min = r == null ? null : DcDb.dec(r.get("mn"));
            BigDecimal max = r == null || Boolean.TRUE.equals(r.get("nomax")) ? null : DcDb.dec(r.get("mx"));
            BigDecimal rq = r == null || Boolean.TRUE.equals(r.get("noqty")) ? null : DcDb.dec(r.get("rq"));
            Integer lead = r == null ? null : ((Number) r.get("lead")).intValue();
            DemandEngine.Result d = DemandEngine.run(new DemandEngine.Input(id, onHand.getOrDefault(id,
                    BigDecimal.ZERO), reserved.getOrDefault(id, BigDecimal.ZERO), window.getOrDefault(id,
                    BigDecimal.ZERO), dead.getOrDefault(id, BigDecimal.ZERO), min, max, rq, lead, asOf));
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("windowDays", DemandEngine.WINDOW_DAYS);
            ev.put("units180", dead.getOrDefault(id, BigDecimal.ZERO));
            ev.put("available", d.available());
            if (r != null) {
                ev.put("rules", ((Number) r.get("n")).intValue());
                ev.put("ruleMin", min);
                ev.put("ruleMax", max);
                ev.put("ruleReorderQty", rq);
                if (((Number) r.get("locs")).intValue() == 1) {
                    ev.put("locationId", r.get("loc"));
                }
                if (((Number) r.get("sups")).intValue() == 1) {
                    ev.put("supplierId", r.get("sup"));
                }
            }
            BigDecimal[] qv = values.get(id);
            Character cls = abc.get(id);
            out.add(new DemandRow(id, names.get(id), onHand.getOrDefault(id, BigDecimal.ZERO), reserved.getOrDefault(id,
                    BigDecimal.ZERO), qv == null ? null : qv[1].setScale(2, RoundingMode.HALF_UP), window.getOrDefault(
                    id, BigDecimal.ZERO), d.dailyVelocity(), d.coverDays(), d.stockOutDate(), d.leadTimeDays(),
                    d.reorderPoint(), d.suggestedQty(), d.hasRule(), lastSale.get(id), cls == null ? null
                    : String.valueOf(cls), d.status(), ev));
        }
        return out;
    }

    /** Units sold less returned per product; fills the last month with a sale when {@code last} is given. */
    private static Map<String, BigDecimal> units(List<ProductMonth> rows, Map<String, String> last) {
        Map<String, BigDecimal> out = new HashMap<>();
        for (ProductMonth m : rows) {
            out.merge(m.productId(), m.soldQty().subtract(m.returnQty()), BigDecimal::add);
            if (last != null && m.soldQty().signum() > 0) {
                last.merge(m.productId(), m.month(), (a, b) -> a.compareTo(b) >= 0 ? a : b);
            }
        }
        return out;
    }

    private Map<String, BigDecimal> sums(String sql, Object... params) {
        Map<String, BigDecimal> out = new HashMap<>();
        for (Map<String, Object> r : db.rows(sql, params)) {
            out.put((String) r.get("k"), DcDb.dec(r.get("v")));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------ customers

    @SuppressWarnings("unchecked")
    List<CustomerRow> customers(LocalDate asOf) {
        String org = DcDb.org();
        List<CustomerDay> days = sales.customerDays(asOf.minusDays(729), asOf, List.of());
        ReportContext ctx = facts.context(asOf, asOf, List.of());
        List<OpenItems.Item> open = facts.openItems(ctx, "AR", asOf);
        Map<String, List<CustomerScoring.Paid>> paid = paid(org, asOf);

        Set<String> ids = new HashSet<>();
        LocalDate year = asOf.minusDays(364);
        days.forEach(d -> ids.add(d.partnerId()));
        open.forEach(o -> {
            if (o.partnerId() != null) {
                ids.add(o.partnerId());
            }
        });
        Map<String, String> names = new HashMap<>();
        for (Map<String, Object> p : db.rows("SELECT id, name FROM \"Partner\" WHERE \"organizationId\" = ? AND"
                + " \"isCustomer\" AND \"deletedAt\" IS NULL", org)) {
            names.put((String) p.get("id"), DcDb.str(p.get("name")));
        }
        ids.retainAll(names.keySet());

        YearMonth thisMonth = YearMonth.from(asOf);
        LocalDate s3 = thisMonth.minusMonths(3).atDay(1);
        LocalDate e3 = thisMonth.atDay(1).minusDays(1);
        Map<String, List<CustomerDay>> byCustomer = new HashMap<>();
        days.forEach(d -> byCustomer.computeIfAbsent(d.partnerId(), k -> new ArrayList<>()).add(d));
        Map<String, List<OpenItems.Item>> openBy = new HashMap<>();
        open.forEach(o -> openBy.computeIfAbsent(o.partnerId(), k -> new ArrayList<>()).add(o));

        List<String> sorted = ids.stream().sorted().toList();
        List<CustomerScoring.Input> inputs = new ArrayList<>();
        Map<String, Map<String, Object>> exposures = new HashMap<>();
        for (String id : sorted) {
            List<CustomerDay> cd = byCustomer.getOrDefault(id, List.of());
            BigDecimal rev12 = BigDecimal.ZERO;
            BigDecimal gp12 = BigDecimal.ZERO;
            BigDecimal sales3 = BigDecimal.ZERO;
            int purchases12 = 0;
            List<LocalDate> purchaseDays = new ArrayList<>();
            for (CustomerDay d : cd) {
                if (d.documents() > 0 && d.revenue().signum() > 0) {
                    purchaseDays.add(d.date());
                }
                if (!d.date().isBefore(year)) {
                    rev12 = rev12.add(d.revenue());
                    gp12 = gp12.add(d.revenue().subtract(d.cost()));
                    if (d.documents() > 0 && d.revenue().signum() > 0) {
                        purchases12++;
                    }
                }
                if (!d.date().isBefore(s3) && !d.date().isAfter(e3)) {
                    sales3 = sales3.add(d.revenue());
                }
            }
            List<CustomerScoring.Open> op = new ArrayList<>();
            for (OpenItems.Item o : openBy.getOrDefault(id, List.of())) {
                // a balance from other books without a due date is open but never overdue (ADR-S108)
                op.add(new CustomerScoring.Open(o.id(), o.kind(), o.number(), o.dueDate(), o.baseResidual() == null
                        ? BigDecimal.ZERO : o.baseResidual()));
            }
            Map<String, Object> ex = null;
            try {
                ex = credit.exposure(id);
            } catch (ApiException notFound) {
                // a partner the credit module does not know: no exposure
            }
            exposures.put(id, ex);
            BigDecimal limit = ex == null ? null : dec(ex.get("effectiveLimit"));
            BigDecimal exposure = ex == null ? null : dec(ex.get("exposure"));
            inputs.add(new CustomerScoring.Input(id, asOf, paid.getOrDefault(id, List.of()), op, limit, exposure,
                    sales3, purchaseDays, rev12.setScale(2, RoundingMode.HALF_UP), gp12.setScale(2,
                    RoundingMode.HALF_UP), purchases12));
        }

        List<CustomerScoring.Input> active = inputs.stream().filter(i -> i.revenue12m().signum() > 0
                && i.purchases12m() > 0).toList();
        long[] rec = new long[active.size()];
        int[] fr = new int[active.size()];
        BigDecimal[] mo = new BigDecimal[active.size()];
        for (int i = 0; i < active.size(); i++) {
            CustomerScoring.Input a = active.get(i);
            LocalDate last = a.purchaseDays().stream().max(Comparator.naturalOrder()).orElse(asOf);
            rec[i] = java.time.temporal.ChronoUnit.DAYS.between(last, asOf);
            fr[i] = a.purchases12m();
            mo[i] = a.revenue12m();
        }

        List<CustomerRow> out = new ArrayList<>();
        for (CustomerScoring.Input in : inputs) {
            CustomerScoring.Risk risk = CustomerScoring.risk(in);
            CustomerScoring.Credit cr = CustomerScoring.credit(in);
            CustomerScoring.Churn churn = CustomerScoring.churn(in);
            LocalDate last = in.purchaseDays().stream().max(Comparator.naturalOrder()).orElse(null);
            String segment = "inactive";
            Map<String, Object> f = new LinkedHashMap<>(risk.factors());
            if (in.revenue12m().signum() > 0 && in.purchases12m() > 0) {
                int[] s = CustomerScoring.rfm(java.time.temporal.ChronoUnit.DAYS.between(last, asOf),
                        in.purchases12m(), in.revenue12m(), rec, fr, mo);
                segment = CustomerScoring.segment(s[0], s[1], s[2]);
                f.put("rfm", List.of(s[0], s[1], s[2]));
            }
            f.put("recencyDays", churn.recencyDays());
            f.put("medianIntervalDays", churn.medianIntervalDays());
            f.put("churnRatio", churn.ratio());
            f.put("sales3m", in.sales3m());
            Map<String, Object> ex = exposures.get(in.partnerId());
            if (ex != null) {
                f.put("limitSource", ex.get("limitSource"));
                f.put("creditHold", ex.get("creditHold"));
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("late", in.paid().stream().filter(p -> p.daysLate() > 0)
                    .sorted(Comparator.comparingLong(CustomerScoring.Paid::daysLate).reversed()
                            .thenComparing(CustomerScoring.Paid::id)).limit(5).map(p -> doc(p.id(), p.kind(),
                            p.number(), p.due(), p.paid(), p.amount(), p.daysLate())).toList());
            ev.put("overdue", in.open().stream().filter(o -> CustomerScoring.overdue(o, asOf))
                    .sorted(Comparator.comparing(CustomerScoring.Open::due).thenComparing(CustomerScoring.Open::id))
                    .limit(5).map(o -> doc(o.id(), o.kind(), o.number(), o.due(), null, o.residual(),
                            java.time.temporal.ChronoUnit.DAYS.between(o.due(), asOf))).toList());
            out.add(new CustomerRow(in.partnerId(), names.get(in.partnerId()), in.paid().size(), risk.avgDaysLate(),
                    risk.score(), risk.band(), in.creditLimit(), in.exposure(), cr.projected30(), cr.breach30(),
                    in.revenue12m(), in.grossProfit12m(), in.purchases12m(), last, churn.band(), churn.value12m(),
                    segment, f, ev));
        }
        return out;
    }

    private static Map<String, Object> doc(String id, String kind, String number, LocalDate due, LocalDate paid,
            BigDecimal amount, long days) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("kind", kind);
        m.put("number", number);
        m.put("due", due == null ? null : due.toString());
        m.put("paid", paid == null ? null : paid.toString());
        m.put("amount", amount);
        m.put("days", days);
        return m;
    }

    /**
     * DC-CUS-1: sales invoices (documents and POS invoices) paid in full and due in the last 365 days; the day paid
     * is the latest valid payment allocated to it or the latest deposit applied to it.
     */
    private Map<String, List<CustomerScoring.Paid>> paid(String org, LocalDate asOf) {
        Map<String, List<CustomerScoring.Paid>> out = new HashMap<>();
        java.sql.Date to = java.sql.Date.valueOf(asOf);
        java.sql.Date from = java.sql.Date.valueOf(asOf.minusDays(364));
        for (Map<String, Object> r : db.rows("""
                SELECT d.id, 'document' AS kind, d."documentNumber" AS number, d."partnerId" AS p,
                       COALESCE(d."dueDate", d."issueDate")::date AS due, d."totalAmount" AS amount,
                       GREATEST((SELECT max(py."paymentDate")::date FROM "PaymentAllocation" a
                                  JOIN "Payment" py ON py.id = a."paymentId"
                                 WHERE a."documentId" = d.id AND py."voidedAt" IS NULL
                                   AND py.status::text <> 'cancelled'),
                                (SELECT max(x."createdAt")::date FROM "DepositApplication" x
                                 WHERE x."documentId" = d.id AND x."reversedAt" IS NULL)) AS paid
                  FROM "Document" d
                 WHERE d."organizationId" = ? AND d."documentType"::text = 'sales_invoice'
                   AND d."paymentStatus"::text IN ('paid', 'overpaid') AND d.status::text <> 'cancelled'
                   AND COALESCE(d."dueDate", d."issueDate")::date BETWEEN ? AND ? AND\s""" + OpeningDocument.not("d")
                + """
                UNION ALL
                SELECT i.id, 'invoice', i."invoiceNumber", i."partnerId", COALESCE(i."dueDate", i."issueDate")::date,
                       i."totalAmount",
                       (SELECT max(py."paymentDate")::date FROM "PaymentAllocation" a
                          JOIN "Payment" py ON py.id = a."paymentId"
                         WHERE a."invoiceId" = i.id AND py."voidedAt" IS NULL AND py.status::text <> 'cancelled')
                  FROM "Invoice" i
                 WHERE i."organizationId" = ? AND i."paymentStatus"::text IN ('paid', 'overpaid')
                   AND i.status::text NOT IN ('cancelled', 'draft')
                   AND COALESCE(i."dueDate", i."issueDate")::date BETWEEN ? AND ?""", org, from, to, org, from, to)) {
            Object pd = r.get("paid");
            if (pd == null) {
                continue;
            }
            LocalDate paidDay = pd instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(pd.toString());
            Object du = r.get("due");
            LocalDate due = du instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(du.toString());
            out.computeIfAbsent((String) r.get("p"), k -> new ArrayList<>()).add(new CustomerScoring.Paid(
                    (String) r.get("id"), (String) r.get("kind"), DcDb.str(r.get("number")), due, paidDay,
                    DcDb.dec(r.get("amount"))));
        }
        return out;
    }

    private static BigDecimal dec(Object v) {
        return v == null ? null : v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    }

    // ------------------------------------------------------------------------------------------------ reads

    /** DC-DEM: the latest scoring job's demand rows, optionally one status. */
    @Transactional(readOnly = true)
    public Demand demandView(String status) {
        DcJobs.Job job = jobs.latestDone(KIND);
        DcJobs.Job last = jobs.latest(KIND);
        if (job == null) {
            return new Demand(last, null, Map.of(), List.of());
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT status, count(*) AS n FROM \"DcItemDemand\" WHERE \"jobId\" = ?"
                + " AND \"organizationId\" = ? GROUP BY 1 ORDER BY 1", job.id(), DcDb.org())) {
            counts.put((String) r.get("status"), ((Number) r.get("n")).intValue());
        }
        List<DemandRow> rows = new ArrayList<>();
        LocalDate asOf = null;
        for (Map<String, Object> r : db.rows("SELECT *, evidence::text AS ev FROM \"DcItemDemand\" WHERE \"jobId\" = ?"
                + " AND \"organizationId\" = ? AND (?::text IS NULL OR status = ?) ORDER BY CASE status WHEN"
                + " 'stockout_risk' THEN 0 WHEN 'reorder' THEN 1 WHEN 'dead' THEN 2 WHEN 'overstock' THEN 3 WHEN"
                + " 'slow' THEN 4 ELSE 5 END, \"stockOutDate\" NULLS LAST, \"stockValue\" DESC NULLS LAST,"
                + " \"productName\", \"productId\" LIMIT 1000", job.id(), DcDb.org(), status, status)) {
            asOf = date(r.get("asOf"));
            rows.add(new DemandRow((String) r.get("productId"), DcDb.str(r.get("productName")), DcDb.dec(r.get(
                    "onHand")), DcDb.dec(r.get("reserved")), DcDb.dec(r.get("stockValue")), DcDb.dec(r.get(
                    "unitsWindow")), DcDb.dec(r.get("dailyVelocity")), DcDb.dec(r.get("coverDays")), date(r.get(
                    "stockOutDate")), ((Number) r.get("leadTimeDays")).intValue(), DcDb.dec(r.get("reorderPoint")),
                    DcDb.dec(r.get("suggestedQty")), Boolean.TRUE.equals(r.get("hasRule")), DcDb.str(r.get(
                    "lastSaleMonth")), DcDb.str(r.get("abcClass")), (String) r.get("status"), json(r.get("ev"))));
        }
        return new Demand(last, asOf, counts, rows);
    }

    /** DC-CUS: the latest scoring job's customer rows, optionally one risk band or segment. */
    @Transactional(readOnly = true)
    public Customers customersView(String band, String segment) {
        DcJobs.Job job = jobs.latestDone(KIND);
        DcJobs.Job last = jobs.latest(KIND);
        if (job == null) {
            return new Customers(last, null, Map.of(), Map.of(), List.of());
        }
        Map<String, Integer> bands = new LinkedHashMap<>();
        Map<String, Integer> segments = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT \"riskBand\" AS b, segment AS s, count(*) AS n FROM"
                + " \"DcCustomerScore\" WHERE \"jobId\" = ? AND \"organizationId\" = ? GROUP BY 1, 2", job.id(),
                DcDb.org())) {
            int n = ((Number) r.get("n")).intValue();
            bands.merge((String) r.get("b"), n, Integer::sum);
            segments.merge((String) r.get("s"), n, Integer::sum);
        }
        List<CustomerRow> rows = new ArrayList<>();
        LocalDate asOf = null;
        for (Map<String, Object> r : db.rows("SELECT * , factors::text AS f, evidence::text AS ev FROM"
                + " \"DcCustomerScore\" WHERE \"jobId\" = ? AND \"organizationId\" = ? AND (?::text IS NULL OR"
                + " \"riskBand\" = ?) AND (?::text IS NULL OR segment = ?) ORDER BY \"riskScore\" DESC NULLS LAST,"
                + " \"revenue12m\" DESC, \"partnerName\", \"partnerId\" LIMIT 1000", job.id(), DcDb.org(), band, band,
                segment, segment)) {
            asOf = date(r.get("asOf"));
            rows.add(customer(r));
        }
        return new Customers(last, asOf, bands, segments, rows);
    }

    /** One customer's latest scores with their factors and documents. */
    @Transactional(readOnly = true)
    public CustomerRow customer(String partnerId) {
        DcJobs.Job job = jobs.latestDone(KIND);
        Map<String, Object> r = job == null ? null : db.row("SELECT *, factors::text AS f, evidence::text AS ev FROM"
                + " \"DcCustomerScore\" WHERE \"jobId\" = ? AND \"organizationId\" = ? AND \"partnerId\" = ?", job.id(),
                DcDb.org(), partnerId);
        if (r == null) {
            throw ApiException.notFound("Customer score not found");
        }
        return customer(r);
    }

    private static CustomerRow customer(Map<String, Object> r) {
        return new CustomerRow((String) r.get("partnerId"), DcDb.str(r.get("partnerName")), ((Number) r.get(
                "paidInvoices")).intValue(), DcDb.dec(r.get("avgDaysLate")), r.get("riskScore") == null ? null
                : ((Number) r.get("riskScore")).intValue(), (String) r.get("riskBand"), DcDb.dec(r.get("creditLimit")),
                DcDb.dec(r.get("exposure")), DcDb.dec(r.get("projectedExposure30")), Boolean.TRUE.equals(r.get(
                "breach30")), DcDb.dec(r.get("revenue12m")), DcDb.dec(r.get("grossProfit12m")), ((Number) r.get(
                "purchases12m")).intValue(), date(r.get("lastPurchase")), (String) r.get("churnBand"), DcDb.dec(r.get(
                "value12m")), (String) r.get("segment"), json(r.get("f")), json(r.get("ev")));
    }

    // ------------------------------------------------------------------------------------------------ requisition

    /**
     * DC-DEM-6: a DRAFT purchase request through procurement's own service, one line per product, with the delivery
     * location and supplier of the product's replenishment rule when it has exactly one. Procurement's approval steps
     * apply as to any request. Audited.
     */
    @Transactional
    public Map<String, Object> draftRequisition(List<RequisitionLine> lines, String note) {
        if (lines == null || lines.isEmpty()) {
            throw ApiException.badRequest("Choose at least one product");
        }
        DcJobs.Job job = jobs.latestDone(KIND);
        Map<String, Map<String, Object>> evidence = new HashMap<>();
        if (job != null) {
            for (Map<String, Object> r : db.rows("SELECT \"productId\", evidence::text AS ev FROM \"DcItemDemand\""
                    + " WHERE \"jobId\" = ? AND \"organizationId\" = ?", job.id(), DcDb.org())) {
                evidence.put((String) r.get("productId"), json(r.get("ev")));
            }
        }
        Set<String> seen = new HashSet<>();
        List<PurchaseRequestsService.LineInput> out = new ArrayList<>();
        for (RequisitionLine l : lines) {
            if (!seen.add(l.productId())) {
                throw ApiException.badRequest("Each product may appear once");
            }
            Map<String, Object> product = db.row("SELECT name, \"uomId\" FROM \"Product\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", l.productId(), DcDb.org());
            if (product == null) {
                throw ApiException.notFound("Product not found");
            }
            Map<String, Object> ev = evidence.getOrDefault(l.productId(), Map.of());
            out.add(new PurchaseRequestsService.LineInput(l.productId(), DcDb.str(product.get("name")), l.quantity(),
                    (String) product.get("uomId"), null,
                    "Decision Center reorder suggestion", null, (String) ev.get("locationId"),
                    (String) ev.get("supplierId"), null, null, "reorder", job == null ? "decision" : "decision:"
                    + job.id(), null, null));
        }
        Map<String, Object> pr = requests.create(new PurchaseRequestsService.CreateInput(null, null,
                note == null || note.isBlank() ? "Reorder suggested by the Decision Center" : note, null, out, null));
        audit.record("PurchaseRequest", String.valueOf(pr.get("id")), "draft_requisition", Map.of("lines", out.size(),
                "jobId", job == null ? "" : job.id()));
        return pr;
    }

    private static LocalDate date(Object v) {
        return v == null ? null : v instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(v.toString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(Object v) {
        return v == null ? Map.of() : DcHash.read(v.toString(), Map.class);
    }
}
