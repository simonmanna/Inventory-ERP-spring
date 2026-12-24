package com.inventoryerp.decision.application;

import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.accounting.application.LedgerQueries;
import com.inventoryerp.decision.application.AnomalyEngine.Check;
import com.inventoryerp.decision.application.AnomalyEngine.Direction;
import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.decision.application.DcIntelligenceService.CustomerRow;
import com.inventoryerp.decision.application.DcIntelligenceService.DemandRow;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.reporting.application.LedgerAggregator.AccountInfo;
import com.inventoryerp.sales.application.SalesReportFacts;
import com.inventoryerp.sales.application.SalesReportFacts.ProductMonth;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-5 insights and the Business Health Scorecard (ADR-S107, DC-INS-1..9, DC-HLT-1..6). Computed by the nightly
 * scoring job after demand and customer scores, from the same baseline as the overview; every finding keeps the numbers
 * of its rule and links to its records. Findings are assessments to look into, not proof of a fault.
 */
@Service
public class DcInsightService {

    /** DC-INS-4: products whose gross margin over the last 3 complete months is under this, in %. */
    public static final BigDecimal TARGET_GROSS_MARGIN = BigDecimal.valueOf(20);
    /** DC-INS-2: materiality = this share of the average monthly net revenue of the last 12 complete months. */
    public static final BigDecimal MATERIALITY_SHARE = new BigDecimal("0.01");
    /** DC-INS-3: a supplier price must rise at least this share over its median to count. */
    public static final BigDecimal PRICE_RISE = new BigDecimal("0.10");
    public static final int PRICE_MIN_SAMPLE = 4;
    public static final int JOURNAL_MATERIALITY = 3;
    public static final int TOP = 10;

    static final String MANUAL = "(e.\"sourceType\" IS NULL OR e.\"sourceType\" IN ('manual', 'journal_entry',"
            + " 'test', 'adjustment', 'opening_balance'))";

    public record Insight(String id, String kind, String rule, String severity, String audience, String subjectType,
            String subjectId, String subjectName, String period, BigDecimal value, BigDecimal expected,
            BigDecimal impact, Map<String, Object> evidence) {}

    /** What one job computes. */
    public record Computed(List<Insight> insights, String month, List<HealthEngine.Area> areas) {}

    public record Insights(DcJobs.Job lastJob, LocalDate asOf, Map<String, Integer> counts, List<Insight> insights) {}

    public record Health(DcJobs.Job lastJob, LocalDate asOf, String month, BigDecimal overall, BigDecimal coverage,
            List<String> weakest, BigDecimal previous, String previousMonth, Map<String, Integer> weights,
            boolean valuesVisible, List<HealthEngine.Area> areas) {}

    private final DcDb db;
    private final DcJobs jobs;
    private final BaselineService baselines;
    private final DataQualityService quality;
    private final DcSettingsService settings;
    private final LedgerFacts facts;
    private final SalesReportFacts sales;
    private final DcAudit audit;

    DcInsightService(DcDb db, DcJobs jobs, BaselineService baselines, DataQualityService quality,
            DcSettingsService settings, LedgerFacts facts, SalesReportFacts sales, DcAudit audit) {
        this.db = db;
        this.jobs = jobs;
        this.baselines = baselines;
        this.quality = quality;
        this.settings = settings;
        this.facts = facts;
        this.sales = sales;
        this.audit = audit;
    }

    // ------------------------------------------------------------------------------------------------ compute

    /** Computes insights and health; reads only (called in the job's read-only transaction). */
    Computed compute(LocalDate asOf, List<DemandRow> demand, List<CustomerRow> customers) {
        DcSettingsService.Settings set = settings.get();
        BusinessState s = baselines.build(null, set.historyMonths(), List.of());
        DataQuality q = quality.evaluate(s, s.asOf(), set.staleDays());
        List<String> months = s.months();
        List<String> complete = months.subList(0, Math.max(0, months.size() - 1));
        int start = 0;
        while (start < complete.size() && inactive(s.pnl().get(complete.get(start)))) {
            start++;
        }
        List<String> active = complete.subList(start, complete.size());
        String last = active.isEmpty() ? null : active.getLast();
        List<String> hist = active.size() <= 1 ? List.of() : active.subList(Math.max(0, active.size() - 13),
                active.size() - 1);
        BigDecimal materiality = materiality(s, active);

        List<Insight> out = new ArrayList<>();
        Map<String, String> productNames = productNames();
        if (last != null) {
            expenseSpikes(s, last, hist, materiality, out);
            List<ProductMonth> pm = sales.productMonths(LocalDate.parse((hist.isEmpty() ? last : hist.getFirst())
                    + "-01"), YearMonth.parse(last).atEndOfMonth(), List.of(), null);
            salesSpikes(pm, last, hist, materiality, out);
            stockLoss(s, last, hist, materiality, out);
            supplierPrices(last, out);
            manualJournals(last, hist, out);
            List<String> last3 = active.subList(Math.max(0, active.size() - 3), active.size());
            productLeakage(pm, last3, materiality, productNames, out);
            lossBranches(s, last3, out);
        }
        unprofitableCustomers(customers, materiality, out);
        cashWarning(s, set.minimumCash(), out);
        budgetWarning(s, months.isEmpty() ? null : months.getLast(), out);
        stockoutWarnings(demand, out);
        creditWarnings(customers, out);

        Map<String, String> notes = new HashMap<>();
        Map<String, BigDecimal> values = kpis(s, q, active, demand, customers, notes);
        List<HealthEngine.Area> areas = HealthEngine.areas(values, notes);
        return new Computed(out, last != null ? last : months.isEmpty() ? asOf.toString().substring(0, 7)
                : months.getLast(), areas);
    }

    private static boolean inactive(Pnl p) {
        return p == null || (p.netRevenue().signum() == 0 && p.cogs().signum() == 0
                && p.operatingExpense().signum() == 0 && p.otherExpense().signum() == 0 && p.otherIncome().signum() == 0);
    }

