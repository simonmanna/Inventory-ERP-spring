package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.reporting.application.LedgerAggregator.AccountInfo;
import com.inventoryerp.sales.application.SalesReportFacts;
import com.inventoryerp.sales.application.SalesReportFacts.ProductMonth;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-FC-2: the monthly series the forecasts run on, built from the ledger and the sales facts of complete months only
 * (the month of today is left out until it has ended). Leading months without activity are dropped per series.
 */
@Component
public class DcForecastSeries {

    /** Months of history read: four seasons. */
    public static final int HISTORY_MONTHS = 48;
    /** Top products by quantity and categories by sales that get their own series. */
    static final int TOP_PRODUCTS = 10;
    static final int TOP_CATEGORIES = 8;

    private static final Map<String, String> BEHAVIOURS = Map.of("variable_unit", "Costs — variable per unit",
            "variable_revenue", "Costs — variable with revenue", "fixed", "Costs — fixed", "step_fixed",
            "Costs — step fixed");

    /** One series: complete months oldest first, and whether it can go below zero. */
    public record Series(String key, String label, List<String> months, List<BigDecimal> values,
            boolean nonNegative) {}

    /** The series of one company now, with the data-quality grade of its books. */
    public record Snapshot(LocalDate asOf, String lastMonth, String grade, List<Series> series) {}

    private final BaselineService baselines;
    private final LedgerFacts facts;
    private final DataQualityService quality;
    private final DcSettingsService settings;
    private final SalesReportFacts sales;
    private final DcDb db;

    DcForecastSeries(BaselineService baselines, LedgerFacts facts, DataQualityService quality,
            DcSettingsService settings, SalesReportFacts sales, DcDb db) {
        this.baselines = baselines;
        this.facts = facts;
        this.quality = quality;
        this.settings = settings;
        this.sales = sales;
        this.db = db;
    }

    /** Every series of the caller's company, complete months up to the last ended one. */
    @Transactional(readOnly = true)
    public Snapshot build() {
        BusinessState s = baselines.build(null, HISTORY_MONTHS + 1, List.of());
        LocalDate today = s.asOf();
        String grade = quality.evaluate(s, today, settings.get().staleDays()).grade();
        boolean monthEnded = today.equals(YearMonth.from(today).atEndOfMonth());
        List<String> months = monthEnded ? s.months() : s.months().subList(0, s.months().size() - 1);
        if (months.size() > HISTORY_MONTHS) {
            months = months.subList(months.size() - HISTORY_MONTHS, months.size());
        }
        String last = months.isEmpty() ? null : months.getLast();
        List<Series> out = new ArrayList<>();
        if (months.isEmpty()) {
            return new Snapshot(today, null, grade, out);
        }

        out.add(of("revenue", "Net revenue", months, m -> s.pnl().get(m).netRevenue(), true));
        out.add(of("gross_profit", "Gross profit", months, m -> s.pnl().get(m).grossProfit(), false));
        out.add(of("net_profit", "Net profit", months, m -> s.pnl().get(m).netProfit(), false));

        if (s.branches().size() > 1) {
            for (BusinessState.Branch b : s.branches()) {
                Map<String, Pnl> by = s.pnlByBranch().getOrDefault(b.id(), Map.of());
                if (!by.isEmpty()) {
                    out.add(of("revenue:branch:" + b.id(), "Net revenue — " + b.name(), months,
                            m -> by.containsKey(m) ? by.get(m).netRevenue() : BigDecimal.ZERO, true));
                }
            }
        }

        Map<String, Map<String, BigDecimal>> costs = new LinkedHashMap<>();
        for (AccountLine a : s.accounts()) {
            if (a.section().equals("revenue") || a.section().equals("contra_revenue")
                    || a.section().equals("other_income")) {
                continue;
            }
            Map<String, BigDecimal> by = costs.computeIfAbsent(a.behaviour(), k -> new HashMap<>());
            a.monthly().forEach((m, v) -> by.merge(m, v, BigDecimal::add));
        }
        for (String behaviour : List.of("variable_unit", "variable_revenue", "fixed", "step_fixed")) {
            Map<String, BigDecimal> by = costs.get(behaviour);
            if (by != null) {
                out.add(of("expense:" + behaviour, BEHAVIOURS.get(behaviour), months,
                        m -> by.getOrDefault(m, BigDecimal.ZERO), true));
            }
        }

        out.add(cash(months));
        products(months, out);
        return new Snapshot(today, last, grade, out.stream().filter(x -> !x.months().isEmpty()).toList());
    }

