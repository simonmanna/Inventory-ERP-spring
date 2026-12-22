package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * The frozen input of every Decision Center calculation (DC-BASE-2, extension point 1 of ADR-S107): one typed picture
 * of the company at {@link #asOf}, built by {@link BaselineService} from the ledger and open items. Engines read this,
 * never the tables. Amounts are base currency. Maps are sorted so the canonical text, and with it the hash, depends
 * only on the content ({@link DcHash}).
 *
 * <p>Schema version 1. A change of shape raises {@link #SCHEMA_VERSION}; old snapshots keep the version they were
 * written with.
 *
 * @param months the months of the history, {@code YYYY-MM} ascending; the last one is the month of {@code asOf} and
 *     may be partial
 * @param pnl month → company income statement
 * @param pnlByBranch branch id (empty = no branch on the entry) → month → income statement
 * @param accounts every income-statement account with a movement, with its cost class (DC-COST-1)
 */
public record BusinessState(int schemaVersion, LocalDate asOf, String zone, String currency, List<String> branchScope,
        List<String> months, Map<String, Pnl> pnl, Map<String, Map<String, Pnl>> pnlByBranch, List<Branch> branches,
        List<AccountLine> accounts, Cash cash, OpenSide receivables, OpenSide payables, Stock stock, Ledger ledger) {

    /** A state without ledger balances (tests and pure engines that do not need them). */
    public BusinessState(int schemaVersion, LocalDate asOf, String zone, String currency, List<String> branchScope,
            List<String> months, Map<String, Pnl> pnl, Map<String, Map<String, Pnl>> pnlByBranch, List<Branch> branches,
            List<AccountLine> accounts, Cash cash, OpenSide receivables, OpenSide payables, Stock stock) {
        this(schemaVersion, asOf, zone, currency, branchScope, months, pnl, pnlByBranch, branches, accounts, cash,
                receivables, payables, stock, null);
    }

    public static final int SCHEMA_VERSION = 1;

    /**
     * One month's income statement in the sections of the statements (DC-BASE-3). Income is credit − debit, costs are
     * debit − credit, so a normal month has positive numbers; {@code contraRevenue} (returns, discounts) is income and
     * normally negative. {@code netProfit} equals the income-statement accounts in the ledger, as the statement's
     * TIES_TO_GL check states.
     */
    public record Pnl(BigDecimal revenue, BigDecimal contraRevenue, BigDecimal netRevenue, BigDecimal otherIncome,
            BigDecimal cogs, BigDecimal grossProfit, BigDecimal operatingExpense, BigDecimal otherExpense,
            BigDecimal netProfit) {}

    public record Branch(String id, String code, String name) {}

    /**
     * An income-statement account: report section, cost behaviour and directness (default or override, DC-COST-2), and
     * its amount per month in the statement's sign (income credit − debit, cost debit − credit). {@code stepCapacity}:
     * step-fixed accounts only, the share of today's volume (in %) one step covers.
     */
    public record AccountLine(String id, String code, String name, String section, String behaviour,
            String directness, boolean overridden, BigDecimal stepCapacity, Map<String, BigDecimal> monthly) {}

    /** Cash and cash equivalents (the statements' cash categories) at {@code asOf}. */
    public record Cash(BigDecimal balance, List<Balance> accounts) {}

    public record Balance(String id, String code, String name, BigDecimal balance) {}

    /** Open receivables or payables at {@code asOf}, base currency, aged by due date. */
    public record OpenSide(BigDecimal total, Aging aging, int count, List<OpenItem> items) {}

    public record Aging(BigDecimal notDue, BigDecimal days1to30, BigDecimal days31to60, BigDecimal days61to90,
            BigDecimal over90) {}

    public record OpenItem(String id, String kind, String partnerId, String branchId, LocalDate issueDate,
            LocalDate dueDate, BigDecimal baseResidual) {}

    /** Inventory and work in progress as the ledger carries them at {@code asOf}. */
    public record Stock(BigDecimal value) {}

    /**
     * DC-WC-1: the ledger's trade balances at {@code asOf}, as {@code mgmt.ratios} reads them: receivables = debit balance
     * of the {@code receivable} category, payables = credit balance of the {@code payable} category (positive).
     */
    public record Ledger(BigDecimal receivable, BigDecimal payable) {}
}