    /** DC-INS-2: 1 % of the average monthly net revenue of the last 12 complete active months, at least 1. */
    static BigDecimal materiality(BusinessState s, List<String> active) {
        List<String> last12 = active.subList(Math.max(0, active.size() - 12), active.size());
        if (last12.isEmpty()) {
            return BigDecimal.ONE;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (String m : last12) {
            sum = sum.add(s.pnl().get(m).netRevenue());
        }
        return sum.divide(BigDecimal.valueOf(last12.size()), 2, RoundingMode.HALF_UP).multiply(MATERIALITY_SHARE)
                .setScale(2, RoundingMode.HALF_UP).max(BigDecimal.ONE);
    }

    private void expenseSpikes(BusinessState s, String last, List<String> hist, BigDecimal mat, List<Insight> out) {
        for (AccountLine a : s.accounts()) {
            if (!"operating_expense".equals(a.section()) && !"other_expense".equals(a.section())) {
                continue;
            }
            List<BigDecimal> h = hist.stream().map(m -> a.monthly().getOrDefault(m, BigDecimal.ZERO)).toList();
            BigDecimal latest = a.monthly().getOrDefault(last, BigDecimal.ZERO);
            Check c = AnomalyEngine.check(h, latest, mat, Direction.UP, AnomalyEngine.MIN_SAMPLE);
            if (c.flagged()) {
                Map<String, Object> ev = evidence(c, hist, h);
                ev.put("accountCode", a.code());
                ev.put("materiality", mat);
                out.add(insight("anomaly", "EXPENSE_SPIKE", severity(c.deviation(), mat), "finance", "account",
                        a.id(), a.code() + " " + a.name(), last, latest, c.median(), c.deviation(), ev));
            }
        }
    }

    private void salesSpikes(List<ProductMonth> pm, String last, List<String> hist, BigDecimal mat,
            List<Insight> out) {
        Map<String, BigDecimal[]> byMonth = new TreeMap<>();
        for (ProductMonth p : pm) {
            BigDecimal[] t = byMonth.computeIfAbsent(p.month(), k -> new BigDecimal[] {BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO});
            t[0] = t[0].add(p.revenue()).add(p.discount()); // gross before discount
            t[1] = t[1].add(p.discount());
            t[2] = t[2].add(p.returns());
        }
        BigDecimal[] cur = byMonth.get(last);
        if (cur == null || cur[0].signum() <= 0) {
            return;
        }
        for (int k = 1; k <= 2; k++) {
            String rule = k == 1 ? "DISCOUNT_SPIKE" : "RETURNS_SPIKE";
            List<String> used = new ArrayList<>();
            List<BigDecimal> h = new ArrayList<>();
            for (String m : hist) {
                BigDecimal[] t = byMonth.get(m);
                if (t != null && t[0].signum() > 0) {
                    used.add(m);
                    h.add(share(t[k], t[0]));
                }
            }
            BigDecimal latest = share(cur[k], cur[0]);
            // materiality in share points: the materiality amount as a share of this month's gross sales
            BigDecimal matShare = share(mat, cur[0]);
            Check c = AnomalyEngine.check(h, latest, matShare, Direction.UP, AnomalyEngine.MIN_SAMPLE);
            if (c.flagged()) {
                BigDecimal impact = c.deviation().divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP)
                        .multiply(cur[0]).setScale(2, RoundingMode.HALF_UP);
                Map<String, Object> ev = evidence(c, used, h);
                ev.put("grossSales", cur[0].setScale(2, RoundingMode.HALF_UP));
                ev.put("amount", cur[k].setScale(2, RoundingMode.HALF_UP));
                out.add(insight("anomaly", rule, severity(impact, mat), "finance", "company", "company", null, last,
                        latest, c.median(), impact, ev));
            }
        }
    }

