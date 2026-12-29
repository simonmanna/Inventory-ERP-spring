package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.accounting.application.LedgerQueries;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Profit and loss of the tills, for the POS reports: what the tills sold, what those goods cost, and what the company
 * spent in the same days. Sales and their cost come from the sales fact ({@link SalesReportFacts#tills}), so an item earns
 * here what it earns in the sales reports; the days are trading days (06:00 to 06:00), as in every other POS report.
 *
 * <p>ADR-S113: the same figures per price list, by the list that was in force when the sale was billed. A sale from
 * before that was kept, one without any list, and goods brought back without a receipt are in a row without a list; so
 * the lists add up to the total.
 *
 * <p>Expenses are those of the ledger, for the whole company: rent and wages belong to no till. They are answered only to
 * someone who may read the accounts and works at every branch, and without them there is no net profit to show. Cost of
 * sales accounts are left out (the goods are counted above). Stock that was found or taken over is booked as income, a
 * shop's whole opening stock too: that is no profit of the period, so it is named apart ({@code stockGains}) and not added.
 */
@Service
public class TillProfitReport {

    private static final int MAX_DAYS = 366;

    /** Most items listed; the totals cover all. */
    private static final int MAX_ITEMS = 2000;

    /** Stock documents that book what they add to stock as income. */
    private static final Set<String> STOCK_DOCUMENTS = Set.of("stock_adjustment", "direct_stock_in");

    private static final String SOLD = "f.type = 'sales_invoice'";

    private static final String MEASURES = "COALESCE(sum(f.revenue + f.discount) FILTER (WHERE " + SOLD + "), 0) AS gross,"
            + " COALESCE(sum(f.discount) FILTER (WHERE " + SOLD + "), 0) AS discounts,"
            + " COALESCE(-sum(f.revenue) FILTER (WHERE NOT " + SOLD + "), 0) AS returns,"
            + " COALESCE(sum(f.revenue), 0) AS net, COALESCE(sum(f.cost), 0) AS cost, COALESCE(sum(f.tax), 0) AS tax,"
            + " COALESCE(sum(f.\"baseQty\"), 0) AS quantity,"
            + " count(DISTINCT f.\"documentId\") FILTER (WHERE " + SOLD + ") AS sales, count(*) AS lines,"
            + " count(*) FILTER (WHERE NOT f.\"actualCost\") AS estimated";

    private final SalesDb db;
    private final SalesReportFacts facts;
    private final SalesAccess access;
    private final AccountResolverService accounts;

    public TillProfitReport(SalesDb db, SalesReportFacts facts, SalesAccess access, AccountResolverService accounts) {
        this.db = db;
        this.facts = facts;
        this.access = access;
        this.accounts = accounts;
    }

    /** The report for the days {@code fromDate} to {@code toDate}, by {@code groupBy} (day, week or month). */
    @Transactional(readOnly = true)
    public Map<String, Object> run(String fromDate, String toDate, String groupBy) {
        LocalDate from = SalesDb.date(fromDate);
        LocalDate to = SalesDb.date(toDate);
        if (from == null || to == null) {
            throw ApiException.badRequest("fromDate and toDate are required");
        }
        if (from.isAfter(to)) {
            throw ApiException.badRequest("fromDate must be on or before toDate");
        }
        if (ChronoUnit.DAYS.between(from, to) >= MAX_DAYS) {
            throw ApiException.badRequest("Report range cannot exceed " + MAX_DAYS + " days");
        }
        if (groupBy != null && !List.of("day", "week", "month").contains(groupBy)) {
            throw ApiException.badRequest("groupBy must be one of: day, week, month");
        }
        Bucket bucket = Bucket.of(groupBy, Bucket.DAY);
        var scope = access.scope();
        Filter f = Filter.of(from, to);
        f = scope.restricted() ? f.inScope(scope.branchIds()) : f;
        Filter before = f.previous();
        boolean books = !scope.restricted() && TenantContext.has(Permissions.REPORT__ACCOUNTING);

        db.forReports();
        Sales now = sales(f, bucket);
        Map<String, Object> earlier = one(before);
        Expenses spent = books ? expenses(from, to, bucket) : null;
        Expenses spentBefore = books ? expenses(before.from(), before.to(), bucket) : null;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fromDate", from);
        out.put("toDate", to);
        out.put("groupBy", bucket.id());
        out.put("currency", db.row("SELECT \"currencyCode\" AS c FROM \"Organization\" WHERE id = ?", org()).get("c"));
        out.put("totals", figures(now.total(), spent == null ? null : spent.net()));
        out.put("previous", Obj.of("fromDate", before.from(), "toDate", before.to(), "totals",
                figures(earlier, spentBefore == null ? null : spentBefore.net())));
        out.put("expenses", spent == null ? null : spent.describe());
        List<Map<String, Object>> periods = new ArrayList<>();
        for (String key : bucket.keys(from, to)) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("periodKey", key);
            p.putAll(figures(now.periods().getOrDefault(key, Map.of()), spent == null ? null
                    : spent.byPeriod().getOrDefault(key, BigDecimal.ZERO)));
            periods.add(p);
        }
        out.put("periods", periods);
        out.put("priceLists", now.priceLists());
        out.put("categories", now.categories());
        out.put("items", now.items().size() > MAX_ITEMS ? now.items().subList(0, MAX_ITEMS) : now.items());
        out.put("itemCount", now.items().size());
        return out;
    }

    // ------------------------------------------------------------------ sales

    private record Sales(Map<String, Object> total, Map<String, Map<String, Object>> periods,
            List<Map<String, Object>> priceLists, List<Map<String, Object>> categories,
            List<Map<String, Object>> items) {}

    /** The measures in all, by period, by price list, by category and by item, in one read of the fact. */
    private Sales sales(Filter f, Bucket bucket) {
        Sql s = facts.tills(f, "SELECT GROUPING(" + bucket.sql("f.date") + ", f.\"categoryId\", f.\"itemId\","
                + " f.\"pricelistId\") AS g, " + bucket.sql("f.date") + " AS period, f.\"categoryId\" AS category,"
                + " f.\"itemId\" AS item, f.\"pricelistId\" AS pricelist,"
                + " max(f.\"itemName\") AS name, max(f.\"categoryId\") AS \"itemCategory\", " + MEASURES)
                .add(" GROUP BY GROUPING SETS ((" + bucket.sql("f.date") + "), (f.\"categoryId\"), (f.\"itemId\"),"
                        + " (f.\"pricelistId\"), ())");
        Map<String, Object> total = Map.of();
        Map<String, Map<String, Object>> periods = new TreeMap<>();
        List<Map<String, Object>> priceLists = new ArrayList<>();
        List<Map<String, Object>> categories = new ArrayList<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : db.rows(s.toString(), s.params)) {
            // a bit per column, the period highest: set when the row is not split by it
            switch (dec(r.get("g")).intValue()) {
                case 0b0111 -> periods.put(str(r.get("period")), r);
                case 0b1011 -> categories.add(r);
                case 0b1101 -> items.add(r);
                case 0b1110 -> priceLists.add(r);
                default -> total = r;
            }
        }
        Map<String, String> names = facts.names(Dim.CATEGORY, categories.stream().map(r -> str(r.get("category"))).toList());
        Map<String, String> lists = new HashMap<>();
        db.rows("SELECT id, name FROM \"Pricelist\" WHERE \"organizationId\" = ?", org())
                .forEach(l -> lists.put(str(l.get("id")), str(l.get("name"))));
        return new Sales(total, periods,
                ranked(priceLists.stream().map(r -> named(r, "pricelistId", "pricelist",
                        lists.get(str(r.get("pricelist"))))).toList()),
                ranked(categories.stream().map(r -> named(r, "categoryId", "category",
                        names.get(str(r.get("category"))))).toList()),
                ranked(items.stream().map(r -> {
                    Map<String, Object> row = named(r, "itemId", "item", str(r.get("name")));
                    row.put("categoryName", names.get(str(r.get("itemCategory"))));
                    return row;
                }).toList()));
    }

    private Map<String, Object> one(Filter f) {
        Sql s = facts.tills(f, "SELECT " + MEASURES);
        return db.row(s.toString(), s.params.toArray());
    }

    private static Map<String, Object> named(Map<String, Object> r, String key, String from, String name) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(key, r.get(from));
        row.put("name", name);
        row.putAll(figures(r, null));
        List.of("expenses", "netProfit", "netMarginPercent").forEach(row::remove);
        return row;
    }

    private static List<Map<String, Object>> ranked(List<Map<String, Object>> rows) {
        return rows.stream().sorted(Comparator.comparing((Map<String, Object> r) -> dec(r.get("grossProfit"))).reversed()
                .thenComparing(r -> String.valueOf(r.get("name")))).toList();
    }

    /** The lines of the statement; {@code expenses} null when the caller may not know them. */
    private static Map<String, Object> figures(Map<String, Object> r, BigDecimal expenses) {
        BigDecimal net = dec(r.get("net"));
        BigDecimal cost = dec(r.get("cost"));
        BigDecimal gross = net.subtract(cost);
        BigDecimal profit = expenses == null ? null : gross.subtract(expenses);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("grossSales", money(dec(r.get("gross"))));
        out.put("discounts", money(dec(r.get("discounts"))));
        out.put("returns", money(dec(r.get("returns"))));
        out.put("netSales", money(net));
        out.put("tax", money(dec(r.get("tax"))));
        out.put("costOfSales", money(cost));
        out.put("grossProfit", money(gross));
        out.put("marginPercent", SalesReportKit.pct(gross, net));
        out.put("expenses", money(expenses));
        out.put("netProfit", money(profit));
        out.put("netMarginPercent", profit == null ? null : SalesReportKit.pct(profit, net));
        out.put("quantity", SalesReportKit.num(dec(r.get("quantity"))));
        out.put("sales", dec(r.get("sales")).longValue());
        out.put("lines", dec(r.get("lines")).longValue());
        out.put("estimatedLines", dec(r.get("estimated")).longValue());
        return out;
    }

    private static String money(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    // ------------------------------------------------------------------ expenses

    /** Expense and other income accounts with their amounts, and expenses less other income per period. */
    private record Expenses(List<Map<String, Object>> spent, BigDecimal total, List<Map<String, Object>> income,
            BigDecimal incomeTotal, BigDecimal stockGains, Map<String, BigDecimal> byPeriod) {

        BigDecimal net() {
            return total.subtract(incomeTotal);
        }

        Map<String, Object> describe() {
            return Obj.of("accounts", spent, "total", money(total), "otherIncome", income, "otherIncomeTotal",
                    money(incomeTotal), "stockGains", money(stockGains));
        }
    }

    private Expenses expenses(LocalDate from, LocalDate to, Bucket bucket) {
        List<Map<String, Object>> rows = db.rows("""
                SELECT l."accountId" AS account, to_char(company_day(e."postingDate"), 'YYYY-MM-DD') AS day,
                       COALESCE(o."sourceType", e."sourceType") AS source, sum(l."baseDebit" - l."baseCredit") AS net
                  FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                  LEFT JOIN "JournalEntry" o ON e."sourceType" = 'reversal' AND o.id = e."reversalOfId"
                 WHERE l."organizationId" = ? AND e.status::text IN ('posted', 'reversed')
                   AND company_between(e."postingDate", ?, ?)""" + LedgerQueries.CLOSING_FILTER + LedgerQueries.MOVEMENTS
                + " GROUP BY 1, 2, 3", org(), from, to.plusDays(1));
        Map<String, AccountMeta> meta = accounts.ledgerMeta(rows.stream().map(r -> str(r.get("account"))).distinct()
                .toList());
        Map<String, BigDecimal> spent = new LinkedHashMap<>();
        Map<String, BigDecimal> income = new LinkedHashMap<>();
        Map<String, BigDecimal> periods = new LinkedHashMap<>();
        BigDecimal stockGains = BigDecimal.ZERO;
        for (Map<String, Object> r : rows) {
            AccountMeta a = meta.get(str(r.get("account")));
            BigDecimal net = dec(r.get("net"));
            boolean earned = "other_income".equals(a.reportSection());
            if (!earned && !"operating_expense".equals(a.reportSection()) && !"other_expense".equals(a.reportSection())) {
                continue;
            }
            if (earned && STOCK_DOCUMENTS.contains(str(r.get("source")))) {
                stockGains = stockGains.subtract(net);
                continue;
            }
            (earned ? income : spent).merge(a.id(), earned ? net.negate() : net, BigDecimal::add);
            periods.merge(bucket.key(LocalDate.parse(str(r.get("day")))), net, BigDecimal::add);
        }
        return new Expenses(accounts(spent, meta), sum(spent), accounts(income, meta), sum(income), stockGains, periods);
    }

    private static BigDecimal sum(Map<String, BigDecimal> amounts) {
        return amounts.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** The accounts that did not come to nothing, the largest first. */
    private static List<Map<String, Object>> accounts(Map<String, BigDecimal> amounts, Map<String, AccountMeta> meta) {
        return amounts.entrySet().stream().filter(e -> e.getValue().setScale(2, RoundingMode.HALF_UP).signum() != 0)
                .sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(e -> Obj.of("accountId", e.getKey(), "code", meta.get(e.getKey()).code(), "name",
                        meta.get(e.getKey()).name(), "amount", money(e.getValue()))).toList();
    }
}
