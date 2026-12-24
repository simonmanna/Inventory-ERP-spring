package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.Aging;
import com.inventoryerp.decision.application.BusinessState.Balance;
import com.inventoryerp.decision.application.BusinessState.OpenItem;
import com.inventoryerp.decision.application.BusinessState.OpenSide;
import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.reporting.application.BudgetFigures;
import com.inventoryerp.reporting.application.LedgerAggregator;
import com.inventoryerp.reporting.application.LedgerAggregator.AccountInfo;
import com.inventoryerp.reporting.application.LedgerAggregator.Segment;
import com.inventoryerp.reporting.application.OpenItems;
import com.inventoryerp.reporting.application.ReportEngine;
import com.inventoryerp.reporting.application.StatementLayoutService;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.reporting.spi.ReportPeriod;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * The module's only reader of the books (DC-BASE-3): ledger balances through the reporting module's
 * {@link LedgerAggregator}, open items through {@link OpenItems}, budgets through {@link BudgetFigures}, all in a
 * {@link ReportEngine#readContext} with the caller's branch data scope. So every actual figure here is the figure of the
 * statements: posted and reversed entries, base currency, the company's time zone.
 */
@Component
class LedgerFacts {

    static final DateTimeFormatter YM = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final Set<String> STOCK_CATEGORIES = Set.of("inventory", "work_in_progress");

    private final ReportEngine engine;
    private final LedgerAggregator ledger;
    private final OpenItems openItems;
    private final BudgetFigures budgets;

    LedgerFacts(ReportEngine engine, LedgerAggregator ledger, OpenItems openItems, BudgetFigures budgets) {
        this.engine = engine;
        this.ledger = ledger;
        this.openItems = openItems;
        this.budgets = budgets;
    }

    /** A read context of the period, scoped to the caller's branches. */
    ReportContext context(LocalDate from, LocalDate to, List<String> branchIds) {
        return engine.readContext(from, to, branchIds);
    }

    Map<String, AccountInfo> accounts(String org) {
        return ledger.accounts(org);
    }

    /** month ({@code YYYY-MM}) → accountId → [debit, credit] over the context's period. */
    Map<String, Map<String, BigDecimal[]>> byMonth(ReportContext ctx) {
        return ledger.balancesBy(ctx, ctx.current(), Segment.MONTH);
    }

    /** branch id → accountId → [debit, credit] of one month. */
    Map<String, Map<String, BigDecimal[]>> byBranch(ReportContext ctx, LocalDate monthStart, LocalDate monthEnd) {
        return ledger.balancesBy(ctx, new ReportPeriod("M", "", monthStart, monthEnd), Segment.BRANCH);
    }

    /** accountId → [debit, credit] of everything up to and including {@code asOf}. */
    Map<String, BigDecimal[]> balancesAt(ReportContext ctx, LocalDate asOf) {
        return ledger.balances(ctx, new ReportPeriod("C", "", null, asOf));
    }

    /** accountId → budget [debit, credit] of the months of a period, empty without a budget. */
    Map<String, BigDecimal[]> budget(LocalDate from, LocalDate to, List<String> branchIds,
            Map<String, AccountInfo> accounts) {
        ReportContext ctx = engine.readContext(from, to, branchIds);
        return budgets.balances(ctx, accounts);
    }

    /** The budget a period would use, or null. */
    Map<String, Object> budgetOf(LocalDate from, LocalDate to, List<String> branchIds) {
        return budgets.budget(engine.readContext(from, to, branchIds));
    }

    /** Income statement of one set of balances in the statements' sections (DC-BASE-3). */
    static Pnl pnl(Map<String, BigDecimal[]> balances, Map<String, AccountInfo> accounts) {
        BigDecimal rev = BigDecimal.ZERO;
        BigDecimal contra = BigDecimal.ZERO;
        BigDecimal oi = BigDecimal.ZERO;
        BigDecimal cogs = BigDecimal.ZERO;
        BigDecimal opex = BigDecimal.ZERO;
        BigDecimal oe = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal[]> e : balances.entrySet()) {
            AccountInfo a = accounts.get(e.getKey());
            if (a == null || !StatementLayoutService.PL_SECTIONS.contains(a.section())) {
                continue;
            }
            BigDecimal income = e.getValue()[1].subtract(e.getValue()[0]);
            switch (a.section()) {
                case "revenue" -> rev = rev.add(income);
                case "contra_revenue" -> contra = contra.add(income);
                case "other_income" -> oi = oi.add(income);
                case "cogs" -> cogs = cogs.subtract(income);
                case "operating_expense" -> opex = opex.subtract(income);
                default -> oe = oe.subtract(income);
            }
        }
        BigDecimal netRev = rev.add(contra);
        BigDecimal gp = netRev.subtract(cogs);
        BigDecimal np = gp.add(oi).subtract(opex).subtract(oe);
        return new Pnl(m(rev), m(contra), m(netRev), m(oi), m(cogs), m(gp), m(opex), m(oe), m(np));
    }

    static Pnl emptyPnl() {
        BigDecimal z = m(BigDecimal.ZERO);
        return new Pnl(z, z, z, z, z, z, z, z, z);
    }

    /** Sum of the debit balances of accounts in the given categories, with the accounts that carry one. */
    static List<Balance> categoryBalances(Map<String, BigDecimal[]> balances, Map<String, AccountInfo> accounts,
            java.util.Collection<String> categories) {
        List<Balance> out = new ArrayList<>();
        for (Map.Entry<String, BigDecimal[]> e : balances.entrySet()) {
            AccountInfo a = accounts.get(e.getKey());
            if (a != null && categories.contains(a.category())) {
                BigDecimal v = e.getValue()[0].subtract(e.getValue()[1]);
                if (v.signum() != 0) {
                    out.add(new Balance(a.id(), a.code(), a.name(), m(v)));
                }
            }
        }
        out.sort(Comparator.comparing(Balance::code));
        return out;
    }

    static List<String> cashCategories() {
        return StatementLayoutService.CASH_CATEGORIES;
    }

    static Set<String> stockCategories() {
        return STOCK_CATEGORIES;
    }

    /** Open items of a side ({@code AR}, {@code AP}) at {@code asOf}, as the open-items report has them. */
    List<OpenItems.Item> openItems(ReportContext ctx, String side, LocalDate asOf) {
        return openItems.at(ctx, side, asOf);
    }

    /** Open items of one side ({@code AR} / {@code AP}) at {@code asOf}, aged by due date (DC-BASE-5). */
    OpenSide openSide(ReportContext ctx, String side, LocalDate asOf) {
        List<OpenItems.Item> items = openItems.at(ctx, side, asOf);
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal[] age = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        List<OpenItem> out = new ArrayList<>();
        for (OpenItems.Item i : items) {
            BigDecimal v = i.baseResidual() == null ? BigDecimal.ZERO : i.baseResidual();
            total = total.add(v);
            // OpenItems gives an ordinary document without a due date its own date; only a balance from other books
            // has none, and it is open but never overdue (ADR-S108)
            LocalDate due = i.dueDate();
            long late = due == null ? 0 : ChronoUnit.DAYS.between(due, asOf);
            int bucket = late <= 0 ? 0 : late <= 30 ? 1 : late <= 60 ? 2 : late <= 90 ? 3 : 4;
            age[bucket] = age[bucket].add(v);
            out.add(new OpenItem(i.id(), i.kind(), i.partnerId(), i.branchId(), i.issueDate(), i.dueDate(), m(v)));
        }
        out.sort(Comparator.comparing(OpenItem::id));
        return new OpenSide(m(total), new Aging(m(age[0]), m(age[1]), m(age[2]), m(age[3]), m(age[4])), out.size(),
                out);
    }

    /** Months {@code YYYY-MM} from the month of {@code from} to the month of {@code to}. */
    static List<String> months(LocalDate from, LocalDate to) {
        List<String> out = new ArrayList<>();
        for (LocalDate d = from.withDayOfMonth(1); !d.isAfter(to); d = d.plusMonths(1)) {
            out.add(YM.format(d));
        }
        return out;
    }

    static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    static <V> TreeMap<String, V> sorted() {
        return new TreeMap<>();
    }
}
