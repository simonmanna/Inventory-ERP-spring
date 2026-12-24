package com.inventoryerp.accounting.application;

import static com.inventoryerp.accounting.application.PostingService.plain;

import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.accounting.application.AccountingCatalogs.ReportSectionDef;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Trial balance, account ledger, general ledger, P&amp;L, balance sheet and the direct-method cash-flow
 * statement (ports of {@code accounting-reporting}, {@code pnl-report}, {@code balance-sheet-report} and
 * {@code cash-flow-report} services). Snapshot-first where Nest is (served only when nothing balance-affecting
 * posted since), live otherwise.
 */
@Service
public class FinancialReportsService {

    private static final BigDecimal TB_EPSILON = new BigDecimal("0.0001");
    private static final BigDecimal BS_EPSILON = new BigDecimal("0.01");

    private final JdbcClient jdbc;
    private final LedgerQueries ledger;
    private final AccountResolverService accounts;

    public FinancialReportsService(JdbcClient jdbc, LedgerQueries ledger, AccountResolverService accounts) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.accounts = accounts;
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /** The organisation's zone: request dates are org-local days (ADR-S070). */
    private ZoneId zone() {
        return AccountingDay.zone(jdbc);
    }

    /** Latest snapshot ≤ asOf in {@code table}, served only when no balance-affecting line posted since. */
    private Instant findSnapshot(String table, boolean versioned, Instant asOf) {
        Instant snap = jdbc.sql("SELECT \"asOf\" FROM \"" + table + "\" WHERE \"organizationId\" = ? AND \"asOf\" <= ?"
                        + (versioned ? " AND \"schemaVersion\" >= 2" : "") + " ORDER BY \"asOf\" DESC LIMIT 1")
                .params(org(), FiscalPeriodControl.ts(asOf))
                .query((rs, n) -> rs.getTimestamp(1).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC))
                .optional().orElse(null);
        if (snap == null) {
            return null;
        }
        return ledger.linesBetween(org(), snap, asOf) > 0 ? null : snap;
    }

    // ------------------------------------------------------------------ trial balance / ledgers

    @Transactional(readOnly = true)
    public Map<String, Object> trialBalance(String from, String to) {
        return trialBalance(from, to, null);
    }

    /**
     * Trial balance. {@code view = pre_closing} leaves out the period / fiscal-year closing entries (P&L accounts keep
     * their period activity); default / {@code post_closing} includes them. Snapshots are cumulative, so they answer
     * only an open-ended post-closing request (ACC-1, B10).
     *
     * <p>With {@code from} the rows are what happened in the period. Old balances entered in it (ADR-S108) are not:
     * they come apart in {@code oldBalances}, only when there are any.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> trialBalance(String from, String to, String view) {
        boolean preClosing = "pre_closing".equals(view);
        boolean ranged = from != null && !from.isEmpty();
        Instant asOf = to != null && !to.isEmpty() ? LedgerQueries.dateEnd(to, zone()) : Instant.now();
        Instant snap = preClosing || ranged ? null : findSnapshot("ReportTrialBalanceSnapshot", true, asOf);
        if (snap != null) {
            BigDecimal td = BigDecimal.ZERO;
            BigDecimal tc = BigDecimal.ZERO;
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT * FROM \"ReportTrialBalanceSnapshot\" WHERE \"organizationId\" = ?"
                    + " AND \"asOf\" = ? ORDER BY \"accountCode\" ASC").params(org(), FiscalPeriodControl.ts(snap)))) {
                td = td.add(SqlRows.dec(r, "debit"));
                tc = tc.add(SqlRows.dec(r, "credit"));
                rows.add(body("accountId", r.get("accountId"), "code", r.get("accountCode"), "name", r.get("accountName"),
                        "categoryKey", r.get("accountCategoryKey"), "classification", r.get("classification"),
                        "normalBalance", r.get("normalBalance"), "accountType", r.get("accountType"),
                        "debit", plain(SqlRows.dec(r, "debit")), "credit", plain(SqlRows.dec(r, "credit")),
                        "balance", plain(SqlRows.dec(r, "balance"))));
            }
            return body("rows", rows, "totals", body("debit", plain(td), "credit", plain(tc)),
                    "balanced", td.subtract(tc).abs().compareTo(TB_EPSILON) <= 0, "source", "snapshot", "asOf", snap);
        }
        Map<String, Object> out = trialRows(ledger.balances(org(), LedgerQueries.date(from, zone()),
                LedgerQueries.dateEnd(to, zone()), null, preClosing));
        out.put("source", "live");
        if (ranged) {
            Map<String, BigDecimal[]> old = ledger.oldBalances(org(), LedgerQueries.date(from, zone()),
                    LedgerQueries.dateEnd(to, zone()));
            if (!old.isEmpty()) {
                out.put("oldBalances", trialRows(old));
            }
        }
        if (view != null) {
            out.put("view", preClosing ? "pre_closing" : "post_closing");
        }
        return out;
    }

    /** {@code rows}, {@code totals} and {@code balanced} of a trial balance. */
    private Map<String, Object> trialRows(Map<String, BigDecimal[]> grouped) {
        Map<String, AccountMeta> meta = accounts.ledgerMeta(grouped.keySet());
        BigDecimal td = BigDecimal.ZERO;
        BigDecimal tc = BigDecimal.ZERO;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, BigDecimal[]> g : grouped.entrySet()) {
            AccountMeta a = meta.get(g.getKey());
            BigDecimal d = g.getValue()[0];
            BigDecimal c = g.getValue()[1];
            td = td.add(d);
            tc = tc.add(c);
            rows.add(body("accountId", g.getKey(), "code", a == null ? "" : a.code(), "name", a == null ? "" : a.name(),
                    "categoryKey", a == null ? null : a.categoryKey(), "classification", a == null ? null : a.classification(),
                    "normalBalance", a == null ? "debit" : a.normalBalance(), "sortOrder", a == null ? 0 : a.sortOrder(),
                    "debit", plain(d), "credit", plain(c), "balance", plain(d.subtract(c))));
        }
        rows.sort(Comparator.<Map<String, Object>>comparingInt(r -> (Integer) r.get("sortOrder"))
                .thenComparing(r -> (String) r.get("code"), AccountResolverService::localeCompare));
        return body("rows", rows, "totals", body("debit", plain(td), "credit", plain(tc)),
                "balanced", td.subtract(tc).abs().compareTo(TB_EPSILON) <= 0);
    }

    private String rangeSql(Map<String, Object> params, String from, String to) {
        StringBuilder sql = new StringBuilder();
        ZoneId zone = zone();
        Instant f = LedgerQueries.date(from, zone);
        Instant t = LedgerQueries.dateEnd(to, zone);
        if (f != null) {
            sql.append(" AND e.\"postingDate\" >= :from");
            params.put("from", FiscalPeriodControl.ts(f));
        }
        if (t != null) {
            sql.append(" AND e.\"postingDate\" <= :to");
            params.put("to", FiscalPeriodControl.ts(t));
        }
        return sql.toString();
    }

    private JdbcClient.StatementSpec spec(String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec s = jdbc.sql(sql);
        for (Map.Entry<String, Object> p : params.entrySet()) {
            s = s.param(p.getKey(), p.getValue());
        }
        return s;
    }

    /** Lines an unpaged account ledger may return (Wave C, C6); past it the caller narrows the range or pages. */
    public static final int ACCOUNT_LEDGER_UNPAGED_MAX = 20_000;

    /** Largest page of the account ledger (Wave C, C6). */
    public static final int ACCOUNT_LEDGER_PAGE_MAX = 1_000;

    @Transactional(readOnly = true)
    public Map<String, Object> accountLedger(String accountId, String from, String to) {
        return accountLedger(accountId, from, to, null, null);
    }

    /**
     * One account's posted lines with a running balance. Wave C (C6): optionally paged ({@code page} from 1,
     * {@code pageSize} up to {@value #ACCOUNT_LEDGER_PAGE_MAX}); the running balance of a page starts from everything
     * before it, and {@code closingBalance} is always the balance at the end of the range. An unpaged request over
     * {@value #ACCOUNT_LEDGER_UNPAGED_MAX} lines is refused instead of loading them all.
     *
     * <p>Old balances entered in the range (ADR-S108) are no lines of it: they are part of {@code openingBalance}, and
     * {@code oldBalances} says how much of it, only when there are any.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> accountLedger(String accountId, String from, String to, Integer page, Integer pageSize) {
        Map<String, Object> account = SqlRows.one(jdbc.sql("SELECT * FROM \"Account\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(accountId, org()));
        if (page != null && page < 1) {
            throw ApiException.badRequest("page must not be less than 1");
        }
        if (pageSize != null && (pageSize < 1 || pageSize > ACCOUNT_LEDGER_PAGE_MAX)) {
            throw ApiException.badRequest("pageSize must be between 1 and " + ACCOUNT_LEDGER_PAGE_MAX);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("org", org());
        params.put("acct", accountId);
        String range = rangeSql(params, from, to);
        // the running balance starts from everything before `from` (review 2026-11-15, R-12)
        BigDecimal opening = BigDecimal.ZERO;
        Instant start = LedgerQueries.date(from, zone());
        if (start != null) {
            opening = jdbc.sql("SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                    + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ? AND l.\"accountId\" = ?"
                    + " AND e.status::text IN ('posted', 'reversed') AND e.\"postingDate\" < ?")
                    .params(org(), accountId, FiscalPeriodControl.ts(start)).query(BigDecimal.class).single();
        }
        BigDecimal[] old = ledger.oldBalances(org(), start, LedgerQueries.dateEnd(to, zone())).get(accountId);
        if (old != null) {
            opening = opening.add(old[0]).subtract(old[1]);
        }
        String inRange = " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\""
                + " WHERE l.\"organizationId\" = :org AND l.\"accountId\" = :acct AND e.status::text IN ('posted', 'reversed')"
                + LedgerQueries.MOVEMENTS + range;
        // a stable order, so pages neither repeat nor skip lines posted on the same instant
        String order = " ORDER BY e.\"postingDate\" ASC, e.\"entryNumber\" ASC, l.\"lineNumber\" ASC, l.id ASC";
        boolean paged = page != null || pageSize != null;
        int size = pageSize == null ? 200 : pageSize;
        int pageNo = page == null ? 1 : page;
        long offset = paged ? (long) (pageNo - 1) * size : 0;
        String lineCols = "l.id, l.\"journalEntryId\", e.\"postingDate\", e.\"entryNumber\", l.description, l.\"baseDebit\","
                + " l.\"baseCredit\"";
        List<Map<String, Object>> lines = List.of();
        Map<String, Object> totals = null;
        BigDecimal before = BigDecimal.ZERO;
        if (paged) {
            // Wave D (D7): one pass gives the page, the totals of the range and the balance the page starts from.
            // Before, the count, the sum of everything before the page and the page were three scans of the range,
            // which made a late page of a busy account slow (GlVolumePerfIT).
            Map<String, Object> pageParams = new LinkedHashMap<>(params);
            pageParams.put("off", offset);
            pageParams.put("upto", offset + size);
            String over = " OVER (" + order.trim() + ")";
            lines = SqlRows.list(spec("SELECT * FROM (SELECT " + lineCols + ", count(*) OVER () AS n,"
                    + " sum(l.\"baseDebit\" - l.\"baseCredit\") OVER () AS net, sum(l.\"baseDebit\" - l.\"baseCredit\")"
                    + " OVER (" + order.trim() + " ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS before,"
                    + " row_number()" + over + " AS rn" + inRange + ") x WHERE rn > :off AND rn <= :upto ORDER BY rn",
                    pageParams));
            if (!lines.isEmpty()) {
                totals = lines.getFirst();
                before = lines.getFirst().get("before") == null ? BigDecimal.ZERO : SqlRows.dec(lines.getFirst(), "before");
            }
        }
        if (totals == null) {
            // unpaged, or a page past the last line: the totals of the range on their own
            totals = SqlRows.one(spec("SELECT count(*) AS n, coalesce(sum(l.\"baseDebit\" -"
                    + " l.\"baseCredit\"), 0) AS net" + inRange, params));
            if (offset > 0) {
                before = SqlRows.dec(totals, "net"); // every line of the range is before such a page
            }
        }
        long total = ((Number) totals.get("n")).longValue();
        BigDecimal closing = opening.add(SqlRows.dec(totals, "net"));
        if (!paged) {
            if (total > ACCOUNT_LEDGER_UNPAGED_MAX) {
                throw ApiException.badRequest("This account has " + total + " ledger lines in the range: narrow the date"
                        + " range or page through it (page, pageSize)");
            }
            lines = SqlRows.list(spec("SELECT " + lineCols + inRange + order, params));
        }
        BigDecimal pageOpening = opening.add(before);
        BigDecimal running = pageOpening;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            running = running.add(SqlRows.dec(l, "baseDebit")).subtract(SqlRows.dec(l, "baseCredit"));
            rows.add(body("id", l.get("id"), "journalEntryId", l.get("journalEntryId"), "date", l.get("postingDate"),
                    "entryNumber", l.get("entryNumber"), "description", l.get("description"),
                    "debit", plain(SqlRows.dec(l, "baseDebit")), "credit", plain(SqlRows.dec(l, "baseCredit")),
                    "balance", plain(running)));
        }
        AccountMeta meta = account == null ? null : accounts.meta(java.util.Set.of(accountId)).get(accountId);
        Map<String, Object> out = body("account", account, "normalBalance", meta == null ? "debit" : meta.normalBalance(),
                "openingBalance", plain(opening), "lines", rows, "closingBalance", plain(closing));
        if (old != null) {
            out.put("oldBalances", plain(old[0].subtract(old[1])));
        }
        if (paged) {
            out.put("page", pageNo);
            out.put("pageSize", size);
            out.put("total", total);
            out.put("pageOpeningBalance", plain(pageOpening));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> generalLedger(String from, String to, int page, int pageSize) {
        return generalLedger(from, to, page, pageSize, null);
    }

    /** General ledger lines, optionally of one account (filtered in SQL, so totals and paging cover every line). */
    @Transactional(readOnly = true)
    public Map<String, Object> generalLedger(String from, String to, int page, int pageSize, String accountId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("org", org());
        String account = "";
        if (accountId != null && !accountId.isBlank()) {
            account = " AND l.\"accountId\" = :acct";
            params.put("acct", accountId);
        }
        String base = " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\""
                + " JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE l.\"organizationId\" = :org"
                + " AND e.status::text IN ('posted', 'reversed')" + account + rangeSql(params, from, to);
        long total = spec("SELECT count(*)" + base, params).query(Long.class).single();
        Map<String, Object> pageParams = new LinkedHashMap<>(params);
        pageParams.put("lim", pageSize);
        pageParams.put("off", (page - 1) * pageSize);
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> l : SqlRows.list(spec("SELECT l.id, l.\"journalEntryId\", e.\"postingDate\", e.\"entryNumber\", a.code, a.name, l.description,"
                + " l.\"baseDebit\", l.\"baseCredit\"" + base + " ORDER BY e.\"postingDate\" ASC, l.\"lineNumber\" ASC"
                + " LIMIT :lim OFFSET :off", pageParams))) {
            data.add(body("id", l.get("id"), "journalEntryId", l.get("journalEntryId"), "date", l.get("postingDate"),
                    "entryNumber", l.get("entryNumber"), "accountCode", l.get("code"), "accountName", l.get("name"), "description", l.get("description"),
                    "debit", plain(SqlRows.dec(l, "baseDebit")), "credit", plain(SqlRows.dec(l, "baseCredit"))));
        }
        return body("data", data, "meta", body("page", page, "pageSize", pageSize, "total", total,
                "totalPages", Math.max(1, (long) Math.ceil(total / (double) pageSize))));
    }

    // ------------------------------------------------------------------ P&L

    /** The sections of a profit and loss in base currency. */
    record Pnl(BigDecimal revenue, BigDecimal contra, BigDecimal cogs, BigDecimal expense, BigDecimal otherIncome,
            BigDecimal otherExpense) {

        BigDecimal netRevenue() {
            return revenue.subtract(contra);
        }

        BigDecimal gross() {
            return netRevenue().subtract(cogs);
        }

        BigDecimal operating() {
            return gross().subtract(expense);
        }

        BigDecimal net() {
            return operating().add(otherIncome).subtract(otherExpense);
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> pnl(String from, String to) {
        Pnl p = sections(from, to);
        return body("revenue", plain(p.revenue()), "contraRevenue", plain(p.contra()), "netRevenue", plain(p.netRevenue()),
                "cogs", plain(p.cogs()), "grossProfit", plain(p.gross()), "expense", plain(p.expense()), "otherIncome",
                plain(p.otherIncome()), "otherExpense", plain(p.otherExpense()), "operatingProfit", plain(p.operating()),
                "netProfit", plain(p.net()), "source", "live");
    }

    /** {@link #pnl} as numbers, for the performance module too. */
    Pnl sections(String from, String to) {
        // ACC-1 (B1, B10): always from the ledger. The cumulative snapshot cannot answer a date range and carries no
        // other income / expense; closing entries are left out so a closed period still reports its result.
        Map<String, BigDecimal[]> grouped = ledger.balances(org(), LedgerQueries.date(from, zone()), LedgerQueries.dateEnd(to, zone()), null,
                true);
        Map<String, AccountMeta> meta = accounts.ledgerMeta(grouped.keySet());
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal contra = BigDecimal.ZERO;
        BigDecimal cogs = BigDecimal.ZERO;
        BigDecimal expense = BigDecimal.ZERO;
        BigDecimal otherIncome = BigDecimal.ZERO;
        BigDecimal otherExpense = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal[]> g : grouped.entrySet()) {
            AccountMeta a = meta.get(g.getKey());
            if (a == null) {
                continue;
            }
            BigDecimal v = AccountClassification.displayBalance(g.getValue()[0].subtract(g.getValue()[1]), a.normalBalance());
            switch (String.valueOf(a.reportSection())) {
                case "revenue" -> revenue = revenue.add(v);
                case "contra_revenue" -> contra = contra.add(v);
                case "cogs" -> cogs = cogs.add(v);
                case "operating_expense" -> expense = expense.add(v);
                case "other_income" -> otherIncome = otherIncome.add(v);
                case "other_expense" -> otherExpense = otherExpense.add(v);
                default -> { }
            }
        }
        return new Pnl(revenue, contra, cogs, expense, otherIncome, otherExpense);
    }

    // ------------------------------------------------------------------ balance sheet

    private static final class Totals {
        BigDecimal assets = BigDecimal.ZERO;
        BigDecimal liabilities = BigDecimal.ZERO;
        BigDecimal equity = BigDecimal.ZERO;
        BigDecimal earnings = BigDecimal.ZERO;

        void accumulate(String section, BigDecimal value) {
            String side = AccountClassification.balanceSheetSideOf(section);
            if ("asset".equals(side)) {
                assets = assets.add(value);
                return;
            }
            if ("liability".equals(side)) {
                liabilities = liabilities.add(value);
                return;
            }
            if ("equity".equals(side)) {
                equity = equity.add(value);
                return;
            }
            switch (String.valueOf(section)) {
                case "revenue", "other_income" -> earnings = earnings.add(value);
                case "contra_revenue", "cogs", "operating_expense", "other_expense" -> earnings = earnings.subtract(value);
                default -> { }
            }
        }
    }

    private Map<String, Object> summary(String asOf, Totals t, String source) {
        BigDecimal le = t.liabilities.add(t.equity).add(t.earnings);
        return body("asOf", asOf, "totalAssets", plain(t.assets), "totalLiabilities", plain(t.liabilities),
                "totalEquity", plain(t.equity), "currentYearEarnings", plain(t.earnings), "totalLiabilitiesAndEquity", plain(le),
                "balanced", t.assets.subtract(le).abs().compareTo(BS_EPSILON) <= 0, "source", source,
                "totals", body("assets", plain(t.assets), "liabilities", plain(t.liabilities), "equity", plain(t.equity),
                        "liabilitiesAndEquity", plain(le)));
    }

    /** B5: was a 500 ("Invalid Date", as Nest); a missing or invalid date is the caller's mistake (400). */
    private Instant balanceSheetAsOf(String asOf) {
        if (asOf == null || asOf.isBlank()) {
            throw ApiException.badRequest("asOf is required (YYYY-MM-DD)");
        }
        java.time.ZoneId zone = zone();
        Instant requested;
        try {
            requested = LedgerQueries.dateEnd(asOf, zone);
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            requested = null;
        }
        if (requested == null) {
            throw ApiException.badRequest("asOf must be a valid date (YYYY-MM-DD)");
        }
        return requested;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> balanceSheet(String asOf) {
        Instant requested = balanceSheetAsOf(asOf);
        Instant snap = findSnapshot("ReportBalanceSheetSnapshot", true, requested);
        if (snap != null) {
            Totals totals = new Totals();
            for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT \"reportSection\", \"normalBalance\", balance FROM"
                    + " \"ReportBalanceSheetSnapshot\" WHERE \"organizationId\" = ? AND \"asOf\" = ? ORDER BY \"accountCode\" ASC")
                    .params(org(), FiscalPeriodControl.ts(snap)))) {
                // Snapshot rows hold the display balance (normal direction); recover the ledger net first.
                String normal = (String) r.get("normalBalance");
                BigDecimal net = AccountClassification.displayBalance(SqlRows.dec(r, "balance"), normal);
                totals.accumulate((String) r.get("reportSection"),
                        AccountClassification.balanceSheetBalance(net, (String) r.get("reportSection"), normal));
            }
            return summary(asOf, totals, "snapshot");
        }
        return summary(asOf, aggregate(requested, null), "live");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> balanceSheetDetailed(String asOf) {
        Instant requested = balanceSheetAsOf(asOf);
        Map<String, List<Map<String, Object>>> rowsBySection = new LinkedHashMap<>();
        Totals totals = aggregate(requested, rowsBySection);
        List<Map<String, Object>> sections = new ArrayList<>();
        for (ReportSectionDef def : AccountClassification.BALANCE_SHEET_SECTIONS) {
            List<Map<String, Object>> rows = rowsBySection.getOrDefault(def.key(), List.of());
            BigDecimal subtotal = BigDecimal.ZERO;
            for (Map<String, Object> r : rows) {
                subtotal = subtotal.add(new BigDecimal((String) r.get("balance")));
            }
            sections.add(body("key", def.key(), "label", def.label(), "type", def.side(), "rows", rows, "subtotal", plain(subtotal)));
        }
        Map<String, Object> out = summary(asOf, totals, "live");
        out.put("sections", sections);
        return out;
    }

    private Totals aggregate(Instant asOf, Map<String, List<Map<String, Object>>> rowsBySection) {
        Map<String, BigDecimal[]> grouped = ledger.balances(org(), null, asOf, null);
        Map<String, AccountMeta> meta = accounts.ledgerMeta(grouped.keySet());
        Totals totals = new Totals();
        for (Map.Entry<String, BigDecimal[]> g : grouped.entrySet()) {
            AccountMeta a = meta.get(g.getKey());
            // ACC-1 (B10): an inactive account that still carries a balance stays on the balance sheet.
            if (a == null) {
                continue;
            }
            BigDecimal display = AccountClassification.balanceSheetBalance(g.getValue()[0].subtract(g.getValue()[1]),
                    a.reportSection(), a.normalBalance());
            totals.accumulate(a.reportSection(), display);
            if (rowsBySection != null && AccountClassification.balanceSheetSideOf(a.reportSection()) != null) {
                rowsBySection.computeIfAbsent(a.reportSection(), k -> new ArrayList<>()).add(body("accountId", a.id(),
                        "code", a.code(), "name", a.name(), "balance", plain(display), "sortOrder", a.sortOrder()));
            }
        }
        if (rowsBySection != null) {
            for (List<Map<String, Object>> list : rowsBySection.values()) {
                list.sort(Comparator.<Map<String, Object>>comparingInt(r -> (Integer) r.get("sortOrder"))
                        .thenComparing(r -> (String) r.get("code"), AccountResolverService::localeCompare));
            }
        }
        return totals;
    }

    // ------------------------------------------------------------------ cash-flow statement

    /**
     * Direct-method cash flow (IAS 7). Per entry touching a cash account, its net cash movement (cash debits − cash
     * credits, so transfers between cash accounts net out) is allocated only across the entry's opposite-side non-cash
     * lines — cash in against the credit lines, cash out against the debit lines — in proportion to their amounts, and
     * each share is classified by that counter account's cash-flow class (review R10: sharing it across every non-cash
     * line let non-cash legs of a multi-line entry shift amounts between sections). Revaluation of cash balances
     * ({@code fx_revaluation} entries and their reversals) is not a cash flow: it is reported as
     * {@code effectOfExchangeRateChanges}, and {@code reconciled} proves opening + net cash flow + that effect = the
     * ledger's closing cash. Money that was there already at the cut-off date and was entered in the period (ADR-S108)
     * is no cash flow either: it is part of {@code openingCash}, and {@code oldBalances} says how much of it.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> cashFlow(String fromRaw, String toRaw) {
        ZoneId zone = zone();
        Instant from = parseDate(fromRaw, "from", false, zone);
        Instant to = parseDate(toRaw, "to", true, zone);
        if (from != null && to != null && from.isAfter(to)) {
            throw ApiException.badRequest("`from` must be on or before `to`");
        }
        Set<String> cash = new HashSet<>(accounts.cashEquivalentIds());
        if (cash.isEmpty()) {
            return body("from", fromRaw, "to", toRaw, "openingCash", "0", "operating", "0", "investing", "0", "financing", "0",
                    "netCashFlow", "0", "effectOfExchangeRateChanges", "0", "closingCash", "0", "actualClosingCash", "0",
                    "reconciled", true);
        }
        BigDecimal old = ledger.oldBalances(org(), from, to).entrySet().stream().filter(b -> cash.contains(b.getKey()))
                .map(b -> b.getValue()[0].subtract(b.getValue()[1])).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal opening = (from == null ? BigDecimal.ZERO : sumCash(cash, null, from)).add(old);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("org", org());
        params.put("cash", cash);
        StringBuilder period = new StringBuilder(LedgerQueries.MOVEMENTS);
        if (from != null) {
            period.append(" AND e.\"postingDate\" >= :from");
            params.put("from", FiscalPeriodControl.ts(from));
        }
        if (to != null) {
            period.append(" AND e.\"postingDate\" <= :to");
            params.put("to", FiscalPeriodControl.ts(to));
        }
        List<Map<String, Object>> lines = SqlRows.list(spec("SELECT l.\"journalEntryId\", l.\"accountId\", l.\"baseDebit\","
                + " l.\"baseCredit\", (coalesce(x.\"sourceType\", '') = 'fx_revaluation' OR EXISTS (SELECT 1 FROM"
                + " \"JournalEntry\" o WHERE o.id = x.\"reversalOfId\" AND o.\"sourceType\" = 'fx_revaluation')) AS fx"
                + " FROM \"JournalLine\" l JOIN \"JournalEntry\" x ON x.id = l.\"journalEntryId\""
                + " WHERE l.\"journalEntryId\" IN (SELECT DISTINCT cl.\"journalEntryId\" FROM \"JournalLine\" cl JOIN \"JournalEntry\" e"
                + " ON e.id = cl.\"journalEntryId\" WHERE cl.\"organizationId\" = :org AND cl.\"accountId\" IN (:cash)"
                + " AND e.status::text IN ('posted', 'reversed')" + period + ")", params));
        Set<String> ids = new HashSet<>();
        Map<String, List<Map<String, Object>>> byEntry = new LinkedHashMap<>();
        for (Map<String, Object> l : lines) {
            ids.add((String) l.get("accountId"));
            byEntry.computeIfAbsent((String) l.get("journalEntryId"), k -> new ArrayList<>()).add(l);
        }
        Map<String, AccountMeta> meta = accounts.ledgerMeta(ids);
        Map<String, BigDecimal> sections = new LinkedHashMap<>();
        BigDecimal fxEffect = BigDecimal.ZERO;
        for (List<Map<String, Object>> entry : byEntry.values()) {
            BigDecimal cashNet = BigDecimal.ZERO;
            for (Map<String, Object> l : entry) {
                if (cash.contains((String) l.get("accountId"))) {
                    cashNet = cashNet.add(SqlRows.dec(l, "baseDebit")).subtract(SqlRows.dec(l, "baseCredit"));
                }
            }
            if (cashNet.signum() == 0) {
                continue;
            }
            if (Boolean.TRUE.equals(entry.get(0).get("fx"))) {
                fxEffect = fxEffect.add(cashNet);
                continue;
            }
            allocateCash(cashNet, entry, cash, meta, sections);
        }
        BigDecimal operating = sections.getOrDefault("operating", BigDecimal.ZERO);
        BigDecimal investing = sections.getOrDefault("investing", BigDecimal.ZERO);
        BigDecimal financing = sections.getOrDefault("financing", BigDecimal.ZERO);
        BigDecimal net = operating.add(investing).add(financing);
        BigDecimal closing = opening.add(net).add(fxEffect);
        BigDecimal actual = sumCash(cash, to, null);
        Map<String, Object> out = body("from", fromRaw, "to", toRaw, "openingCash", plain(opening), "operating",
                plain(operating),
                "investing", plain(investing), "financing", plain(financing), "netCashFlow", plain(net),
                "effectOfExchangeRateChanges", plain(fxEffect), "closingCash", plain(closing),
                "actualClosingCash", plain(actual),
                "reconciled", closing.subtract(actual).abs().compareTo(new BigDecimal("0.01")) <= 0);
        if (old.signum() != 0) {
            out.put("oldBalances", plain(old));
        }
        return out;
    }

    /**
     * Spreads one entry's net cash movement over its opposite-side non-cash lines (credit lines for cash in, debit
     * lines for cash out) in proportion to their amounts, by each counter account's cash-flow section; the last share
     * takes the rounding remainder so the entry's shares sum exactly to its cash movement.
     */
    static void allocateCash(BigDecimal cashNet, List<Map<String, Object>> entry, Set<String> cash,
            Map<String, AccountMeta> meta, Map<String, BigDecimal> sections) {
        boolean inflow = cashNet.signum() > 0;
        List<Map<String, Object>> counter = new ArrayList<>();
        List<BigDecimal> weights = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> l : entry) {
            if (cash.contains((String) l.get("accountId"))) {
                continue;
            }
            BigDecimal side = inflow ? SqlRows.dec(l, "baseCredit").subtract(SqlRows.dec(l, "baseDebit"))
                    : SqlRows.dec(l, "baseDebit").subtract(SqlRows.dec(l, "baseCredit"));
            if (side.signum() > 0) {
                counter.add(l);
                weights.add(side);
                total = total.add(side);
            }
        }
        if (counter.isEmpty()) {
            // an unbalanced or cash-only remainder (cannot happen on a balanced entry): keep it visible in operating
            sections.merge("operating", cashNet, BigDecimal::add);
            return;
        }
        BigDecimal left = cashNet;
        for (int k = 0; k < counter.size(); k++) {
            BigDecimal share = k == counter.size() - 1 ? left
                    : cashNet.multiply(weights.get(k)).divide(total, 6, java.math.RoundingMode.HALF_UP);
            left = left.subtract(share);
            AccountMeta a = meta.get((String) counter.get(k).get("accountId"));
            String section = a == null ? "operating"
                    : AccountClassification.cashFlowSectionOf(a.classification(), a.cashFlowClass());
            sections.merge(switch (section) {
                case "operating", "investing" -> section;
                default -> "financing";
            }, share, BigDecimal::add);
        }
    }

    private BigDecimal sumCash(Set<String> cash, Instant upTo, Instant before) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("org", org());
        params.put("cash", cash);
        StringBuilder sql = new StringBuilder("SELECT coalesce(sum(l.\"baseDebit\"), 0) - coalesce(sum(l.\"baseCredit\"), 0)"
                + " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = :org"
                + " AND l.\"accountId\" IN (:cash) AND e.status::text IN ('posted', 'reversed')");
        if (upTo != null) {
            sql.append(" AND e.\"postingDate\" <= :upTo");
            params.put("upTo", FiscalPeriodControl.ts(upTo));
        }
        if (before != null) {
            sql.append(" AND e.\"postingDate\" < :before");
            params.put("before", FiscalPeriodControl.ts(before));
        }
        return spec(sql.toString(), params).query(BigDecimal.class).single();
    }

    /** A bare date is an org-local day (its first instant, or its last with {@code endOfDay}); ISO taken as-is. */
    private static Instant parseDate(String value, String label, boolean endOfDay, ZoneId zone) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        Instant d = AccountingDay.parse(value, zone);
        if (d == null) {
            throw ApiException.badRequest("Invalid `" + label + "` date: " + value);
        }
        if (endOfDay && AccountingDay.isDateOnly(value)) {
            d = AccountingDay.endInclusive(java.time.LocalDate.parse(value.trim()), zone);
        }
        return d;
    }
}