    private void stockLoss(BusinessState s, String last, List<String> hist, BigDecimal mat, List<Insight> out) {
        if (hist.isEmpty()) {
            return;
        }
        Map<String, BigDecimal> byMonth = new HashMap<>();
        for (Map<String, Object> r : db.rows("""
                SELECT to_char((COALESCE("effectiveAt", "createdAt") AT TIME ZONE 'UTC') AT TIME ZONE ?, 'YYYY-MM') AS m,
                       sum(CASE WHEN type::text IN ('adjustment_out', 'waste', 'expiry_write_off') THEN abs("totalValue")
                                WHEN type::text = 'adjustment_in' THEN -abs("totalValue") ELSE 0 END) AS v
                  FROM "InventoryLedger"
                 WHERE "organizationId" = ? AND COALESCE("effectiveAt", "createdAt") >= ?::timestamp - interval '1 day'
                 GROUP BY 1""", s.zone(), DcDb.org(), java.sql.Date.valueOf(LocalDate.parse(hist.getFirst() + "-01")))) {
            byMonth.put((String) r.get("m"), DcDb.dec(r.get("v")));
        }
        List<BigDecimal> h = hist.stream().map(m -> byMonth.getOrDefault(m, BigDecimal.ZERO)).toList();
        BigDecimal latest = byMonth.getOrDefault(last, BigDecimal.ZERO);
        Check c = AnomalyEngine.check(h, latest, mat, Direction.UP, AnomalyEngine.MIN_SAMPLE);
        if (c.flagged()) {
            out.add(insight("anomaly", "STOCK_LOSS_SPIKE", severity(c.deviation(), mat), "finance", "company",
                    "company", null, last, latest.setScale(2, RoundingMode.HALF_UP), c.median(), c.deviation(),
                    evidence(c, hist, h)));
        }
        BigDecimal three = BigDecimal.ZERO;
        List<String> window = new ArrayList<>(hist.subList(Math.max(0, hist.size() - 2), hist.size()));
        window.add(last);
        for (String m : window) {
            three = three.add(byMonth.getOrDefault(m, BigDecimal.ZERO));
        }
        if (three.compareTo(mat.multiply(BigDecimal.valueOf(3))) >= 0) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("months", window);
            ev.put("materiality", mat);
            out.add(insight("leakage", "STOCK_WRITE_OFFS", "info", "finance", "company", "company", null, last,
                    three.setScale(2, RoundingMode.HALF_UP), null, three.setScale(2, RoundingMode.HALF_UP), ev));
        }
    }

    private void supplierPrices(String last, List<Insight> out) {
        LocalDate since = YearMonth.parse(last).minusMonths(12).atDay(1);
        LocalDate recent = YearMonth.parse(last).atDay(1);
        List<Map<String, Object>> rows = db.rows("""
                SELECT d."partnerId" AS s, pa.name AS sname, l."productId" AS p, pr.name AS pname,
                       COALESCE(d."currencyId", '') AS cur, d."issueDate"::date AS day, d.id AS doc,
                       d."documentNumber" AS number, l.quantity AS qty,
                       l."unitPrice" * (1 - COALESCE(l."discountPercent", 0) / 100) AS price
                  FROM "DocumentLine" l
                  JOIN "Document" d ON d.id = l."documentId"
                  JOIN "Product" pr ON pr.id = l."productId"
                  LEFT JOIN "Partner" pa ON pa.id = d."partnerId"
                 WHERE d."organizationId" = ? AND d."documentType"::text = 'vendor_bill'
                   AND d.status::text NOT IN ('draft', 'cancelled') AND l.quantity > 0 AND l."unitPrice" > 0
                   AND d."issueDate" >= ? AND\s""" + OpeningDocument.not("d") + """
                 ORDER BY d."partnerId", l."productId", 5, d."issueDate", d.id, l.id""", DcDb.org(),
                java.sql.Date.valueOf(since));
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            groups.computeIfAbsent(r.get("s") + "|" + r.get("p") + "|" + r.get("cur"), k -> new ArrayList<>()).add(r);
        }
        List<Insight> found = new ArrayList<>();
        for (List<Map<String, Object>> g : groups.values()) {
            Map<String, Object> lastBuy = g.getLast();
            LocalDate day = date(lastBuy.get("day"));
            if (day.isBefore(recent) || g.size() < 2) {
                continue;
            }
            List<BigDecimal> h = g.subList(0, g.size() - 1).stream().map(r -> DcDb.dec(r.get("price"))).toList();
            BigDecimal price = DcDb.dec(lastBuy.get("price"));
            BigDecimal med = h.size() >= PRICE_MIN_SAMPLE ? AnomalyEngine.median(h) : BigDecimal.ZERO;
            Check c = AnomalyEngine.check(h, price, med.multiply(PRICE_RISE), Direction.UP, PRICE_MIN_SAMPLE);
            if (c.flagged()) {
                BigDecimal impact = c.deviation().multiply(DcDb.dec(lastBuy.get("qty"))).setScale(2,
                        RoundingMode.HALF_UP);
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("supplierId", lastBuy.get("s"));
                ev.put("supplierName", DcDb.str(lastBuy.get("sname")));
                ev.put("documentId", lastBuy.get("doc"));
                ev.put("documentNumber", DcDb.str(lastBuy.get("number")));
                ev.put("day", day.toString());
                ev.put("earlierPrices", h.stream().map(v -> v.setScale(4, RoundingMode.HALF_UP)).toList());
                ev.put("z", c.z());
                ev.put("risePct", share(c.deviation(), c.median()));
                found.add(insight("anomaly", "SUPPLIER_PRICE_RISE", "warning", "finance", "product_supplier",
                        lastBuy.get("p") + ":" + lastBuy.get("s"), DcDb.str(lastBuy.get("pname")), day.toString()
                                .substring(0, 7), price.setScale(4, RoundingMode.HALF_UP), c.median(), impact, ev));
            }
        }
        found.sort(Comparator.comparing(Insight::impact).reversed().thenComparing(Insight::subjectId));
        out.addAll(found.subList(0, Math.min(TOP, found.size())));
    }

    private void manualJournals(String last, List<String> hist, List<Insight> out) {
        if (hist.isEmpty()) {
            return;
        }
        Map<String, BigDecimal> byMonth = new HashMap<>();
        for (Map<String, Object> r : db.rows("SELECT to_char(e.\"postingDate\", 'YYYY-MM') AS m, count(DISTINCT e.id)"
                + " AS n FROM \"JournalEntry\" e JOIN \"JournalLine\" l ON l.\"journalEntryId\" = e.id JOIN \"Account\" a"
                + " ON a.id = l.\"accountId\" LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE"
                + " e.\"organizationId\" = ? AND e.status::text IN ('posted', 'reversed') AND " + MANUAL + " AND c.key IN"
                + " ('cash', 'bank', 'mobile_money', 'petty_cash', 'revenue') AND e.\"postingDate\" >= ?"
                + LedgerQueries.movements("e") + " GROUP BY 1",
                DcDb.org(), java.sql.Date.valueOf(LocalDate.parse(hist.getFirst() + "-01")))) {
            byMonth.put((String) r.get("m"), BigDecimal.valueOf(((Number) r.get("n")).longValue()));
        }
        List<BigDecimal> h = hist.stream().map(m -> byMonth.getOrDefault(m, BigDecimal.ZERO)).toList();
        BigDecimal latest = byMonth.getOrDefault(last, BigDecimal.ZERO);
        Check c = AnomalyEngine.check(h, latest, BigDecimal.valueOf(JOURNAL_MATERIALITY), Direction.UP,
                AnomalyEngine.MIN_SAMPLE);
        if (c.flagged()) {
            Map<String, Object> ev = evidence(c, hist, h);
            ev.put("report", "audit.anomalies");
            out.add(insight("anomaly", "MANUAL_JOURNALS", "warning", "finance", "company", "company", null, last,
                    latest, c.median(), null, ev));
        }
    }

    private void productLeakage(List<ProductMonth> pm, List<String> last3, BigDecimal mat, Map<String, String> names,
            List<Insight> out) {
        Map<String, BigDecimal[]> by = new HashMap<>();
        Map<String, long[]> lines = new HashMap<>();
        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal disc = BigDecimal.ZERO;
        for (ProductMonth p : pm) {
            if (!last3.contains(p.month())) {
                continue;
            }
            BigDecimal[] t = by.computeIfAbsent(p.productId(), k -> new BigDecimal[] {BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
            t[0] = t[0].add(p.revenue());
            t[1] = t[1].add(p.discount());
            t[2] = t[2].add(p.cost());
            t[3] = t[3].add(p.returns());
            t[4] = t[4].add(p.returnCost());
            long[] l = lines.computeIfAbsent(p.productId(), k -> new long[2]);
            l[0] += p.lines();
            l[1] += p.actualCostLines();
            gross = gross.add(p.revenue()).add(p.discount());
            disc = disc.add(p.discount());
        }
        BigDecimal companyShare = gross.signum() > 0 ? disc.divide(gross, 6, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal limit = companyShare.multiply(BigDecimal.valueOf(2)).max(new BigDecimal("0.10"));
        List<Insight> margin = new ArrayList<>();
        List<Insight> discount = new ArrayList<>();
        String period = last3.getFirst() + ".." + last3.getLast();
        for (Map.Entry<String, BigDecimal[]> e : by.entrySet()) {
            BigDecimal[] t = e.getValue();
            BigDecimal net = t[0].subtract(t[3]);
            BigDecimal cost = t[2].subtract(t[4]);
            String name = names.getOrDefault(e.getKey(), e.getKey());
            if (net.compareTo(mat) >= 0) {
                BigDecimal gp = net.subtract(cost);
                BigDecimal pct = share(gp, net);
                if (pct.compareTo(TARGET_GROSS_MARGIN) < 0) {
                    BigDecimal impact = net.multiply(TARGET_GROSS_MARGIN).divide(BigDecimal.valueOf(100), 2,
                            RoundingMode.HALF_UP).subtract(gp).setScale(2, RoundingMode.HALF_UP);
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("netRevenue", net.setScale(2, RoundingMode.HALF_UP));
                    ev.put("cost", cost.setScale(2, RoundingMode.HALF_UP));
                    ev.put("grossProfit", gp.setScale(2, RoundingMode.HALF_UP));
                    ev.put("targetPct", TARGET_GROSS_MARGIN);
                    long[] l = lines.get(e.getKey());
                    ev.put("costEstimatedLines", l[0] - l[1]);
                    margin.add(insight("leakage", "LOW_MARGIN_PRODUCT", pct.signum() < 0 ? "critical" : "warning",
                            "finance", "product", e.getKey(), name, period, pct, TARGET_GROSS_MARGIN, impact, ev));
                }
            }
            BigDecimal g = t[0].add(t[1]);
            if (g.signum() > 0 && t[1].compareTo(mat) >= 0) {
                BigDecimal sh = t[1].divide(g, 6, RoundingMode.HALF_UP);
                if (sh.compareTo(limit) > 0) {
                    BigDecimal impact = t[1].subtract(companyShare.multiply(g)).setScale(2, RoundingMode.HALF_UP);
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("grossSales", g.setScale(2, RoundingMode.HALF_UP));
                    ev.put("discount", t[1].setScale(2, RoundingMode.HALF_UP));
                    ev.put("companySharePct", companyShare.multiply(BigDecimal.valueOf(100)).setScale(2,
                            RoundingMode.HALF_UP));
                    discount.add(insight("leakage", "DISCOUNT_EXCESS_PRODUCT", "warning", "finance", "product",
                            e.getKey(), name, period, sh.multiply(BigDecimal.valueOf(100)).setScale(2,
                                    RoundingMode.HALF_UP), limit.multiply(BigDecimal.valueOf(100)).setScale(2,
                                    RoundingMode.HALF_UP), impact, ev));
                }
            }
        }
        for (List<Insight> l : List.of(margin, discount)) {
            l.sort(Comparator.comparing(Insight::impact).reversed().thenComparing(Insight::subjectId));
            out.addAll(l.subList(0, Math.min(TOP, l.size())));
        }
    }

    private void lossBranches(BusinessState s, List<String> last3, List<Insight> out) {
        if (last3.size() < 3) {
            return;
        }
        Map<String, String> names = new HashMap<>();
        s.branches().forEach(b -> names.put(b.id(), b.name()));
        for (Map.Entry<String, Map<String, Pnl>> e : new TreeMap<>(s.pnlByBranch()).entrySet()) {
            if (e.getKey().isEmpty()) {
                continue;
            }
            BigDecimal sum = BigDecimal.ZERO;
            boolean all = true;
            Map<String, Object> monthly = new LinkedHashMap<>();
            for (String m : last3) {
                Pnl p = e.getValue().get(m);
                BigDecimal np = p == null ? BigDecimal.ZERO : p.netProfit();
                monthly.put(m, np);
                all &= np.signum() < 0;
                sum = sum.add(np);
            }
            if (all) {
                out.add(insight("leakage", "LOSS_BRANCH", "critical", "finance", "branch", e.getKey(), names.get(
                        e.getKey()), last3.getFirst() + ".." + last3.getLast(), sum, null, sum.negate(), Map.of(
                                "netProfit", monthly)));
            }
        }
    }

    private void unprofitableCustomers(List<CustomerRow> customers, BigDecimal mat, List<Insight> out) {
        List<Insight> found = new ArrayList<>();
        for (CustomerRow c : customers) {
            BigDecimal overdue = c.factors().get("overdueAmount") == null ? BigDecimal.ZERO
                    : new BigDecimal(String.valueOf(c.factors().get("overdueAmount")));
            boolean loss = c.revenue12m().signum() > 0 && c.grossProfit12m().signum() <= 0;
            boolean risky = ("high".equals(c.riskBand()) || "very_high".equals(c.riskBand()))
                    && overdue.compareTo(c.grossProfit12m().max(BigDecimal.ZERO)) > 0 && overdue.compareTo(mat) >= 0;
            if (loss || risky) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("revenue12m", c.revenue12m());
                ev.put("grossProfit12m", c.grossProfit12m());
                ev.put("overdue", overdue);
                ev.put("riskBand", c.riskBand());
                ev.put("reason", loss ? "NO_GROSS_PROFIT" : "OVERDUE_ABOVE_PROFIT");
                found.add(insight("leakage", "UNPROFITABLE_CUSTOMER", loss ? "warning" : "critical", "customers",
                        "customer", c.partnerId(), c.partnerName(), null, c.grossProfit12m(), null, loss
                                ? c.grossProfit12m().negate() : overdue, ev));
            }
        }
        found.sort(Comparator.comparing(Insight::impact).reversed().thenComparing(Insight::subjectId));
        out.addAll(found.subList(0, Math.min(TOP, found.size())));
    }

    private void cashWarning(BusinessState s, BigDecimal min, List<Insight> out) {
        if (s.cash().balance().compareTo(min) < 0) {
            out.add(insight("warning", "CASH_BELOW_MINIMUM", "critical", "finance", "company", "cash", null, "now",
                    s.cash().balance(), min, min.subtract(s.cash().balance()), Map.of("source", "ledger")));
            return;
        }
        Map<String, Object> run = db.row("SELECT id, reliability FROM \"DcForecastRun\" WHERE \"organizationId\" = ? AND"
                + " \"seriesKey\" = 'cash' ORDER BY \"createdAt\" DESC, id DESC LIMIT 1", DcDb.org());
        if (run == null || "withheld".equals(run.get("reliability"))) {
            return;
        }
        for (Map<String, Object> p : db.rows("SELECT month, point, lo80 FROM \"DcForecastPoint\" WHERE \"runId\" = ?"
                + " AND \"organizationId\" = ? ORDER BY month", run.get("id"), DcDb.org())) {
            BigDecimal point = DcDb.dec(p.get("point"));
            BigDecimal lo = DcDb.dec(p.get("lo80"));
            if (point.compareTo(min) < 0 || lo.compareTo(min) < 0) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("forecastRunId", run.get("id"));
                ev.put("reliability", run.get("reliability"));
                ev.put("lo80", lo);
                out.add(insight("warning", "CASH_BELOW_MINIMUM", point.compareTo(min) < 0 ? "critical" : "warning",
                        "finance", "company", "cash", null, (String) p.get("month"), point, min, min.subtract(
                                point.compareTo(min) < 0 ? point : lo), ev));
                return;
            }
        }
    }

    private void budgetWarning(BusinessState s, String month, List<Insight> out) {
        LocalDate asOf = s.asOf();
        if (month == null || asOf.getDayOfMonth() < 7 || !month.equals(asOf.toString().substring(0, 7))) {
            return;
        }
        LocalDate from = asOf.withDayOfMonth(1);
        LocalDate to = from.plusMonths(1).minusDays(1);
        Map<String, Object> b = facts.budgetOf(from, to, s.branchScope());
        if (b == null) {
            return;
        }
        Map<String, AccountInfo> accounts = facts.accounts(DcDb.org());
        Pnl budget = LedgerFacts.pnl(facts.budget(from, to, s.branchScope(), accounts), accounts);
        BigDecimal budgetExp = budget.operatingExpense().add(budget.otherExpense());
        Pnl cur = s.pnl().get(month);
        BigDecimal actual = cur.operatingExpense().add(cur.otherExpense());
        if (budgetExp.signum() <= 0) {
            return;
        }
        BigDecimal projected = actual.multiply(BigDecimal.valueOf(to.getDayOfMonth())).divide(BigDecimal.valueOf(
                asOf.getDayOfMonth()), 2, RoundingMode.HALF_UP);
        BigDecimal ratio = projected.divide(budgetExp, 4, RoundingMode.HALF_UP);
        if (ratio.compareTo(new BigDecimal("1.05")) > 0) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("budgetId", b.get("id"));
            ev.put("budgetName", b.get("name"));
            ev.put("actualToDate", actual);
            ev.put("days", asOf.getDayOfMonth());
            ev.put("daysInMonth", to.getDayOfMonth());
            out.add(insight("warning", "BUDGET_OVERRUN", ratio.compareTo(new BigDecimal("1.25")) > 0 ? "critical"
                    : "warning", "finance", "budget", String.valueOf(b.get("id")), DcDb.str(b.get("name")), month,
                    projected, budgetExp.setScale(2, RoundingMode.HALF_UP), projected.subtract(budgetExp).setScale(2,
                            RoundingMode.HALF_UP), ev));
        }
    }

    private void stockoutWarnings(List<DemandRow> demand, List<Insight> out) {
        demand.stream().filter(d -> "stockout_risk".equals(d.status()) && ("A".equals(d.abcClass())
                || "B".equals(d.abcClass()))).sorted(Comparator.comparing(DemandRow::stockOutDate,
                        Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(DemandRow::productId))
                .limit(20).forEach(d -> {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("stockOutDate", d.stockOutDate() == null ? null : d.stockOutDate().toString());
                    ev.put("abcClass", d.abcClass());
                    ev.put("suggestedQty", d.suggestedQty());
                    out.add(insight("warning", "STOCKOUT_RISK", "A".equals(d.abcClass()) ? "critical" : "warning",
                            "view", "product", d.productId(), d.productName(), null, d.coverDays(), BigDecimal.valueOf(
                                    d.leadTimeDays()), null, ev));
                });
    }

    private void creditWarnings(List<CustomerRow> customers, List<Insight> out) {
        customers.stream().filter(CustomerRow::breach30).sorted(Comparator.comparing((CustomerRow c) -> c
                .projectedExposure30().subtract(c.creditLimit())).reversed().thenComparing(CustomerRow::partnerId))
                .limit(20).forEach(c -> out.add(insight("warning", "CREDIT_LIMIT_BREACH", "warning", "customers",
                        "customer", c.partnerId(), c.partnerName(), null, c.projectedExposure30(), c.creditLimit(),
                        c.projectedExposure30().subtract(c.creditLimit()), Map.of("exposure", String.valueOf(c
                                .exposure())))));
    }

    // ------------------------------------------------------------------------------------------------ health

    /** DC-HLT-2: the KPI values; {@code notes} receives why a KPI has no value, or how it was measured. */
    static Map<String, BigDecimal> kpis(BusinessState s, DataQuality q, List<String> active, List<DemandRow> demand,
            List<CustomerRow> customers, Map<String, String> notes) {
        Map<String, BigDecimal> v = new HashMap<>();
        List<String> last3 = active.subList(Math.max(0, active.size() - 3), active.size());
        BigDecimal rev = BigDecimal.ZERO;
        BigDecimal gp = BigDecimal.ZERO;
        BigDecimal np = BigDecimal.ZERO;
        BigDecimal opex = BigDecimal.ZERO;
        for (String m : last3) {
            Pnl p = s.pnl().get(m);
            rev = rev.add(p.netRevenue());
            gp = gp.add(p.grossProfit());
            np = np.add(p.netProfit());
            opex = opex.add(p.operatingExpense()).add(p.otherExpense());
        }
        if (rev.signum() > 0) {
            v.put("netMargin", share(np, rev));
            v.put("grossMargin", share(gp, rev));
            v.put("opexRatio", share(opex, rev));
        } else {
            notes.put("netMargin", "NO_REVENUE");
            notes.put("grossMargin", "NO_REVENUE");
            notes.put("opexRatio", "NO_REVENUE");
        }
        if (s.months().size() < 4) {
            notes.put("runwayMonths", "SHORT_HISTORY");
        } else {
            BigDecimal r = OverviewService.runway(s);
            if (r != null) {
                v.put("runwayMonths", r);
            } else if (s.cash().balance().signum() <= 0) {
                v.put("runwayMonths", BigDecimal.ZERO);
                notes.put("runwayMonths", "NO_CASH");
            } else {
                v.put("runwayMonths", BigDecimal.valueOf(99));
                notes.put("runwayMonths", "NOT_BURNING_CASH");
            }
        }
        // growth: last 3 complete months against the same months a year before, else the 3 months before
        if (last3.size() == 3) {
            List<String> ly = last3.stream().map(m -> YearMonth.parse(m).minusYears(1).toString()).toList();
            boolean yoy = active.containsAll(ly);
            List<String> base = yoy ? ly : active.size() >= 6 ? active.subList(active.size() - 6, active.size() - 3)
                    : List.of();
            if (!base.isEmpty()) {
                BigDecimal baseRev = base.stream().map(m -> s.pnl().get(m).netRevenue()).reduce(BigDecimal.ZERO,
                        BigDecimal::add);
                if (baseRev.signum() > 0) {
                    v.put("revenueGrowth", share(rev.subtract(baseRev), baseRev));
                    notes.put("revenueGrowth", yoy ? "VS_LAST_YEAR" : "VS_PREVIOUS_3_MONTHS");
                } else {
                    notes.put("revenueGrowth", "BASE_NOT_POSITIVE");
                }
                if (active.size() >= 6) {
                    BigDecimal prior = active.subList(active.size() - 6, active.size() - 3).stream().map(m -> s.pnl()
                            .get(m).netProfit()).reduce(BigDecimal.ZERO, BigDecimal::add);
                    if (prior.signum() > 0) {
                        v.put("profitGrowth", share(np.subtract(prior), prior));
                    } else {
                        notes.put("profitGrowth", "BASE_NOT_POSITIVE");
                    }
                } else {
                    notes.put("profitGrowth", "SHORT_HISTORY");
                }
            } else {
                notes.put("revenueGrowth", "SHORT_HISTORY");
                notes.put("profitGrowth", "SHORT_HISTORY");
            }
        } else {
            notes.put("revenueGrowth", "SHORT_HISTORY");
            notes.put("profitGrowth", "SHORT_HISTORY");
        }
        BigDecimal stock = BigDecimal.ZERO;
        BigDecimal slow = BigDecimal.ZERO;
        int ab = 0;
        int abRisk = 0;
        for (DemandRow d : demand) {
            BigDecimal sv = d.stockValue() == null ? BigDecimal.ZERO : d.stockValue().max(BigDecimal.ZERO);
            stock = stock.add(sv);
            if (List.of("dead", "overstock", "slow").contains(d.status())) {
                slow = slow.add(sv);
            }
            if (("A".equals(d.abcClass()) || "B".equals(d.abcClass())) && d.dailyVelocity().signum() > 0) {
                ab++;
                abRisk += "stockout_risk".equals(d.status()) ? 1 : 0;
            }
        }
        if (stock.signum() > 0) {
            v.put("slowStockShare", share(slow, stock));
        }
        if (ab > 0) {
            v.put("stockoutShare", share(BigDecimal.valueOf(abRisk), BigDecimal.valueOf(ab)));
        }
        BusinessState.Aging ar = s.receivables().aging();
        if (s.receivables().total().signum() > 0) {
            v.put("overdueReceivablesShare", share(ar.days1to30().add(ar.days31to60()).add(ar.days61to90()).add(
                    ar.over90()), s.receivables().total()));
        } else {
            notes.put("overdueReceivablesShare", "NOTHING_OWED");
        }
        BusinessState.Aging ap = s.payables().aging();
        if (s.payables().total().signum() > 0) {
            v.put("overduePayablesShare", share(ap.days1to30().add(ap.days31to60()).add(ap.days61to90()).add(
                    ap.over90()), s.payables().total()));
        } else {
            notes.put("overduePayablesShare", "NOTHING_OWED");
        }
        BigDecimal custRev = BigDecimal.ZERO;
        BigDecimal risky = BigDecimal.ZERO;
        int rhythm = 0;
        int lapsed = 0;
        int bought = 0;
        int fresh = 0;
        for (CustomerRow c : customers) {
            BigDecimal r = c.revenue12m().max(BigDecimal.ZERO);
            custRev = custRev.add(r);
            if ("high".equals(c.riskBand()) || "very_high".equals(c.riskBand())) {
                risky = risky.add(r);
            }
            if (!"insufficient".equals(c.churnBand())) {
                rhythm++;
                lapsed += "lapsed".equals(c.churnBand()) ? 1 : 0;
            }
            if (!"inactive".equals(c.segment())) {
                bought++;
                fresh += "new".equals(c.segment()) ? 1 : 0;
            }
        }
        if (custRev.signum() > 0) {
            v.put("riskyRevenueShare", share(risky, custRev));
        }
        if (rhythm > 0) {
            v.put("lapsedCustomerShare", share(BigDecimal.valueOf(lapsed), BigDecimal.valueOf(rhythm)));
        }
        if (bought > 0) {
            v.put("newCustomerShare", share(BigDecimal.valueOf(fresh), BigDecimal.valueOf(bought)));
        }
        BigDecimal dq = HealthEngine.gradePoints(q.grade());
        if (dq != null) {
            v.put("dataQuality", dq);
            notes.put("dataQuality", "GRADE_" + q.grade());
        }
        return v;
    }

    // ------------------------------------------------------------------------------------------------ write

    /** Writes one job's insights and scorecard (inside the job's fenced transaction). */
    void write(String jobId, LocalDate asOf, Computed c) {
        for (Insight i : c.insights()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("jobId", jobId);
            row.put("asOf", asOf);
            row.put("kind", i.kind());
            row.put("rule", i.rule());
            row.put("severity", i.severity());
            row.put("audience", i.audience());
            row.put("subjectType", i.subjectType());
            row.put("subjectId", i.subjectId());
            row.put("subjectName", i.subjectName());
            row.put("period", i.period());
            row.put("value", i.value());
            row.put("expected", i.expected());
            row.put("impact", i.impact());
            row.put("evidence", DcDb.jsonb(DcHash.canonical(i.evidence())));
            row.put("formulaVersion", AnomalyEngine.VERSION);
            db.insert("DcInsight", row);
        }
        HealthEngine.Overall o = HealthEngine.overall(c.areas(), weights());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("jobId", jobId);
        row.put("asOf", asOf);
        row.put("month", c.month());
        row.put("areas", DcDb.jsonb(DcHash.canonical(c.areas())));
        row.put("overall", o.score());
        row.put("coverage", o.coverage());
        row.put("formulaVersion", HealthEngine.VERSION);
        db.insert("DcHealthScore", row);
    }

    // ------------------------------------------------------------------------------------------------ reads

    /** DC-INS-8: the latest job's findings the caller may read, most severe first. */
    @Transactional(readOnly = true)
    public Insights insights(String kind, String severity) {
        DcJobs.Job job = jobs.latestDone(DcIntelligenceService.KIND);
        DcJobs.Job last = jobs.latest(DcIntelligenceService.KIND);
        if (job == null) {
            return new Insights(last, null, Map.of(), List.of());
        }
        // fixed constants only, never user input
        String audiences = String.join(", ", audiences().stream().map(a -> "'" + a + "'").toList());
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Insight> list = new ArrayList<>();
        LocalDate asOf = null;
        for (Map<String, Object> r : db.rows("SELECT *, evidence::text AS ev FROM \"DcInsight\" WHERE \"jobId\" = ? AND"
                + " \"organizationId\" = ? AND audience IN (" + audiences + ") ORDER BY CASE severity WHEN 'critical' THEN 0 WHEN"
                + " 'warning' THEN 1 ELSE 2 END, impact DESC NULLS LAST, rule, \"subjectId\"", job.id(), DcDb.org())) {
            asOf = date(r.get("asOf"));
            counts.merge((String) r.get("kind"), 1, Integer::sum);
            if ((kind == null || kind.equals(r.get("kind"))) && (severity == null || severity.equals(r.get(
                    "severity")))) {
                list.add(row(r));
            }
        }
        return new Insights(last, asOf, counts, list);
    }

    /** DC-HLT-5/6: the latest scorecard, overall from today's weights, against the last month's scorecard. */
    @Transactional(readOnly = true)
    public Health health() {
        DcJobs.Job job = jobs.latestDone(DcIntelligenceService.KIND);
        DcJobs.Job last = jobs.latest(DcIntelligenceService.KIND);
        Map<String, Integer> w = weights();
        boolean finance = TenantContext.has(Permissions.DECISION__FINANCE);
        Map<String, Object> r = job == null ? null : db.row("SELECT \"asOf\", month, areas::text AS a FROM"
                + " \"DcHealthScore\" WHERE \"jobId\" = ? AND \"organizationId\" = ?", job.id(), DcDb.org());
        if (r == null) {
            return new Health(last, null, null, null, null, List.of(), null, null, w, finance, List.of());
        }
        List<HealthEngine.Area> areas = readAreas((String) r.get("a"));
        HealthEngine.Overall o = HealthEngine.overall(areas, w);
        String month = (String) r.get("month");
        Map<String, Object> prev = db.row("SELECT month, areas::text AS a FROM \"DcHealthScore\" WHERE"
                + " \"organizationId\" = ? AND month < ? ORDER BY month DESC, \"asOf\" DESC LIMIT 1", DcDb.org(), month);
        BigDecimal previous = prev == null ? null : HealthEngine.overall(readAreas((String) prev.get("a")), w).score();
        if (!finance) {
            areas = areas.stream().map(a -> new HealthEngine.Area(a.area(), a.score(), a.kpis().stream().map(k ->
                    new HealthEngine.KpiScore(k.key(), k.unit(), null, k.poor(), k.good(), k.score(), k.note()))
                    .toList())).toList();
        }
        return new Health(last, date(r.get("asOf")), month, o.score(), o.coverage(), o.weakest(), previous,
                prev == null ? null : (String) prev.get("month"), w, finance, areas);
    }

    /** DC-HLT-4: the company's area weights (defaults where none was set). */
    @Transactional(readOnly = true)
    public Map<String, Integer> weights() {
        Map<String, Integer> w = new LinkedHashMap<>(HealthEngine.DEFAULT_WEIGHTS);
        for (Map<String, Object> r : db.rows("SELECT area, weight FROM \"DcHealthWeight\" WHERE \"organizationId\" = ?",
                DcDb.org())) {
            w.put((String) r.get("area"), ((Number) r.get("weight")).intValue());
        }
        return w;
    }

    /** DC-HLT-4: sets area weights (0–100 each, at least one above 0); audited. */
    @Transactional
    public Map<String, Integer> setWeights(Map<String, Integer> change) {
        Map<String, Integer> next = new LinkedHashMap<>(weights());
        for (Map.Entry<String, Integer> e : change.entrySet()) {
            if (!HealthEngine.AREAS.contains(e.getKey())) {
                throw ApiException.badRequest("Unknown area: " + e.getKey());
            }
            if (e.getValue() == null || e.getValue() < 0 || e.getValue() > 100) {
                throw ApiException.badRequest("Each weight must be between 0 and 100");
            }
            next.put(e.getKey(), e.getValue());
        }
        if (next.values().stream().mapToInt(Integer::intValue).sum() == 0) {
            throw ApiException.badRequest("At least one weight must be above 0");
        }
        for (Map.Entry<String, Integer> e : change.entrySet()) {
            db.update("INSERT INTO \"DcHealthWeight\" (id, \"organizationId\", area, weight, \"updatedBy\") VALUES (?, ?,"
                    + " ?, ?, ?) ON CONFLICT (\"organizationId\", area) DO UPDATE SET weight = EXCLUDED.weight,"
                    + " \"updatedAt\" = CURRENT_TIMESTAMP, \"updatedBy\" = EXCLUDED.\"updatedBy\"", java.util.UUID
                            .randomUUID().toString(), DcDb.org(), e.getKey(), e.getValue(), DcDb.user());
        }
        audit.record("DcHealthWeight", DcDb.org(), "set_weights", new LinkedHashMap<>(change));
        return next;
    }

    private static List<String> audiences() {
        List<String> a = new ArrayList<>(List.of("view"));
        if (TenantContext.has(Permissions.DECISION__FINANCE)) {
            a.add("finance");
        }
        if (TenantContext.has(Permissions.DECISION__CUSTOMERS)) {
            a.add("customers");
        }
        return a;
    }

    @SuppressWarnings("unchecked")
    private static Insight row(Map<String, Object> r) {
        return new Insight((String) r.get("id"), (String) r.get("kind"), (String) r.get("rule"), (String) r.get(
                "severity"), (String) r.get("audience"), (String) r.get("subjectType"), (String) r.get("subjectId"),
                DcDb.str(r.get("subjectName")), DcDb.str(r.get("period")), DcDb.dec(r.get("value")), DcDb.dec(r.get(
                        "expected")), DcDb.dec(r.get("impact")), r.get("ev") == null ? Map.of() : DcHash.read(r.get(
                                "ev").toString(), Map.class));
    }

    private static List<HealthEngine.Area> readAreas(String json) {
        return List.of(DcHash.read(json, HealthEngine.Area[].class));
    }

    private Map<String, String> productNames() {
        Map<String, String> m = new HashMap<>();
        for (Map<String, Object> r : db.rows("SELECT id, name FROM \"Product\" WHERE \"organizationId\" = ?",
                DcDb.org())) {
            m.put((String) r.get("id"), DcDb.str(r.get("name")));
        }
        return m;
    }

    private static Insight insight(String kind, String rule, String severity, String audience, String subjectType,
            String subjectId, String subjectName, String period, BigDecimal value, BigDecimal expected,
            BigDecimal impact, Map<String, Object> evidence) {
        return new Insight(null, kind, rule, severity, audience, subjectType, subjectId, subjectName, period, value,
                expected, impact == null ? null : impact.setScale(2, RoundingMode.HALF_UP), evidence);
    }

    /** critical when the move is 10 × the materiality or more, else warning. */
    static String severity(BigDecimal move, BigDecimal materiality) {
        return move != null && move.compareTo(materiality.multiply(BigDecimal.TEN)) >= 0 ? "critical" : "warning";
    }

    private static Map<String, Object> evidence(Check c, List<String> months, List<BigDecimal> values) {
        Map<String, Object> ev = new LinkedHashMap<>();
        Map<String, Object> series = new LinkedHashMap<>();
        for (int i = 0; i < months.size(); i++) {
            series.put(months.get(i), values.get(i).setScale(4, RoundingMode.HALF_UP));
        }
        ev.put("history", series);
        ev.put("n", c.n());
        ev.put("median", c.median());
        ev.put("spread", c.spread());
        ev.put("z", c.z());
        ev.put("test", c.reason());
        return ev;
    }

    /** part ÷ whole in %, 2 decimals; 0 for a zero whole. */
    static BigDecimal share(BigDecimal part, BigDecimal whole) {
        return whole.signum() == 0 ? BigDecimal.ZERO.setScale(2) : part.multiply(BigDecimal.valueOf(100)).divide(
                whole, 2, RoundingMode.HALF_UP);
    }

    static LocalDate date(Object v) {
        return v == null ? null : v instanceof java.sql.Date d ? d.toLocalDate() : v instanceof LocalDate l ? l
                : LocalDate.parse(v.toString());
    }
}