    /** Month-end balance of the cash and bank accounts (DC-FC-2). */
    private Series cash(List<String> months) {
        LocalDate from = LocalDate.parse(months.getFirst() + "-01");
        LocalDate to = YearMonth.parse(months.getLast()).atEndOfMonth();
        ReportContext ctx = facts.context(from, to, List.of());
        Map<String, AccountInfo> accounts = facts.accounts(DcDb.org());
        Map<String, BigDecimal> values = new HashMap<>();
        for (String m : months) {
            Map<String, BigDecimal[]> at = facts.balancesAt(ctx, YearMonth.parse(m).atEndOfMonth());
            values.put(m, LedgerFacts.categoryBalances(at, accounts, LedgerFacts.cashCategories()).stream()
                    .map(BusinessState.Balance::balance).reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        return of("cash", "Cash and bank at month end", months, values::get, false);
    }

    /** Demand (quantity sold less returned) of the top products and sales of the top categories. */
    private void products(List<String> months, List<Series> out) {
        LocalDate from = LocalDate.parse(months.getFirst() + "-01");
        LocalDate to = YearMonth.parse(months.getLast()).atEndOfMonth();
        List<ProductMonth> rows = sales.productMonths(from, to, List.of(), null);
        if (rows.isEmpty()) {
            return;
        }
        String org = DcDb.org();
        Map<String, Map<String, Object>> products = new HashMap<>();
        for (Map<String, Object> p : db.rows("SELECT id, name, \"categoryId\" FROM \"Product\" WHERE"
                + " \"organizationId\" = ?", org)) {
            products.put((String) p.get("id"), p);
        }
        Map<String, String> categories = new HashMap<>();
        for (Map<String, Object> c : db.rows("SELECT id, name FROM \"ProductCategory\" WHERE \"organizationId\" = ?",
                org)) {
            categories.put((String) c.get("id"), DcDb.str(c.get("name")));
        }
        String recent = YearMonth.parse(months.getLast()).minusMonths(11).toString();
        Map<String, Map<String, BigDecimal>> qty = new HashMap<>();
        Map<String, Map<String, BigDecimal>> catSales = new HashMap<>();
        Map<String, BigDecimal> qtyRecent = new HashMap<>();
        Map<String, BigDecimal> salesRecent = new HashMap<>();
        for (ProductMonth r : rows) {
            BigDecimal q = r.soldQty().subtract(r.returnQty());
            qty.computeIfAbsent(r.productId(), k -> new HashMap<>()).merge(r.month(), q, BigDecimal::add);
            Map<String, Object> p = products.get(r.productId());
            String cat = p == null ? null : (String) p.get("categoryId");
            BigDecimal net = r.revenue().subtract(r.returns());
            if (cat != null) {
                catSales.computeIfAbsent(cat, k -> new HashMap<>()).merge(r.month(), net, BigDecimal::add);
            }
            if (r.month().compareTo(recent) >= 0) {
                qtyRecent.merge(r.productId(), q, BigDecimal::add);
                if (cat != null) {
                    salesRecent.merge(cat, net, BigDecimal::add);
                }
            }
        }
        qtyRecent.entrySet().stream().filter(e -> e.getValue().signum() > 0)
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(TOP_PRODUCTS).forEach(e -> {
                    Map<String, BigDecimal> by = qty.get(e.getKey());
                    Map<String, Object> p = products.get(e.getKey());
                    String name = p == null ? e.getKey() : DcDb.str(p.get("name"));
                    out.add(of("demand:" + e.getKey(), "Units — " + name, months,
                            m -> by.getOrDefault(m, BigDecimal.ZERO), true));
                });
        salesRecent.entrySet().stream().filter(e -> e.getValue().signum() > 0)
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(TOP_CATEGORIES).forEach(e -> {
                    Map<String, BigDecimal> by = catSales.get(e.getKey());
                    out.add(of("revenue:category:" + e.getKey(), "Sales — " + categories.getOrDefault(e.getKey(),
                            e.getKey()), months, m -> by.getOrDefault(m, BigDecimal.ZERO), true));
                });
    }

    /** A series over the months, leading months without activity dropped. */
    static Series of(String key, String label, List<String> months, Function<String, BigDecimal> value,
            boolean nonNegative) {
        List<String> ms = new ArrayList<>();
        List<BigDecimal> vs = new ArrayList<>();
        for (String m : months) {
            BigDecimal v = value.apply(m);
            v = v == null ? BigDecimal.ZERO : LedgerFacts.m(v);
            if (vs.isEmpty() && v.signum() == 0) {
                continue;
            }
            ms.add(m);
            vs.add(v);
        }
        return new Series(key, label, ms, vs, nonNegative);
    }

    /** The value of a series in one month, or null when the series does not cover it. */
    static BigDecimal valueAt(Series s, String month) {
        int i = s.months().indexOf(month);
        return i < 0 ? null : s.values().get(i);
    }

    static Comparator<Series> byKey() {
        return Comparator.comparing(Series::key);
    }
}
