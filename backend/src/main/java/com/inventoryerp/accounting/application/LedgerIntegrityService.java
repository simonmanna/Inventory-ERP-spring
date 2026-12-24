package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * General-ledger integrity checks (finance readiness audit 2026-11-23, step A0; {@code GET /reports/accounting/integrity}
 * and the nightly {@link LedgerIntegrityMonitor}). Each check states one invariant of the ledger and lists the rows that
 * break it; nothing here writes or corrects anything. The report reads like the inventory integrity report.
 *
 * <p>Checks, numbered as in {@code docs/audits/2026-11-23-finance-accounting-readiness.md}:
 * <ul>
 * <li>I1 {@value #ENTRY_BALANCED}: a posted entry balances exactly in base, has two or more lines, no all-zero line and
 * no line breaking the amount rules of V499 (never validated against older rows);
 * <li>I2 {@value #ENTRY_CURRENCY_BALANCED}: a foreign-currency entry balances in its own currency;
 * <li>I3 {@value #FX_LINES}: a foreign line with an amount has base amount = amount × rate (base-only FX adjustment
 *     lines are exempt);
 * <li>I4 {@value #TRIAL_BALANCE} and {@value #ACCOUNT_CLASSIFICATION}: the trial balance balances, and every posted
 * account belongs to the organisation and has a report section (so assets = liabilities + equity in the statements);
 * <li>I5 {@value #PERIOD_COVERAGE}: periods run from 00:00 to 23:59:59.999 org-local and do not overlap, and every posted
 * entry lies in one;
 * <li>I6 {@value #CLOSED_PERIODS}: a closed period's profit and loss nets to zero over its whole days, and its closing
 * entry was not reversed while it stayed closed;
 * <li>I7 {@value #REVERSAL_LINKS}: every reversal is the single, exact mirror of its original;
 * <li>I11 {@value #TAX_LOCK}: every VAT settlement's offset entry is posted, and the settled figures are unchanged;
 * <li>I8 {@value #AR_AP_TIEOUT} (step A5): the customer and supplier sub-ledgers tie to their control accounts, per
 * partner, in base currency ({@link SubledgerTieOut}, the measure of the AR / AP reconciliation reports);
 * <li>I13 {@value #POSTING_KEY_REUSE} (step A6): no posting key was replayed with other lines (unresolved
 * {@code PostingKeyConflict} rows, {@link PostingKeyReplayGuard});
 * <li>I12 {@value #CASH_DRAWERS} (gate G1): each closed cash session's own journals moved its drawer account by the
 * counted cash less the opening float;
 * <li>I29 {@value #CURRENCY_DRAWERS} (ADR-S106): the drawers a till keeps in other currencies: none below zero, every
 * drawer movement of a shift is its journal entry's lines on the drawer (amount in the currency and value), and each
 * counted shift's own journals moved the drawer by the count less the float;
 * <li>I30 {@value #OPENING_BALANCES} (ADR-S108): the balances brought from the old books keep their balance date and
 * stay out of profit and loss, and nothing else is dated before the cut-off date;
 * <li>I10 {@value #FIXED_ASSETS} (gate G1): the fixed-asset register ties to the fixed-asset accounts
 * ({@link FixedAssetTieOut}, the measure of the fixed asset reconciliation report);
 * <li>I9 {@value #INVENTORY_GL}: inventory valuation ties to the GL (the inventory GL tie-out).
 * </ul>
 */
@Service
public class LedgerIntegrityService {

    /** Most rows one check returns; {@code truncated} says when there were more. */
    public static final int ROW_LIMIT = 5000;

    /** Amount tolerance of the transaction-currency, FX-line, closed-period and VAT checks. */
    public static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    /**
     * Extra FX-line slack per unit of foreign amount: a line rate is stored at 8 decimals, so amount × stored rate can
     * differ from the base amount (computed with the full rate) by up to half a unit of the 8th decimal per unit.
     */
    static final BigDecimal RATE_SLACK = new BigDecimal("0.000000005");

    public static final String ENTRY_BALANCED = "entry_balanced";
    public static final String ENTRY_CURRENCY_BALANCED = "entry_currency_balanced";
    public static final String FX_LINES = "fx_lines";
    public static final String TRIAL_BALANCE = "trial_balance";
    public static final String ACCOUNT_CLASSIFICATION = "account_classification";
    public static final String PERIOD_COVERAGE = "period_coverage";
    public static final String CLOSED_PERIODS = "closed_periods";
    public static final String REVERSAL_LINKS = "reversal_links";
    public static final String TAX_LOCK = "tax_lock";
    public static final String AR_AP_TIEOUT = "ar_ap_tieout";
    public static final String POSTING_KEY_REUSE = "posting_key_reuse";
    public static final String CASH_DRAWERS = "cash_drawers";
    public static final String CURRENCY_DRAWERS = "currency_drawers";
    public static final String FIXED_ASSETS = "fixed_assets";
    public static final String INVENTORY_GL = "inventory_gl";
    public static final String TIPS_PAYABLE = "tips_payable";
    public static final String GIFT_CARDS = "gift_cards";
    public static final String STORE_CREDIT = "store_credit";
    public static final String RENTAL_DEPOSITS = "rental_deposits";
    public static final String DEFERRED_REVENUE = "deferred_revenue";
    public static final String UNBILLED_REVENUE = "unbilled_revenue";
    public static final String BANK_STATEMENTS = "bank_statements";
    public static final String CUSTOMER_DEPOSITS = "customer_deposits";
    public static final String GRNI = "grni";
    public static final String EMPLOYEE_REIMBURSEMENTS = "employee_reimbursements";
    public static final String EXPENSE_ADVANCES = "expense_advances";
    public static final String PAYROLL_NET_PAY = "payroll_net_pay";
    public static final String LANDED_COST = "landed_cost";
    public static final String PETTY_CASH = "petty_cash";
    public static final String INTERCOMPANY = "intercompany";
    public static final String OPENING_BALANCES = "opening_balances";

    /** Every check, in report order. */
    public static final List<String> CHECKS = List.of(ENTRY_BALANCED, ENTRY_CURRENCY_BALANCED, FX_LINES, TRIAL_BALANCE,
            ACCOUNT_CLASSIFICATION, PERIOD_COVERAGE, CLOSED_PERIODS, REVERSAL_LINKS, TAX_LOCK, POSTING_KEY_REUSE,
            CASH_DRAWERS, CURRENCY_DRAWERS, TIPS_PAYABLE, GIFT_CARDS, STORE_CREDIT, RENTAL_DEPOSITS, DEFERRED_REVENUE, UNBILLED_REVENUE, BANK_STATEMENTS,
            CUSTOMER_DEPOSITS, GRNI, EMPLOYEE_REIMBURSEMENTS, EXPENSE_ADVANCES, PAYROLL_NET_PAY, LANDED_COST, PETTY_CASH,
            INTERCOMPANY, OPENING_BALANCES, AR_AP_TIEOUT, FIXED_ASSETS, INVENTORY_GL);

    /**
     * Tolerance of the Wave D2 sub-ledger tie-outs (I21–I26): one unit of the base currency. Their sub-ledgers convert
     * at a stored rate and round at six decimals; the ledger rounds each line at the currency's scale.
     */
    public static final BigDecimal UNIT = BigDecimal.ONE;

    /** Report sections of profit-and-loss accounts (the ones a period close carries to retained earnings). */
    static final String PNL_SECTIONS = "('revenue', 'contra_revenue', 'cogs', 'operating_expense', 'other_income',"
            + " 'other_expense')";

    private static final String POSTED = "e.status::text IN ('posted', 'reversed')";
    private static final String SECTION = "coalesce(a.\"reportSection\"::text, cat.\"reportSection\"::text)";

    private static final Logger log = LoggerFactory.getLogger(LedgerIntegrityService.class);

    /**
     * One check: {@code ok} when nothing breaks the invariant. {@code failures} counts what breaks it (entries, lines,
     * periods, accounts; for an uncovered day, its entries); at most {@value #ROW_LIMIT} rows come back and
     * {@code truncated} says when there were more. {@code tolerance} null = exact. A skipped check is ok and says why in
     * {@code note}; a note on a run check is information only.
     */
    public record IntegrityCheck(String key, boolean ok, boolean skipped, String invariant, BigDecimal tolerance,
            long failures, boolean truncated, List<Map<String, Object>> rows, String note) {}

    /** The whole report: {@code ok} when every check is. */
    public record IntegrityReport(Instant checkedAt, boolean ok, int rowLimit, List<IntegrityCheck> checks) {

        /** The failing checks. */
        public List<IntegrityCheck> failing() {
            return checks.stream().filter(c -> !c.ok()).toList();
        }
    }

    private record Found(long failures, boolean truncated, List<Map<String, Object>> rows) {}

    private final JdbcClient jdbc;
    private final InventoryValuationService valuation;
    private final SettingResolverService settings;
    private final ObjectProvider<SubledgerTieOut> tieOuts;
    private final ObjectProvider<FixedAssetTieOut> assetTieOuts;
    private final TransactionTemplate readOnly;

    public LedgerIntegrityService(JdbcClient jdbc, InventoryValuationService valuation,
            SettingResolverService settings, ObjectProvider<SubledgerTieOut> tieOuts,
            ObjectProvider<FixedAssetTieOut> assetTieOuts, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.valuation = valuation;
        this.settings = settings;
        this.tieOuts = tieOuts;
        this.assetTieOuts = assetTieOuts;
        this.readOnly = new TransactionTemplate(txm);
        this.readOnly.setReadOnly(true);
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * Run every check for the current organisation. The ledger checks share one read-only transaction; the AR / AP,
     * fixed-asset and inventory tie-outs run in their own, so a failure to compute one cannot spoil the others.
     */
    public IntegrityReport run() {
        List<IntegrityCheck> checks = new ArrayList<>(readOnly.execute(s -> ledgerChecks()));
        checks.add(arApTieOut());
        checks.add(fixedAssets());
        checks.add(inventoryGl());
        return new IntegrityReport(Instant.now(), checks.stream().allMatch(IntegrityCheck::ok), ROW_LIMIT,
                List.copyOf(checks));
    }

    private List<IntegrityCheck> ledgerChecks() {
        String base = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(org())
                .query(String.class).optional().orElse(null);
        ZoneId zone = AccountingDay.zone(jdbc, org());
        return List.of(entryBalanced(), entryCurrencyBalanced(base), fxLines(base), trialBalance(),
                accountClassification(), periodCoverage(zone), closedPeriods(zone), reversalLinks(), taxLock(zone),
                postingKeyReuse(), cashDrawers(), currencyDrawers(), tipsPayable(), giftCards(), storeCredit(), rentalDeposits(), deferredRevenue(),
                unbilledRevenue(zone), bankStatements(zone), customerDeposits(), grni(), employeeReimbursements(),
                expenseAdvances(), payrollNetPay(), landedCost(), pettyCash(), intercompany(), openingBalances(zone));
    }

    // ------------------------------------------------------------------ I14–I19: liability / asset sub-ledgers (Wave C)

    /** The account a mapping key points at, or {@code null} (the feature was never used). */
    private String mappedAccount(String key) {
        return jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = ?"
                + " AND \"deletedAt\" IS NULL").params(org(), key).query(String.class).optional().orElse(null);
    }

    /** Credit − debit (base) on {@code accountId} over posted and reversed entries. */
    private BigDecimal glCredit(String accountId) {
        return jdbc.sql("SELECT coalesce(sum(l.\"baseCredit\" - l.\"baseDebit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ? AND l.\"accountId\" = ?"
                + " AND " + POSTED).params(org(), accountId).query(BigDecimal.class).single();
    }

    /** One account against its sub-ledger total: a row when they differ by more than the tolerance. */
    private IntegrityCheck tie(String key, String invariant, String accountId, BigDecimal subledger, String note) {
        if (accountId == null) {
            return skipped(key, invariant, TOLERANCE, "no account is mapped (the feature has not been used)");
        }
        BigDecimal gl = glCredit(accountId);
        List<Map<String, Object>> rows = new ArrayList<>();
        if (gl.subtract(subledger).abs().compareTo(TOLERANCE) > 0) {
            String code = jdbc.sql("SELECT code FROM \"Account\" WHERE id = ?").param(accountId).query(String.class)
                    .optional().orElse(null);
            rows.add(render(row("accountId", accountId, "accountCode", code, "subledger", subledger, "gl", gl,
                    "difference", subledger.subtract(gl))));
        }
        return check(key, invariant, TOLERANCE, new Found(rows.size(), false, rows), note);
    }

    private BigDecimal sum(String sql, Object... params) {
        return jdbc.sql(sql).params(java.util.Arrays.asList(params)).query(BigDecimal.class).optional()
                .orElse(BigDecimal.ZERO);
    }

    /** I14 (ADR-S100): Tips Payable = tips collected − paid out − reversed. */
    private IntegrityCheck tipsPayable() {
        return tie(TIPS_PAYABLE, "Tips Payable (pos_tips_payable) = tips taken − tips paid out − tips reversed",
                mappedAccount("pos_tips_payable"), sum("SELECT coalesce(sum(CASE WHEN kind = 'tip' THEN amount ELSE"
                        + " -amount END), 0) FROM \"PosTip\" WHERE \"organizationId\" = ?", org()), null);
    }

    /** I15: Gift Cards Outstanding = the balance left on every card. */
    private IntegrityCheck giftCards() {
        return tie(GIFT_CARDS, "Gift Cards Outstanding (gift_card) = the balances of all gift cards",
                mappedAccount("gift_card"), sum("SELECT coalesce(sum(balance), 0) FROM \"PosGiftCard\" WHERE"
                        + " \"organizationId\" = ?", org()),
                "expired cards keep their balance as a liability until written off");
    }

    /** I16: the store-credit liability = the customers' store-credit balances. */
    private IntegrityCheck storeCredit() {
        return tie(STORE_CREDIT, "store-credit liability (store_credit) = the customers' store-credit balances",
                mappedAccount("store_credit"), sum("SELECT coalesce(sum(balance), 0) FROM \"StoreCredit\" WHERE"
                        + " \"organizationId\" = ?", org()), null);
    }

    /**
     * I20 (Wave C, C7): Rental Deposits Held = the open balance of every rental deposit on the GL. A deposit collected
     * before C7 (a collection with no journal entry) never reached the GL and is left out.
     */
    private IntegrityCheck rentalDeposits() {
        return tie(RENTAL_DEPOSITS, "Rental Deposits Held (rental_deposit) = the open balance of the rental deposits"
                + " posted to the GL", mappedAccount("rental_deposit"), sum("SELECT coalesce(sum(d.\"totalCollected\""
                + " - d.\"totalApplied\" - d.\"totalRefunded\" - d.\"totalForfeited\"), 0) FROM \"RentalDeposit\" d"
                + " WHERE d.\"organizationId\" = ? AND NOT EXISTS (SELECT 1 FROM \"RentalDepositMovement\" m WHERE"
                + " m.\"depositId\" = d.id AND m.type = 'collected' AND m.\"journalEntryId\" IS NULL)", org()),
                "deposits collected before Wave C C7 stay off the GL and are not counted");
    }

    /**
     * I17 (ADR-S094 C2b): each deferred-revenue account = the open sales deferral layers on it + the unreleased part of
     * the GL-automation revenue deferral schedules that release from it.
     */
    private IntegrityCheck deferredRevenue() {
        String invariant = "each deferred-revenue account = open sales revenue deferral layers + unreleased revenue"
                + " deferral schedules releasing from it";
        Found f = find("""
                WITH sub AS (
                    SELECT "liabilityAccountId" AS account, sum(amount) AS amount
                      FROM "SalesRevenueDeferral" WHERE "organizationId" = :org GROUP BY 1
                    UNION ALL
                    SELECT "sourceAccountId", sum("totalAmount" - "releasedAmount")
                      FROM "DeferralSchedule"
                     WHERE "organizationId" = :org AND kind = 'revenue' AND status NOT IN ('cancelled', 'draft')
                       AND "sourceAccountId" IN (SELECT "liabilityAccountId" FROM "SalesRevenueDeferral"
                                                  WHERE "organizationId" = :org)
                     GROUP BY 1
                ), s AS (SELECT account, sum(amount) AS subledger FROM sub GROUP BY account),
                gl AS (
                    SELECT l."accountId" AS account, sum(l."baseCredit" - l."baseDebit") AS gl
                      FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                     WHERE l."organizationId" = :org AND l."accountId" IN (SELECT account FROM s) AND %s
                     GROUP BY 1
                )
                SELECT s.account AS "accountId", a.code AS "accountCode", s.subledger, coalesce(gl.gl, 0) AS gl,
                       s.subledger - coalesce(gl.gl, 0) AS difference, count(*) OVER () AS rows_total
                  FROM s LEFT JOIN gl ON gl.account = s.account LEFT JOIN "Account" a ON a.id = s.account
                 WHERE abs(s.subledger - coalesce(gl.gl, 0)) > :tol
                 ORDER BY a.code""".formatted(POSTED), params(TOLERANCE));
        return check(DEFERRED_REVENUE, invariant, TOLERANCE, f, null);
    }

    /**
     * I18 (ADR-S094 C7b): Unbilled Receivables, as of today, = the posted period-end accruals not yet reversed (an accrual
     * reverses on the day after its period end).
     */
    private IntegrityCheck unbilledRevenue(ZoneId zone) {
        String account = mappedAccount("unbilled_receivable");
        String invariant = "Unbilled Receivables (unbilled_receivable) up to today = posted unbilled-revenue accruals"
                + " whose reversal day is still ahead";
        if (account == null) {
            return skipped(UNBILLED_REVENUE, invariant, TOLERANCE, "no account is mapped (the feature has not been used)");
        }
        LocalDate today = LocalDate.now(zone);
        java.sql.Timestamp end = FiscalPeriodControl.ts(AccountingDay.endInclusive(today, zone));
        BigDecimal gl = sum("SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ? AND l.\"accountId\" = ?"
                + " AND " + POSTED + " AND e.\"postingDate\" <= ?", org(), account, end);
        BigDecimal open = sum("SELECT coalesce(sum(amount), 0) FROM \"SalesUnbilledAccrual\" WHERE \"organizationId\" = ?"
                + " AND status = 'posted' AND \"reverseOn\" > ?", org(), java.sql.Date.valueOf(today));
        List<Map<String, Object>> rows = new ArrayList<>();
        if (gl.subtract(open).abs().compareTo(TOLERANCE) > 0) {
            rows.add(render(row("accountId", account, "subledger", open, "gl", gl, "difference", open.subtract(gl))));
        }
        return check(UNBILLED_REVENUE, invariant, TOLERANCE, new Found(rows.size(), false, rows), "as of " + today);
    }

    /**
     * I19: a locked bank reconciliation froze its bank account's ledger through the statement day (B5), so the ledger
     * balance at that day is still the one the statement recorded. Checked on each account's latest statement.
     */
    private IntegrityCheck bankStatements(ZoneId zone) {
        String invariant = "bank account ledger balance through its latest locked reconciliation's day = the ledger"
                + " balance that reconciliation recorded";
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> st : SqlRows.list(jdbc.sql("""
                SELECT DISTINCT ON (s."bankAccountId") s.id, s."bankAccountId", s."statementDate", s."ledgerBalance",
                       a.code
                  FROM "BankReconciliationStatement" s JOIN "Account" a ON a.id = s."bankAccountId"
                 WHERE s."organizationId" = ? AND s."reopenedAt" IS NULL
                 ORDER BY s."bankAccountId", s."statementDate" DESC""").param(org()))) {
            String accountId = (String) st.get("bankAccountId");
            ForeignCash.Denomination fx = ForeignCash.of(jdbc, org(), accountId);
            boolean own = fx != null && fx.designated();
            Object d = st.get("statementDate");
            Instant wall = d instanceof java.sql.Timestamp t ? t.toLocalDateTime().toInstant(ZoneOffset.UTC) : (Instant) d;
            java.sql.Timestamp cutoff = FiscalPeriodControl.ts(AccountingDay.fromWallClock(wall, zone));
            List<Object> p = new ArrayList<>(List.of(org(), accountId, cutoff));
            String sql = "SELECT coalesce(sum(" + (own ? "l.debit - l.credit" : "l.\"baseDebit\" - l.\"baseCredit\"")
                    + "), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE"
                    + " l.\"organizationId\" = ? AND l.\"accountId\" = ? AND " + POSTED + " AND e.\"postingDate\" <= ?";
            if (own) {
                sql += " AND upper(l.\"currencyId\") = ?";
                p.add(fx.currency());
            }
            BigDecimal now = jdbc.sql(sql).params(p).query(BigDecimal.class).single();
            BigDecimal recorded = SqlRows.dec(st, "ledgerBalance");
            if (now.subtract(recorded).abs().compareTo(TOLERANCE) > 0) {
                rows.add(render(row("statementId", st.get("id"), "accountId", accountId, "accountCode", st.get("code"),
                        "statementDate", st.get("statementDate"), "recorded", recorded, "ledgerNow", now,
                        "difference", now.subtract(recorded))));
            }
        }
        return check(BANK_STATEMENTS, invariant, TOLERANCE, new Found(rows.size(), false, rows), null);
    }

    // ------------------------------------------------------------------ I21–I28: sub-ledgers of the other modules (Wave D2)

    private static final String NOT_MAPPED = "no account is mapped (the feature has not been used)";

    /** Unrealised FX revaluation and its reversals: left out of a tie-out whose sub-ledger is kept at historical rates. */
    private static final String NOT_REVALUATION = "coalesce(e.\"sourceType\", '') <> 'fx_revaluation' AND NOT EXISTS"
            + " (SELECT 1 FROM \"JournalEntry\" o WHERE o.id = e.\"reversalOfId\" AND o.\"sourceType\" = 'fx_revaluation')";

    /** One account against its sub-ledger total; {@code asset}: the account carries a debit balance. */
    private record Side(String line, String accountId, BigDecimal subledger, boolean asset) {}

    /** Credit − debit (base) on {@code accountId} over posted and reversed entries, FX revaluation left out. */
    private BigDecimal glCreditAtCost(String accountId) {
        return jdbc.sql("SELECT coalesce(sum(l.\"baseCredit\" - l.\"baseDebit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ? AND l.\"accountId\" = ?"
                + " AND " + POSTED + " AND " + NOT_REVALUATION).params(org(), accountId).query(BigDecimal.class).single();
    }

    /** A row for each side whose account and sub-ledger differ by more than {@link #UNIT} (sub-ledger − ledger). */
    private IntegrityCheck tieAtCost(String key, String invariant, List<Side> sides, String note) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Side s : sides) {
            BigDecimal credit = s.accountId() == null ? BigDecimal.ZERO : glCreditAtCost(s.accountId());
            BigDecimal gl = s.asset() ? credit.negate() : credit;
            if (s.subledger().subtract(gl).abs().compareTo(UNIT) > 0) {
                String code = s.accountId() == null ? null : jdbc.sql("SELECT code FROM \"Account\" WHERE id = ?")
                        .param(s.accountId()).query(String.class).optional().orElse(null);
                rows.add(render(row("line", s.line(), "accountId", s.accountId(), "accountCode", code, "subledger",
                        s.subledger(), "gl", gl, "difference", s.subledger().subtract(gl))));
            }
        }
        return check(key, invariant, UNIT, new Found(rows.size(), false, rows), note);
    }

    private boolean exists(String sql, Object... params) {
        return Boolean.TRUE.equals(jdbc.sql("SELECT EXISTS (" + sql + ")").params(java.util.Arrays.asList(params))
                .query(Boolean.class).single());
    }

    /**
     * I21: the customer-deposit accounts = what is still open on the customer deposits, each at the rate it was received
     * at (the value the deposit service relieves the liability by). Advance and refundable deposits have their own
     * account; a company that maps both keys to one account is tied in total.
     */
    private IntegrityCheck customerDeposits() {
        String invariant = "customer deposit accounts (customer_deposit, customer_refundable_deposit) = the open part of"
                + " the customer deposits, at the rate each was received at";
        String advance = mappedAccount("customer_deposit");
        String refundable = mappedAccount("customer_refundable_deposit");
        if (advance == null && refundable == null) {
            return skipped(CUSTOMER_DEPOSITS, invariant, UNIT, NOT_MAPPED);
        }
        String open = "SELECT coalesce(sum(round(d.amount * coalesce(d.\"exchangeRate\", 1), 6) - round((d.\"appliedAmount\""
                + " + d.\"refundedAmount\") * coalesce(d.\"exchangeRate\", 1), 6)), 0) FROM \"CustomerDeposit\" d WHERE"
                + " d.\"organizationId\" = ? AND d.status::text <> 'void' AND (coalesce(d.kind, '') = 'refundable') = ?";
        BigDecimal advanceOpen = sum(open, org(), false);
        BigDecimal refundableOpen = sum(open, org(), true);
        List<Side> sides = new ArrayList<>();
        if (refundable == null || refundable.equals(advance)) {
            sides.add(new Side("customer deposits", advance, advanceOpen.add(refundableOpen), false));
        } else {
            if (advance != null || advanceOpen.signum() != 0) {
                sides.add(new Side("advance deposits", advance, advanceOpen, false));
            }
            sides.add(new Side("refundable deposits", refundable, refundableOpen, false));
        }
        return tieAtCost(CUSTOMER_DEPOSITS, invariant, sides, "void deposits are not counted; unrealised FX revaluation"
                + " is left out of the ledger side");
    }

    /**
     * I22: Goods Received Not Invoiced = the received, not yet billed quantity at receipt cost on posted receipts
     * without a purchase order: the measure of the GRNI reconciliation report ({@code GET /procurement/reports/grni}).
     * A receipt against a purchase order is vouchered to the supplier when it posts, so it leaves nothing on the account.
     */
    private IntegrityCheck grni() {
        String invariant = "Goods Received Not Invoiced (grni_accrued) = received, not yet billed quantity at receipt"
                + " cost on posted goods receipts without a purchase order";
        String account = mappedAccount("grni_accrued");
        if (account == null) {
            return skipped(GRNI, invariant, UNIT, NOT_MAPPED);
        }
        BigDecimal open = sum("SELECT coalesce(sum(greatest(l.quantity - coalesce(l.\"billedQuantity\", 0), 0) *"
                + " l.\"unitCost\"), 0) FROM \"GoodsReceiptLine\" l JOIN \"GoodsReceiptNote\" g ON g.id ="
                + " l.\"goodsReceiptId\" WHERE l.\"organizationId\" = ? AND g.status::text = 'posted' AND"
                + " coalesce(g.\"purchaseOrderId\", '') = ''", org());
        return tieAtCost(GRNI, invariant, List.of(new Side("goods received not invoiced", account, open, false)),
                "receipts against a purchase order are vouchered to the supplier at once and are not counted");
    }

    /**
     * I23: Employee Reimbursements Payable = the unpaid part of the employee-paid expenses whose live accrual credited
     * it (ADR-S051). An expense approved before the accrual existed never reached the account and is not counted.
     */
    private IntegrityCheck employeeReimbursements() {
        String invariant = "Employee Reimbursements Payable (employee_reimbursement_payable) = the unpaid part of the"
                + " accrued employee-paid expenses";
        String account = mappedAccount("employee_reimbursement_payable");
        if (account == null) {
            return skipped(EMPLOYEE_REIMBURSEMENTS, invariant, UNIT, NOT_MAPPED);
        }
        BigDecimal open = sum("SELECT coalesce(sum(x.amount - x.\"amountPaid\"), 0) FROM \"Expense\" x WHERE"
                + " x.\"organizationId\" = ? AND x.\"deletedAt\" IS NULL AND x.\"paidBy\"::text = 'EMPLOYEE' AND"
                + " x.status::text NOT IN ('VOID', 'CANCELLED', 'REJECTED') AND EXISTS (SELECT 1 FROM \"JournalEntry\" e"
                + " JOIN \"JournalLine\" l ON l.\"journalEntryId\" = e.id WHERE e.\"organizationId\" = x.\"organizationId\""
                + " AND e.\"sourceType\" = 'expense_accrual' AND e.\"sourceId\" = x.id AND e.status::text = 'posted' AND"
                + " l.credit > 0 AND l.\"accountId\" = ?)", org(), account);
        return tieAtCost(EMPLOYEE_REIMBURSEMENTS, invariant, List.of(new Side("employee reimbursements", account, open,
                false)), "expenses approved before the accrual (ADR-S051) are not counted");
    }

    /** I24: Employee Expense Advances = the money still out on disbursed advances, at the rate each was paid out at. */
    private IntegrityCheck expenseAdvances() {
        String invariant = "Employee Expense Advances (expense_advance) = disbursed advances less what was settled and"
                + " refunded, at the rate each was paid out at";
        String account = mappedAccount("expense_advance");
        if (account == null) {
            return skipped(EXPENSE_ADVANCES, invariant, UNIT, NOT_MAPPED);
        }
        BigDecimal open = sum("SELECT coalesce(sum((a.\"disbursedAmount\" - a.\"settledAmount\" - a.\"refundedAmount\") *"
                + " CASE WHEN a.\"currencyCode\" IS NOT NULL AND a.\"disbursedBase\" IS NOT NULL AND"
                + " a.\"disbursedAmount\" <> 0 THEN a.\"disbursedBase\" / a.\"disbursedAmount\" ELSE 1 END), 0) FROM"
                + " \"ExpenseAdvance\" a WHERE a.\"organizationId\" = ? AND a.status IN ('disbursed', 'settled')", org());
        return tieAtCost(EXPENSE_ADVANCES, invariant, List.of(new Side("expense advances", account, open, true)),
                "unrealised FX revaluation is left out of the ledger side");
    }

    /**
     * I25: Net Pay Payable = the net pay of approved payroll runs not yet paid + approved final settlements not yet
     * paid. Skipped until payroll has posted a run or a settlement: some companies use the account outside payroll.
     */
    private IntegrityCheck payrollNetPay() {
        String invariant = "Net Pay Payable (net_pay_payable) = net pay of approved, unpaid payroll runs + approved,"
                + " unpaid final settlements";
        String account = mappedAccount("net_pay_payable");
        if (account == null) {
            return skipped(PAYROLL_NET_PAY, invariant, UNIT, NOT_MAPPED);
        }
        if (!exists("SELECT 1 FROM \"HrPayrollRun\" WHERE \"organizationId\" = ? AND \"journalEntryId\" IS NOT NULL", org())
                && !exists("SELECT 1 FROM \"HrSeparation\" WHERE \"organizationId\" = ? AND \"journalEntryId\" IS NOT NULL",
                        org())) {
            return skipped(PAYROLL_NET_PAY, invariant, UNIT, "payroll has posted no run and no final settlement");
        }
        BigDecimal open = sum("SELECT coalesce(sum(x.amount), 0) FROM (SELECT r.\"totalNet\" AS amount FROM"
                + " \"HrPayrollRun\" r WHERE r.\"organizationId\" = ? AND r.status::text = 'APPROVED' AND r.\"deletedAt\""
                + " IS NULL UNION ALL SELECT s.\"netAmount\" FROM \"HrSeparation\" s WHERE s.\"organizationId\" = ? AND"
                + " s.status::text = 'APPROVED' AND s.\"netAmount\" > 0) x", org(), org());
        return tieAtCost(PAYROLL_NET_PAY, invariant, List.of(new Side("net pay payable", account, open, false)),
                "statutory payables (tax, pension, social security) are not tied: version 1 runs keep no remittance"
                        + " record");
    }

    /**
     * I26: the two landed-cost accounts. Clearing = the voucher charges that credited it and are not yet offset by a
     * supplier bill, less the supplier bills entered by hand that debit it (a bill a charge links is booked first and
     * stays when its voucher is reversed); accrual = what is still open on posted and partly cleared accruals.
     */
    private IntegrityCheck landedCost() {
        String invariant = "Landed Cost Clearing (landed_cost_clearing) = voucher charges waiting for their supplier"
                + " bill - supplier bills booked to clearing by hand; Landed Cost Accrual (landed_cost_accrual) = open"
                + " accruals";
        String clearing = mappedAccount("landed_cost_clearing");
        String accrual = mappedAccount("landed_cost_accrual");
        if (clearing == null && accrual == null) {
            return skipped(LANDED_COST, invariant, UNIT, NOT_MAPPED);
        }
        List<Side> sides = new ArrayList<>();
        if (clearing != null) {
            // A charge credits clearing unless it names another account. A bill the voucher generated debits clearing
            // with the same amount, so the pair is left out; a cancelled bill no longer offsets its charge.
            BigDecimal charges = sum("SELECT coalesce(sum(coalesce(c.\"baseAmount\", c.amount) + c.\"taxAmount\" *"
                    + " coalesce(c.\"exchangeRate\", 1)), 0) FROM \"LandedCostCharge\" c JOIN \"LandedCost\" v ON v.id ="
                    + " c.\"landedCostId\" LEFT JOIN \"Document\" d ON d.id = c.\"vendorBillId\" WHERE"
                    + " v.\"organizationId\" = ? AND v.status = 'posted' AND v.\"voucherType\" IN ('voucher', 'credit')"
                    + " AND (c.\"creditAccountId\" IS NULL OR c.\"creditAccountId\" = ?) AND c.treatment IS NOT NULL AND"
                    + " (c.\"vendorBillId\" IS NULL OR d.status::text = 'cancelled' OR c.\"billMode\" = 'link')", org(),
                    clearing);
            // A supplier bill entered by hand with a line on clearing (the bill a charge links): at the rate it
            // posted at, whether its voucher is posted yet, still posted, or reversed.
            BigDecimal bills = sum("SELECT coalesce(sum(dl.subtotal * " + ApOpenItemsSql.carryingRate("d") + "), 0) FROM"
                    + " \"DocumentLine\" dl JOIN \"Document\" d ON d.id = dl.\"documentId\" JOIN \"Organization\" org ON"
                    + " org.id = d.\"organizationId\" LEFT JOIN \"Currency\" c ON c.id = d.\"currencyId\" WHERE"
                    + " d.\"organizationId\" = ? AND d.\"documentType\"::text = 'vendor_bill' AND d.status::text IN"
                    + " ('posted', 'paid') AND dl.\"accountId\" = ? AND NOT EXISTS (SELECT 1 FROM \"LandedCostCharge\" g"
                    + " WHERE g.\"vendorBillId\" = d.id AND g.\"billMode\" = 'generate')", org(), clearing);
            sides.add(new Side("landed cost clearing", clearing, charges.subtract(bills), false));
        }
        if (accrual != null) {
            sides.add(new Side("landed cost accrual", accrual, sum("SELECT coalesce(sum(\"remainingAmount\"), 0) FROM"
                    + " \"LandedCostAccrual\" WHERE \"organizationId\" = ? AND status IN ('posted', 'partially_cleared')",
                    org()), false));
        }
        return tieAtCost(LANDED_COST, invariant, sides, null);
    }

    /**
     * I27: petty cash. A fund has no register of its own (its balance is the ledger balance of its account), so there
     * is nothing to tie in total. What can be wrong is checked: a fund holding less than nothing, and a count that was
     * accepted with a difference whose cash short / over journal is missing or no longer posted.
     */
    private IntegrityCheck pettyCash() {
        String invariant = "no petty cash fund holds less than nothing, and every accepted count with a difference has"
                + " its cash short / over journal";
        if (!exists("SELECT 1 FROM \"PettyCashFund\" WHERE \"organizationId\" = ?", org())) {
            return skipped(PETTY_CASH, invariant, UNIT, "the organisation has no petty cash fund");
        }
        Found negative = find("""
                SELECT 'negative balance' AS problem, f.id AS "fundId", f.name AS fund, a.code AS "accountCode",
                       b.balance, NULL::text AS "countId", count(*) OVER () AS rows_total
                  FROM "PettyCashFund" f JOIN "Account" a ON a.id = f."accountId"
                  CROSS JOIN LATERAL (
                       SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) AS balance
                         FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                        WHERE l."organizationId" = f."organizationId" AND l."accountId" = f."accountId" AND %s AND %s) b
                 WHERE f."organizationId" = :org AND b.balance < -:tol
                 ORDER BY f.name""".formatted(POSTED, NOT_REVALUATION), params(UNIT));
        Found unbooked = find("""
                SELECT 'count difference not booked' AS problem, f.id AS "fundId", f.name AS fund,
                       a.code AS "accountCode", c.difference AS balance, c.id AS "countId", count(*) OVER () AS rows_total
                  FROM "PettyCashCount" c JOIN "PettyCashFund" f ON f.id = c."fundId"
                  JOIN "Account" a ON a.id = f."accountId"
                  LEFT JOIN "JournalEntry" e ON e.id = c."journalEntryId"
                 WHERE c."organizationId" = :org AND c.status = 'posted' AND c.difference <> 0
                   AND (e.id IS NULL OR e.status::text <> 'posted')
                 ORDER BY c."countedAt\"""", params(null));
        return check(PETTY_CASH, invariant, UNIT, merge(negative, unbooked), "a fund's balance is its ledger account;"
                + " there is no separate register to tie it to");
    }

    /**
     * I28: what one company can see of its intercompany postings: a posted invoice to a group company whose bill could
     * not be created in that company (a {@code failed} mirror: this side is booked, the other is not; it is retried by
     * hand). The balances between the companies are compared in the parent company's intercompany reconciliation
     * report, which reads both ledgers; timing and FX differences are normal there, so they are not a nightly finding.
     */
    private IntegrityCheck intercompany() {
        String invariant = "every posted invoice to a group company was mirrored into that company";
        if (!exists("SELECT 1 FROM \"IntercompanyTransaction\" WHERE \"organizationId\" = ?", org())) {
            return skipped(INTERCOMPANY, invariant, null, "the organisation has no intercompany document");
        }
        // a mirror row starts as failed and is settled in the same request: only one left that way is a finding
        Found failed = find("""
                SELECT t.id AS "transactionId", t."sourceDocumentId" AS "documentId", t."sourceDocumentNumber" AS number,
                       t.amount, t.error, t."updatedAt" AS at, count(*) OVER () AS rows_total
                  FROM "IntercompanyTransaction" t JOIN "Document" d ON d.id = t."sourceDocumentId"
                 WHERE t."organizationId" = :org AND t.status = 'failed' AND d.status::text IN ('posted', 'paid')
                   AND t."updatedAt" < now() - interval '15 minutes'
                 ORDER BY t."updatedAt\"""", params(null));
        return check(INTERCOMPANY, invariant, null, failed, "balances between the companies: the intercompany"
                + " reconciliation report of the parent company");
    }

    // ------------------------------------------------------------------ I30: balances brought from the old books

    /**
     * I30 (ADR-S108): what the reports rely on when they tell an opening balance from a movement by its balance date.
     * The posting service writes it so, and the books lock keeps the time before the cut-off date closed; this finds
     * what was changed or added by other means. An entry that was reversed may describe an earlier cut-off date: the
     * date can change while nothing stands. The day is compared, not the hour: a company may still move its time zone
     * eastwards, which leaves the position on its day.
     */
    private IntegrityCheck openingBalances(ZoneId zone) {
        String invariant = "an opening entry describes the position at the start of the cut-off date and uses balance"
                + " sheet accounts only; a reversal keeps its original's balance date; Opening Balance Equity holds"
                + " opening entries only; with an opening balance posted, no other entry is dated before the cut-off"
                + " date and the books are locked through the day before; a line of an entry stands as long as its"
                + " journal does";
        Map<String, Object> migration = SqlRows.one(jdbc.sql("SELECT \"cutOffDate\", \"equityAccountId\" FROM"
                + " \"OpeningBalanceMigration\" WHERE \"organizationId\" = ?").param(org()));
        if (migration == null && !exists("SELECT 1 FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND"
                + " \"balanceDate\" IS NOT NULL", org())) {
            return skipped(OPENING_BALANCES, invariant, null, "the organisation has no cut-off date");
        }
        Map<String, Object> p = params(null);
        LocalDate cutOff = migration == null ? null
                : LocalDate.parse(String.valueOf(migration.get("cutOffDate")).substring(0, 10));
        p.put("cutOff", cutOff);
        p.put("zone", zone.getId());
        p.put("start", cutOff == null ? null : FiscalPeriodControl.ts(AccountingDay.start(cutOff, zone)));
        p.put("equity", migration == null ? null : migration.get("equityAccountId"));
        Found f = find("""
                SELECT x.problem, e.id AS "journalEntryId", e."entryNumber", e."sourceType", e.status::text AS status,
                       e."postingDate", e."balanceDate", count(*) OVER () AS rows_total
                  FROM (
                    SELECT 'balance date is not the cut-off date' AS problem, e.id
                      FROM "JournalEntry" e
                     WHERE e."organizationId" = :org AND e."balanceDate" IS NOT NULL AND e.status::text = 'posted'
                       AND e."reversalOfId" IS NULL
                       AND journal_wall_clock(e."balanceDate", :zone)::date IS DISTINCT FROM :cutOff::date
                    UNION ALL
                    SELECT 'reversal has another balance date than its original', r.id
                      FROM "JournalEntry" r JOIN "JournalEntry" o ON o.id = r."reversalOfId"
                     WHERE r."organizationId" = :org AND r."balanceDate" IS DISTINCT FROM o."balanceDate"
                    UNION ALL
                    SELECT DISTINCT 'account outside the balance sheet', e.id
                      FROM "JournalEntry" e
                      JOIN "JournalLine" l ON l."journalEntryId" = e.id
                      JOIN "Account" a ON a.id = l."accountId"
                      LEFT JOIN "AccountCategory" cat ON cat.id = a."categoryId"
                     WHERE e."organizationId" = :org AND e."balanceDate" IS NOT NULL
                       AND coalesce(cat.classification::text, '') NOT IN ('asset', 'liability', 'equity')
                    UNION ALL
                    SELECT DISTINCT 'other entry on Opening Balance Equity', e.id
                      FROM "JournalEntry" e JOIN "JournalLine" l ON l."journalEntryId" = e.id
                     WHERE e."organizationId" = :org AND e."balanceDate" IS NULL AND l."accountId" = :equity::text
                       AND %1$s
                    UNION ALL
                    SELECT 'other entry before the cut-off date', e.id
                      FROM "JournalEntry" e
                     WHERE %2$s AND %1$s
                       AND EXISTS (SELECT 1 FROM "JournalEntry" s WHERE s."organizationId" = :org
                            AND s."balanceDate" IS NOT NULL AND s.status::text = 'posted' AND s."reversalOfId" IS NULL)
                    UNION ALL
                    (SELECT 'books open before the cut-off date', e.id
                       FROM "JournalEntry" e JOIN "Organization" o ON o.id = e."organizationId"
                      WHERE e."organizationId" = :org AND %3$s
                        AND (o."booksLockDate" IS NULL OR o."booksLockDate"::date < :cutOff::date - 1)
                      ORDER BY e."postingDate", e.id LIMIT 1)
                    UNION ALL
                    SELECT 'the line of the entry says something else', e.id
                      FROM "OpeningBalanceLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                     WHERE l."organizationId" = :org AND l.status IN ('posted', 'reversed')
                       AND (l.status = 'posted') <> (e.status::text = 'posted')
                  ) x JOIN "JournalEntry" e ON e.id = x.id
                 ORDER BY x.problem, e."postingDate", e."entryNumber\"""".formatted(POSTED,
                OpeningEntries.ORDINARY_BEFORE_START.replace(":start", ":start::timestamp"),
                OpeningEntries.STANDING), p);
        return check(OPENING_BALANCES, invariant, null, f, null);
    }

    // ------------------------------------------------------------------ I1–I4: entries and the trial balance

    private IntegrityCheck entryBalanced() {
        String zero = "l.debit = 0 AND l.credit = 0 AND l.\"baseDebit\" = 0 AND l.\"baseCredit\" = 0";
        String invalid = "l.debit < 0 OR l.credit < 0 OR l.\"baseDebit\" < 0 OR l.\"baseCredit\" < 0"
                + " OR (l.debit > 0 AND l.credit > 0) OR (l.\"baseDebit\" > 0 AND l.\"baseCredit\" > 0)";
        Found f = find("""
                SELECT e.id AS "journalEntryId", e."entryNumber", e."sourceType", e.status::text AS status,
                       e."postingDate", count(l.id) AS lines, coalesce(sum(l."baseDebit"), 0) AS "baseDebit",
                       coalesce(sum(l."baseCredit"), 0) AS "baseCredit", count(l.id) FILTER (WHERE %1$s) AS "zeroLines",
                       count(l.id) FILTER (WHERE %2$s) AS "invalidLines", count(*) OVER () AS rows_total
                  FROM "JournalEntry" e
                  LEFT JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."organizationId" = e."organizationId"
                 WHERE e."organizationId" = :org AND %3$s
                 GROUP BY e.id
                HAVING coalesce(sum(l."baseDebit"), 0) <> coalesce(sum(l."baseCredit"), 0) OR count(l.id) < 2
                    OR count(l.id) FILTER (WHERE %1$s) > 0 OR count(l.id) FILTER (WHERE %2$s) > 0
                 ORDER BY e."postingDate", e."entryNumber\"""".formatted(zero, invalid, POSTED), params(null));
        return check(ENTRY_BALANCED, "posted entry: Σ baseDebit = Σ baseCredit, at least 2 lines, no all-zero line,"
                + " no negative amount, no line with both a debit and a credit", null, f, null);
    }

    private IntegrityCheck entryCurrencyBalanced(String base) {
        Map<String, Object> p = params(TOLERANCE);
        p.put("base", base == null ? "" : base);
        String own = "upper(l.\"currencyId\") = upper(e.\"currencyId\")";
        Found f = find("""
                SELECT e.id AS "journalEntryId", e."entryNumber", e."sourceType", e."postingDate",
                       e."currencyId" AS currency, coalesce(sum(l.debit) FILTER (WHERE %1$s), 0) AS debit,
                       coalesce(sum(l.credit) FILTER (WHERE %1$s), 0) AS credit, count(*) OVER () AS rows_total
                  FROM "JournalEntry" e
                  JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."organizationId" = e."organizationId"
                 WHERE e."organizationId" = :org AND %2$s AND coalesce(e."currencyId", '') <> ''
                   AND upper(e."currencyId") <> upper(:base)
                 GROUP BY e.id
                HAVING count(*) FILTER (WHERE coalesce(l."currencyId", '') <> '' AND NOT (%1$s)) = 0
                   AND abs(coalesce(sum(l.debit) FILTER (WHERE %1$s), 0)
                           - coalesce(sum(l.credit) FILTER (WHERE %1$s), 0)) > :tol
                 ORDER BY e."postingDate", e."entryNumber\"""".formatted(own, POSTED), p);
        return check(ENTRY_CURRENCY_BALANCED, "entry in a foreign currency (no lines in a third currency): Σ debit ="
                + " Σ credit of its lines in that currency", TOLERANCE, f, null);
    }

    private IntegrityCheck fxLines(String base) {
        String invariant = "foreign-currency line with an amount: |amount × rate − base amount| ≤ tolerance (+ 8-decimal"
                + " rate rounding); base-only FX adjustment lines (amount 0) are exempt";
        if (base == null) {
            return skipped(FX_LINES, invariant, TOLERANCE, "the organisation has no functional currency");
        }
        Map<String, Object> p = params(TOLERANCE);
        p.put("base", base);
        p.put("slack", RATE_SLACK);
        Found drift = find("""
                SELECT e.id AS "journalEntryId", e."entryNumber", e."sourceType", e."postingDate", l."lineNumber",
                       l."currencyId" AS currency, l.debit, l.credit, l."exchangeRate", l."baseDebit", l."baseCredit",
                       count(*) OVER () AS rows_total
                  FROM "JournalEntry" e
                  JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."organizationId" = e."organizationId"
                 WHERE e."organizationId" = :org AND %s AND coalesce(l."currencyId", '') <> ''
                   AND upper(l."currencyId") <> upper(:base)
                   AND (l.debit <> 0 OR l.credit <> 0)
                   AND (abs(l.debit * l."exchangeRate" - l."baseDebit") > :tol + l.debit * :slack
                     OR abs(l.credit * l."exchangeRate" - l."baseCredit") > :tol + l.credit * :slack)
                 ORDER BY e."postingDate", e."entryNumber", l."lineNumber\"""".formatted(POSTED), p);
        // Information only: before Wave C C8, approved drafts and reversals stored no rate snapshot (audit P3), so a
        // missing one on an older entry is not a ledger defect.
        long unsnapshotted = jdbc.sql("""
                SELECT count(*) FROM "JournalEntry" e
                 WHERE e."organizationId" = :org AND %s AND e."postingType" <> 'reversal'
                   AND coalesce(e."currencyId", '') <> '' AND upper(e."currencyId") <> upper(:base)
                   AND NOT EXISTS (SELECT 1 FROM "JournalEntryFxRate" r WHERE r."journalEntryId" = e.id)"""
                .formatted(POSTED)).params(p).query(Long.class).single();
        return check(FX_LINES, invariant, TOLERANCE, drift, unsnapshotted == 0 ? null : unsnapshotted
                + " foreign-currency entr" + (unsnapshotted == 1 ? "y has" : "ies have") + " no rate snapshot"
                + " (approved drafts stored none before Wave C C8)");
    }

    private IntegrityCheck trialBalance() {
        Map<String, Object> totals = SqlRows.one(jdbc.sql("""
                SELECT coalesce(sum(l."baseDebit"), 0) AS debit, coalesce(sum(l."baseCredit"), 0) AS credit
                  FROM "JournalLine" l
                  JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e."organizationId" = l."organizationId"
                 WHERE l."organizationId" = :org AND %s""".formatted(POSTED)).params(params(null)));
        BigDecimal debit = SqlRows.dec(totals, "debit");
        BigDecimal credit = SqlRows.dec(totals, "credit");
        boolean balanced = debit.compareTo(credit) == 0;
        List<Map<String, Object>> rows = balanced ? List.of()
                : List.of(render(row("debit", debit, "credit", credit, "difference", debit.subtract(credit))));
        return check(TRIAL_BALANCE, "Σ baseDebit = Σ baseCredit over every posted line of the organisation", null,
                new Found(balanced ? 0 : 1, false, rows), null);
    }

    private IntegrityCheck accountClassification() {
        Found unclassified = find("""
                SELECT 'unclassified' AS kind, a.id AS "accountId", a.code, a.name, count(l.id) AS lines,
                       sum(l."baseDebit" - l."baseCredit") AS balance, count(*) OVER () AS rows_total
                  FROM "JournalLine" l
                  JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e."organizationId" = l."organizationId"
                  JOIN "Account" a ON a.id = l."accountId" AND a."organizationId" = l."organizationId"
                  LEFT JOIN "AccountCategory" cat ON cat.id = a."categoryId"
                 WHERE l."organizationId" = :org AND %s AND %s IS NULL
                 GROUP BY a.id, a.code, a.name
                 ORDER BY a.code""".formatted(POSTED, SECTION), params(null));
        Found foreign = find("""
                SELECT 'not_an_account_of_the_organisation' AS kind, l."accountId", count(l.id) AS lines,
                       sum(l."baseDebit" - l."baseCredit") AS balance, count(*) OVER () AS rows_total
                  FROM "JournalLine" l
                  JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e."organizationId" = l."organizationId"
                 WHERE l."organizationId" = :org AND %s
                   AND NOT EXISTS (SELECT 1 FROM "Account" a WHERE a.id = l."accountId" AND a."organizationId" = :org)
                 GROUP BY l."accountId"
                 ORDER BY l."accountId\"""".formatted(POSTED), params(null));
        return check(ACCOUNT_CLASSIFICATION, "every account with posted lines belongs to the organisation and has a"
                + " report section (its own or its category's), so the statements and the period close include it",
                null, merge(unclassified, foreign), null);
    }

    // ------------------------------------------------------------------ I5–I7: periods and reversals

    private IntegrityCheck periodCoverage(ZoneId zone) {
        String invariant = "live periods run from 00:00 to 23:59:59.999 (org-local) and do not overlap; every posted"
                + " entry lies in a period (a deleted period still counts when closed or locked, as in period control)";
        Found bounds = find("""
                SELECT 'bounds' AS kind, p.id AS "periodId", p.name AS "periodName", p.status::text AS status,
                       p."startDate", p."endDate", count(*) OVER () AS rows_total
                  FROM "FiscalPeriod" p
                 WHERE p."organizationId" = :org AND p."deletedAt" IS NULL
                   AND (p."startDate"::time <> time '00:00:00' OR p."endDate"::time <> time '23:59:59.999')
                 ORDER BY p."startDate\"""", params(null));
        Found overlaps = find("""
                SELECT 'overlap' AS kind, a.id AS "periodId", a.name AS "periodName", b.id AS "otherPeriodId",
                       b.name AS "otherPeriodName", count(*) OVER () AS rows_total
                  FROM "FiscalPeriod" a
                  JOIN "FiscalPeriod" b ON b."organizationId" = a."organizationId" AND a.id < b.id
                       AND a."startDate" <= b."endDate" AND b."startDate" <= a."endDate" AND b."deletedAt" IS NULL
                 WHERE a."organizationId" = :org AND a."deletedAt" IS NULL
                 ORDER BY a."startDate\"""", params(null));
        long periods = jdbc.sql("SELECT count(*) FROM \"FiscalPeriod\" WHERE \"organizationId\" = ? AND (\"deletedAt\""
                + " IS NULL OR status::text <> 'open')").param(org()).query(Long.class).single();
        if (periods == 0) {
            return check(PERIOD_COVERAGE, invariant, null, merge(bounds, overlaps),
                    "the organisation has no fiscal periods; posting coverage not checked");
        }
        Found uncovered = find("""
                SELECT 'uncovered_day' AS kind, (%s)::date AS "localDate", count(*) AS entries,
                       min(e."entryNumber") AS "firstEntry", max(e."entryNumber") AS "lastEntry",
                       sum(count(*)) OVER () AS failures_total, count(*) OVER () AS rows_total
                  FROM "JournalEntry" e
                 WHERE e."organizationId" = :org AND %s
                   AND NOT EXISTS (SELECT 1 FROM "FiscalPeriod" p WHERE p."organizationId" = :org
                                     AND (p."deletedAt" IS NULL OR p.status::text <> 'open')
                                     AND e."postingDate" BETWEEN %s AND %s)
                 GROUP BY 2
                 ORDER BY 2""".formatted(utcToWall("e.\"postingDate\"", zone), POSTED,
                wallToUtc("p.\"startDate\"", zone), wallToUtc("p.\"endDate\"", zone)), params(null));
        return check(PERIOD_COVERAGE, invariant, null, merge(bounds, overlaps, uncovered), null);
    }

    private IntegrityCheck closedPeriods(ZoneId zone) {
        String periods = """
                WITH per AS (
                  SELECT p.id, p.name, p.status::text AS status, %s AS s, %s AS f
                    FROM "FiscalPeriod" p
                   WHERE p."organizationId" = :org AND p."deletedAt" IS NULL AND p.status::text IN ('closed', 'locked'))
                """.formatted(wallToUtc("date_trunc('day', p.\"startDate\")", zone),
                wallToUtc("(date_trunc('day', p.\"endDate\") + interval '1 day' - interval '1 millisecond')", zone));
        Found pnl = find(periods + """
                SELECT 'pnl_not_zero' AS kind, per.id AS "periodId", per.name AS "periodName", per.status,
                       a.id AS "accountId", a.code, a.name AS "accountName", sum(l."baseDebit" - l."baseCredit") AS net,
                       count(*) OVER () AS rows_total
                  FROM per
                  JOIN "JournalEntry" e ON e."organizationId" = :org AND %s AND e."postingDate" BETWEEN per.s AND per.f
                  JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."organizationId" = :org
                  JOIN "Account" a ON a.id = l."accountId"
                  LEFT JOIN "AccountCategory" cat ON cat.id = a."categoryId"
                 WHERE %s IN %s
                 GROUP BY per.id, per.name, per.status, per.s, a.id, a.code, a.name
                HAVING abs(sum(l."baseDebit" - l."baseCredit")) > :tol
                 ORDER BY per.s, a.code""".formatted(POSTED, SECTION, PNL_SECTIONS), params(TOLERANCE));
        // Closing entries written before the period id was kept as their source id are not matched (false negative).
        Found reversed = find(periods + """
                SELECT 'closing_entry_reversed' AS kind, per.id AS "periodId", per.name AS "periodName", per.status,
                       count(ce.id) AS "reversedClosingEntries", max(ce."entryNumber") AS "closingEntry",
                       count(*) OVER () AS rows_total
                  FROM per
                  JOIN "JournalEntry" ce ON ce."organizationId" = :org AND ce."sourceType" = 'period_close'
                       AND ce."sourceId" = per.id AND ce.status::text = 'reversed'
                 WHERE NOT EXISTS (SELECT 1 FROM "JournalEntry" c WHERE c."organizationId" = :org
                                     AND c."sourceType" = 'period_close' AND c."sourceId" = per.id
                                     AND c.status::text = 'posted')
                 GROUP BY per.id, per.name, per.status, per.s
                 ORDER BY per.s""", params(null));
        return check(CLOSED_PERIODS, "closed or locked period: each profit-and-loss account nets to 0 over the"
                + " period's whole days (first 00:00 to last 23:59:59.999, org-local), and its closing entry is not"
                + " reversed while the period stays closed", TOLERANCE, merge(pnl, reversed), null);
    }

    private IntegrityCheck reversalLinks() {
        Found unlinked = find("""
                SELECT 'reversed_without_mirror' AS kind, e.id AS "journalEntryId", e."entryNumber", e."sourceType",
                       e."reversedEntryId", count(*) OVER () AS rows_total
                  FROM "JournalEntry" e
                 WHERE e."organizationId" = :org AND e.status::text = 'reversed'
                   AND NOT EXISTS (SELECT 1 FROM "JournalEntry" r WHERE r.id = e."reversedEntryId"
                                     AND r."organizationId" = :org AND r."reversalOfId" = e.id
                                     AND r.status::text IN ('posted', 'reversed'))
                 ORDER BY e."postingDate", e."entryNumber\"""", params(null));
        Found orphan = find("""
                SELECT 'orphan_reversal' AS kind, r.id AS "reversalEntryId", r."entryNumber",
                       r."reversalOfId" AS "journalEntryId", o.status::text AS "originalStatus",
                       o."reversedEntryId" AS "originalReversedBy", count(*) OVER () AS rows_total
                  FROM "JournalEntry" r
                  LEFT JOIN "JournalEntry" o ON o.id = r."reversalOfId" AND o."organizationId" = :org
                 WHERE r."organizationId" = :org AND r."reversalOfId" IS NOT NULL
                   AND r.status::text IN ('posted', 'reversed')
                   AND (o.id IS NULL OR o.status::text <> 'reversed' OR o."reversedEntryId" IS DISTINCT FROM r.id)
                 ORDER BY r."postingDate", r."entryNumber\"""", params(null));
        Found duplicate = find("""
                SELECT 'duplicate_reversal' AS kind, r."reversalOfId" AS "journalEntryId", count(*) AS reversals,
                       count(*) OVER () AS rows_total
                  FROM "JournalEntry" r
                 WHERE r."organizationId" = :org AND r."reversalOfId" IS NOT NULL
                   AND r.status::text IN ('posted', 'reversed')
                 GROUP BY r."reversalOfId"
                HAVING count(*) > 1
                 ORDER BY r."reversalOfId\"""", params(null));
        Found mismatch = find("""
                WITH pairs AS (
                  SELECT r."reversalOfId" AS oid, r.id AS rid
                    FROM "JournalEntry" r
                   WHERE r."organizationId" = :org AND r."reversalOfId" IS NOT NULL
                     AND r.status::text IN ('posted', 'reversed'))
                SELECT 'mirror_mismatch' AS kind, p.oid AS "journalEntryId", p.rid AS "reversalEntryId",
                       l."accountId", sum(l."baseDebit" - l."baseCredit") AS net, count(*) OVER () AS rows_total
                  FROM pairs p
                  JOIN "JournalLine" l ON l."journalEntryId" IN (p.oid, p.rid) AND l."organizationId" = :org
                 GROUP BY p.oid, p.rid, l."accountId"
                HAVING sum(l."baseDebit" - l."baseCredit") <> 0
                 ORDER BY p.oid, l."accountId\"""", params(null));
        return check(REVERSAL_LINKS, "a reversed entry has exactly one posted reversal, linked both ways, that"
                + " mirrors it account by account", null, merge(unlinked, orphan, duplicate, mismatch), null);
    }

    // ------------------------------------------------------------------ I11, I9: VAT and inventory

    /**
     * The offset entry of each settlement in force is posted, and output / input VAT of its period, measured as
     * {@code TaxSettlementService} measures it, still equal the settled figures. A difference means something reached
     * the settled period afterwards (a posting racing the settlement, a write that bypassed the VAT lock, a reversed
     * settlement entry) or the tax accounts / organisation time zone changed since. A settlement undone through
     * {@code POST /tax-settlements/{id}/reverse} (finance audit A3) locks nothing, so its figures are not compared; its
     * offset entry must be reversed by a posted reversal entry instead.
     */
    private IntegrityCheck taxLock(ZoneId zone) {
        Found entries = find("""
                SELECT CASE WHEN s."reversedAt" IS NULL THEN 'settlement_entry_not_posted'
                            ELSE 'settlement_reversal_not_posted' END AS kind,
                       s.id AS "settlementId", s."periodFrom", s."periodTo", s."inputTax",
                       CASE WHEN s."reversedAt" IS NULL THEN s."journalEntryId" ELSE s."reversalJournalEntryId" END
                           AS "journalEntryId",
                       e.status::text AS "entryStatus", count(*) OVER () AS rows_total
                  FROM "TaxSettlement" s
                  LEFT JOIN "JournalEntry" e ON e."organizationId" = :org
                       AND e.id = CASE WHEN s."reversedAt" IS NULL THEN s."journalEntryId"
                                       ELSE s."reversalJournalEntryId" END
                 WHERE s."organizationId" = :org
                   AND ((s."journalEntryId" IS NOT NULL AND (e.id IS NULL OR e.status::text <> 'posted'))
                     OR (s."reversedAt" IS NULL AND s."journalEntryId" IS NULL AND s."inputTax" > 0))
                 ORDER BY s."periodTo\"""", params(null));
        // Mappings are read as AccountResolverService.byMapping reads them: one row per key, used even when soft-deleted.
        Found figures = find("""
                WITH recv AS (
                  SELECT "accountId" FROM "AccountMapping"
                   WHERE "organizationId" = :org AND key = 'tax_receivable'),
                outp AS (
                  (SELECT "accountId" FROM "AccountMapping"
                    WHERE "organizationId" = :org AND key = 'tax_payable'
                   UNION SELECT "accountId" FROM "Tax" WHERE "organizationId" = :org AND "accountId" IS NOT NULL)
                  EXCEPT SELECT "accountId" FROM recv),
                mv AS (
                  SELECT s.id,
                         coalesce(-sum(l."baseDebit" - l."baseCredit")
                                  FILTER (WHERE l."accountId" IN (SELECT "accountId" FROM outp)), 0) AS output,
                         coalesce(sum(l."baseDebit" - l."baseCredit")
                                  FILTER (WHERE l."accountId" IN (SELECT "accountId" FROM recv)), 0) AS input
                    FROM "TaxSettlement" s
                    LEFT JOIN ("JournalLine" l
                               JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e."organizationId" = :org
                                    AND e."balanceDate" IS NULL
                                    AND %s AND coalesce(e."sourceType", '') <> 'tax_settlement'
                                    AND coalesce(e.dimensions ->> 'treasuryOperation', '') <> 'tax_payment'
                                    AND NOT EXISTS (SELECT 1 FROM "JournalEntry" o WHERE o.id = e."reversalOfId"
                                          AND (coalesce(o.dimensions ->> 'treasuryOperation', '') = 'tax_payment'
                                            OR coalesce(o."sourceType", '') = 'tax_settlement')))
                           ON l."organizationId" = :org
                          AND l."accountId" IN (SELECT "accountId" FROM outp UNION SELECT "accountId" FROM recv)
                          AND e."postingDate" >= %s AND e."postingDate" <= %s
                   WHERE s."organizationId" = :org AND s."reversedAt" IS NULL
                   GROUP BY s.id)
                SELECT 'settled_figures_changed' AS kind, s.id AS "settlementId", s."periodFrom", s."periodTo",
                       s."outputTax" AS "settledOutputTax", mv.output AS "outputTaxNow",
                       s."inputTax" AS "settledInputTax", mv.input AS "inputTaxNow", count(*) OVER () AS rows_total
                  FROM "TaxSettlement" s
                  JOIN mv ON mv.id = s.id
                 WHERE abs(mv.output - s."outputTax") > :tol OR abs(mv.input - s."inputTax") > :tol
                 ORDER BY s."periodTo\"""".formatted(POSTED, wallToUtc("s.\"periodFrom\"", zone),
                wallToUtc("s.\"periodTo\"", zone)), params(TOLERANCE));
        return check(TAX_LOCK, "every VAT settlement in force has its offset entry posted (an undone one, its reversal),"
                + " and output / input VAT of each settled period still equal the settled figures", TOLERANCE,
                merge(entries, figures), null);
    }

    // ------------------------------------------------------------------ I13: posting-key reuse

    /**
     * I13 (finance audit A6): every posting-key replay whose request differed from the posted entry, until someone who
     * reviewed it sets {@code resolvedAt} on its {@code PostingKeyConflict} row.
     */
    private IntegrityCheck postingKeyReuse() {
        Found f = find("""
                SELECT c.id AS "conflictId", c."postingKey", c."journalEntryId", e."entryNumber", c."sourceType",
                       c."sourceId", c."pairCount", c."createdAt", count(*) OVER () AS rows_total
                  FROM "PostingKeyConflict" c
                  LEFT JOIN "JournalEntry" e ON e.id = c."journalEntryId" AND e."organizationId" = c."organizationId"
                 WHERE c."organizationId" = :org AND c."resolvedAt" IS NULL
                 ORDER BY c."createdAt\"""", params(null));
        return check(POSTING_KEY_REUSE, "a posting key is replayed only with the lines it posted (net base amount per"
                + " account and partner); unresolved PostingKeyConflict rows", null, f, null);
    }

    // ------------------------------------------------------------------ I12: cash drawers

    /**
     * I12 (finance audit gate G1): a closed cash session's own journals moved its drawer account by exactly the counted
     * cash less the opening float. Its own journals are those the session reconciliation already ties to it: the
     * entries of its payments (not cancelled), of its drawer movements without a payment (the movement's entry, else the
     * {@code cash_movement} entry of the movement) and its over / short entry; entries later reversed still count, their
     * mirrors belong to the shift that recorded them. The opening float entry and banking after the close are outside
     * the shift. One row per session that differs, or has no drawer account or count.
     */
    private IntegrityCheck cashDrawers() {
        Found f = find("""
                WITH s AS (
                    SELECT s.id, s.status::text AS status, s."closedAt", s."openingFloat", s."closingCounted",
                           r.name AS register, coalesce(s."drawerAccountId", r."defaultAccountId") AS drawer
                      FROM "CashSession" s
                      LEFT JOIN "CashRegister" r ON r.id = s."cashRegisterId" AND r."organizationId" = s."organizationId"
                     WHERE s."organizationId" = :org AND s.status::text <> 'open'
                ), own AS (
                    SELECT p."cashSessionId" AS sid, p."journalEntryId" AS entry
                      FROM "Payment" p
                     WHERE p."organizationId" = :org AND p."cashSessionId" IS NOT NULL AND p."journalEntryId" IS NOT NULL
                       AND p.status::text <> 'cancelled'
                    UNION
                    SELECT m."cashSessionId", m."journalEntryId"
                      FROM "CashMovement" m
                     WHERE m."organizationId" = :org AND m."paymentId" IS NULL AND m."journalEntryId" IS NOT NULL
                    UNION
                    SELECT m."cashSessionId", e.id
                      FROM "CashMovement" m
                      JOIN "JournalEntry" e ON e."organizationId" = :org AND e."sourceType" = 'cash_movement'
                       AND e."sourceId" = m.id
                     WHERE m."organizationId" = :org AND m."paymentId" IS NULL AND m."journalEntryId" IS NULL
                    UNION
                    SELECT e."sourceId", e.id
                      FROM "JournalEntry" e
                     WHERE e."organizationId" = :org AND e."sourceType" = 'cash_session_variance'
                ), gl AS (
                    SELECT o.sid, sum(l.debit - l.credit) AS amount
                      FROM own o
                      JOIN s ON s.id = o.sid
                      JOIN "JournalEntry" e ON e.id = o.entry AND e.status::text IN ('posted', 'reversed')
                      JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."accountId" = s.drawer
                     GROUP BY o.sid
                )
                SELECT s.id AS "sessionId", s.register, s.status, s."closedAt", s.drawer AS "drawerAccountId",
                       s."openingFloat", s."closingCounted", s."closingCounted" - s."openingFloat" AS cash,
                       coalesce(gl.amount, 0) AS gl,
                       coalesce(gl.amount, 0) - (s."closingCounted" - s."openingFloat") AS difference,
                       count(*) OVER () AS rows_total
                  FROM s
                  LEFT JOIN gl ON gl.sid = s.id
                 WHERE s.drawer IS NULL OR s."closingCounted" IS NULL
                    OR abs(coalesce(gl.amount, 0) - (s."closingCounted" - s."openingFloat")) > :tol
                 ORDER BY s."closedAt" DESC NULLS LAST, s.id""", params(TOLERANCE));
        return check(CASH_DRAWERS, "a closed cash session's own journals (payments, drawer movements, over / short)"
                + " moved its drawer account by its counted cash less its opening float", TOLERANCE, f, null);
    }

    // ------------------------------------------------------------------ I29: drawers of other currencies

    /**
     * I29 (ADR-S106, reconciliation gate MC-3.5): the drawers a till keeps in a currency other than the company's. I12
     * ties the company-currency drawer of a shift; this is the same for each other currency, in that currency. Three
     * things can be wrong: a drawer holds less than nothing; a drawer movement of a shift ({@code CashCurrencyMovement})
     * is not what its journal entry put on the drawer account, in the currency or in value (or has no entry); a counted
     * shift's own journals (the entries of its movements and its over / short entry) did not move the drawer by the
     * count less the opening float. The opening entry and banking after the close are outside the shift, as in I12; a
     * drawer left uncounted (an offline close) has nothing to tie until it is counted.
     */
    private IntegrityCheck currencyDrawers() {
        String invariant = "no drawer of another currency holds less than nothing; each drawer movement of a shift is"
                + " its journal entry's lines on the drawer, in the currency and in value; a counted shift's own journals"
                + " moved each drawer by its count less its opening float";
        if (!exists("SELECT 1 FROM \"CashSessionCurrency\" WHERE \"organizationId\" = ?", org())
                && !exists("SELECT 1 FROM \"CashCurrencyMovement\" WHERE \"organizationId\" = ?", org())) {
            return skipped(CURRENCY_DRAWERS, invariant, TOLERANCE, "no till of the organisation holds another currency");
        }
        Found negative = find("""
                SELECT 'negative balance' AS problem, NULL::text AS "sessionId", a.code AS "accountCode",
                       d."currencyCode" AS currency, NULL::text AS "journalEntryId", NULL::numeric AS expected,
                       b.amount AS gl, count(*) OVER () AS rows_total
                  FROM (SELECT c."accountId", c."currencyCode" FROM "CashSessionCurrency" c
                         WHERE c."organizationId" = :org
                        UNION
                        SELECT m."accountId", m."currencyCode" FROM "CashCurrencyMovement" m
                         WHERE m."organizationId" = :org) d
                  JOIN "Account" a ON a.id = d."accountId"
                  CROSS JOIN LATERAL (
                       SELECT coalesce(sum(l.debit - l.credit), 0) AS amount
                         FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                        WHERE l."organizationId" = :org AND l."accountId" = d."accountId"
                          AND upper(l."currencyId") = upper(d."currencyCode") AND %s) b
                 WHERE b.amount < -:tol
                 ORDER BY a.code, d."currencyCode\"""".formatted(POSTED), params(TOLERANCE));
        Found movements = find("""
                WITH m AS (
                    SELECT m."journalEntryId" AS entry, m."accountId", m."currencyCode", min(m."cashSessionId") AS sid,
                           sum(CASE WHEN m."movementType" IN ('sale', 'pay_in', 'adjustment') THEN m.amount
                                    ELSE -m.amount END) AS amount,
                           sum(CASE WHEN m."movementType" IN ('sale', 'pay_in', 'adjustment') THEN m."baseAmount"
                                    ELSE -m."baseAmount" END) AS value
                      FROM "CashCurrencyMovement" m
                     WHERE m."organizationId" = :org
                     GROUP BY m."journalEntryId", m."accountId", m."currencyCode"
                )
                SELECT 'movement differs from its journal entry' AS problem, m.sid AS "sessionId",
                       a.code AS "accountCode", m."currencyCode" AS currency, m.entry AS "journalEntryId",
                       m.amount AS expected, coalesce(gl.amount, 0) AS gl, count(*) OVER () AS rows_total
                  FROM m
                  JOIN "Account" a ON a.id = m."accountId"
                  LEFT JOIN LATERAL (
                       SELECT sum(l.debit - l.credit) AS amount, sum(l."baseDebit" - l."baseCredit") AS value
                         FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                        WHERE e.id = m.entry AND l."accountId" = m."accountId"
                          AND upper(l."currencyId") = upper(m."currencyCode") AND %s) gl ON true
                 WHERE abs(m.amount - coalesce(gl.amount, 0)) > :tol OR abs(m.value - coalesce(gl.value, 0)) > :tol
                 ORDER BY a.code, m."currencyCode", m.entry""".formatted(POSTED), params(TOLERANCE));
        Found counted = find("""
                WITH c AS (
                    SELECT c.id, c."cashSessionId", c."currencyCode", c."accountId", c."openingFloat",
                           c."closingCounted", c."varianceJournalEntryId"
                      FROM "CashSessionCurrency" c
                     WHERE c."organizationId" = :org AND c."closingCounted" IS NOT NULL
                ), own AS (
                    SELECT c.id AS cid, m."journalEntryId" AS entry
                      FROM c
                      JOIN "CashCurrencyMovement" m ON m."cashSessionId" = c."cashSessionId"
                       AND m."currencyCode" = c."currencyCode" AND m."journalEntryId" IS NOT NULL
                    UNION
                    SELECT c.id, c."varianceJournalEntryId" FROM c WHERE c."varianceJournalEntryId" IS NOT NULL
                ), gl AS (
                    SELECT o.cid, sum(l.debit - l.credit) AS amount
                      FROM own o
                      JOIN c ON c.id = o.cid
                      JOIN "JournalEntry" e ON e.id = o.entry AND e.status::text IN ('posted', 'reversed')
                      JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."accountId" = c."accountId"
                       AND upper(l."currencyId") = upper(c."currencyCode")
                     GROUP BY o.cid
                )
                SELECT 'count differs from the shift''s journals' AS problem, c."cashSessionId" AS "sessionId",
                       a.code AS "accountCode", c."currencyCode" AS currency, NULL::text AS "journalEntryId",
                       c."closingCounted" - c."openingFloat" AS expected, coalesce(gl.amount, 0) AS gl,
                       count(*) OVER () AS rows_total
                  FROM c
                  JOIN "Account" a ON a.id = c."accountId"
                  LEFT JOIN gl ON gl.cid = c.id
                 WHERE abs(coalesce(gl.amount, 0) - (c."closingCounted" - c."openingFloat")) > :tol
                 ORDER BY c."cashSessionId", c."currencyCode\"""", params(TOLERANCE));
        return check(CURRENCY_DRAWERS, invariant, TOLERANCE, merge(negative, movements, counted), "amounts are in the"
                + " drawer's currency; the same checks per drawer and shift: GET /pos/reports/currency-reconciliation");
    }

    // ------------------------------------------------------------------ I8: AR / AP sub-ledgers

    /**
     * I8 (finance audit A5): each side's sub-ledger against its control accounts as of today, org-local — one row per
     * partner that differs (difference = sub-ledger − GL, as the reconciliation reports show it), plus a total row when
     * the totals differ though no single partner does.
     */
    private IntegrityCheck arApTieOut() {
        String invariant = "customer / supplier sub-ledger (open items at their posting rate less unapplied payments,"
                + " base currency) = receivable / payable control accounts, per partner and in total";
        SubledgerTieOut tieOut = tieOuts.getIfAvailable();
        if (tieOut == null) {
            return skipped(AR_AP_TIEOUT, invariant, SubledgerTieOut.TOLERANCE, "no sub-ledger tie-out is available");
        }
        try {
            LocalDate today = LocalDate.now(AccountingDay.zone(jdbc, org()));
            List<Map<String, Object>> rows = new ArrayList<>();
            long failures = 0;
            for (String side : List.of("AR", "AP")) {
                SubledgerTieOut.Measure m = tieOut.measure(side, today);
                for (SubledgerTieOut.PartnerDifference d : m.differences()) {
                    failures++;
                    if (rows.size() < ROW_LIMIT) {
                        rows.add(render(row("side", side, "partnerId", d.partnerId(), "partner", d.partner(),
                                "subledger", d.subledger(), "gl", d.gl(), "difference", d.difference())));
                    }
                }
                if (m.differences().isEmpty() && !m.balanced()) {
                    failures++;
                    rows.add(render(row("side", side, "partnerId", null, "partner", "(total)", "subledger",
                            m.subledger(), "gl", m.gl(), "difference", m.subledger().subtract(m.gl()))));
                }
            }
            return check(AR_AP_TIEOUT, invariant, SubledgerTieOut.TOLERANCE, new Found(failures, failures > rows.size(),
                    rows), "as of " + today);
        } catch (RuntimeException e) {
            log.warn("[ledger-integrity] AR/AP tie-out failed for {}: {}", org(), e.toString());
            String why = e instanceof ApiException ? e.getMessage() : "see the server log";
            return new IntegrityCheck(AR_AP_TIEOUT, false, false, invariant, SubledgerTieOut.TOLERANCE, 0, false,
                    List.of(), "the tie-out could not be computed: " + why);
        }
    }

    // ------------------------------------------------------------------ I10: fixed assets

    /**
     * I10 (finance audit gate G1): the fixed-asset register against the fixed-asset accounts as of today, org-local —
     * one row per line (cost, accumulated depreciation and impairment) that differs.
     */
    private IntegrityCheck fixedAssets() {
        String invariant = "fixed-asset register (cost with revaluations; posted depreciation and impairment) = the"
                + " fixed-asset cost and accumulated depreciation / impairment accounts (the fixed asset reconciliation)";
        FixedAssetTieOut tieOut = assetTieOuts.getIfAvailable();
        if (tieOut == null) {
            return skipped(FIXED_ASSETS, invariant, FixedAssetTieOut.TOLERANCE, "no fixed-asset tie-out is available");
        }
        try {
            LocalDate today = LocalDate.now(AccountingDay.zone(jdbc, org()));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (FixedAssetTieOut.Line l : tieOut.measure(today)) {
                if (!l.ties()) {
                    rows.add(render(row("line", l.line(), "label", l.label(), "register", l.register(), "gl", l.gl(),
                            "difference", l.difference())));
                }
            }
            return check(FIXED_ASSETS, invariant, FixedAssetTieOut.TOLERANCE, new Found(rows.size(), false, rows),
                    "as of " + today);
        } catch (RuntimeException e) {
            log.warn("[ledger-integrity] fixed-asset tie-out failed for {}: {}", org(), e.toString());
            String why = e instanceof ApiException ? e.getMessage() : "see the server log";
            return new IntegrityCheck(FIXED_ASSETS, false, false, invariant, FixedAssetTieOut.TOLERANCE, 0, false,
                    List.of(), "the tie-out could not be computed: " + why);
        }
    }

    private IntegrityCheck inventoryGl() {
        String invariant = "inventory valuation = inventory GL accounts (the inventory GL tie-out)";
        try {
            if (!settings.resolveBool("inventory.glTieOut.enabled", SettingContext.EMPTY)) {
                return skipped(INVENTORY_GL, invariant, null, "inventory.glTieOut.enabled is off");
            }
            Boolean stock = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"StockItem\" WHERE \"organizationId\" = ?)")
                    .param(org()).query(Boolean.class).single();
            if (!Boolean.TRUE.equals(stock)) {
                return skipped(INVENTORY_GL, invariant, null, "the organisation holds no stock");
            }
            Number configured = settings.resolveNumber("inventory.glTieOut.tolerance", SettingContext.EMPTY);
            double tolerance = Math.max(0, configured == null ? 1 : configured.doubleValue());
            Map<String, Object> t = valuation.glTieOut(null, tolerance);
            boolean within = Boolean.TRUE.equals(t.get("withinTolerance"));
            List<Map<String, Object>> rows = within ? List.of()
                    : List.of(row("asOf", String.valueOf(t.get("asOf")), "subledgerValue", t.get("subledgerValue"),
                            "glBalance", t.get("glBalance"), "variance", t.get("variance")));
            return check(INVENTORY_GL, invariant, new BigDecimal(JsNumbers.toJsString(tolerance)),
                    new Found(within ? 0 : 1, false, rows), null);
        } catch (RuntimeException e) {
            log.warn("[ledger-integrity] inventory GL tie-out failed for {}: {}", org(), e.toString());
            String why = e instanceof ApiException ? e.getMessage() : "see the server log";
            return new IntegrityCheck(INVENTORY_GL, false, false, invariant, null, 0, false, List.of(),
                    "the tie-out could not be computed: " + why);
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * SQL for a stored org-local wall-clock column as the UTC timestamp it denotes. A fixed offset goes through interval
     * arithmetic: Postgres reads a text offset such as {@code '+03:00'} in {@code AT TIME ZONE} as a POSIX zone, with
     * the sign inverted.
     */
    public static String wallToUtc(String column, ZoneId zone) {
        if (AccountingDay.isUtc(zone)) {
            return column;
        }
        if (zone.normalized() instanceof ZoneOffset offset) {
            return "(" + column + " - interval '" + offset.getTotalSeconds() + " seconds')";
        }
        return "(" + column + " AT TIME ZONE '" + zoneId(zone) + "' AT TIME ZONE 'UTC')";
    }

    /** SQL for a UTC timestamp column as the org-local wall clock (the inverse of {@link #wallToUtc}). */
    public static String utcToWall(String column, ZoneId zone) {
        if (AccountingDay.isUtc(zone)) {
            return column;
        }
        if (zone.normalized() instanceof ZoneOffset offset) {
            return "(" + column + " + interval '" + offset.getTotalSeconds() + " seconds')";
        }
        return "(" + column + " AT TIME ZONE 'UTC' AT TIME ZONE '" + zoneId(zone) + "')";
    }

    /** A region id, checked before it is inlined (letters, digits, {@code / _ + -}). */
    private static String zoneId(ZoneId zone) {
        String id = zone.getId();
        if (!id.matches("[A-Za-z0-9/_+\\-]+")) {
            throw new IllegalArgumentException("Unexpected zone id: " + id);
        }
        return id;
    }

    private static Map<String, Object> params(BigDecimal tolerance) {
        Map<String, Object> p = new HashMap<>();
        p.put("org", org());
        if (tolerance != null) {
            p.put("tol", tolerance);
        }
        return p;
    }

    /**
     * Rows of {@code sql}, at most {@value #ROW_LIMIT}. The query selects {@code rows_total} (all its rows) and, when a
     * row stands for several failures, {@code failures_total}.
     */
    private Found find(String sql, Map<String, Object> params) {
        List<Map<String, Object>> found = SqlRows.list(jdbc.sql(sql + " LIMIT " + ROW_LIMIT).params(params));
        if (found.isEmpty()) {
            return new Found(0, false, List.of());
        }
        Map<String, Object> first = found.getFirst();
        long rowsTotal = ((Number) first.get("rows_total")).longValue();
        Object failures = first.get("failures_total");
        List<Map<String, Object>> rows = new ArrayList<>(found.size());
        for (Map<String, Object> r : found) {
            Map<String, Object> out = new LinkedHashMap<>(r);
            out.remove("rows_total");
            out.remove("failures_total");
            rows.add(render(out));
        }
        return new Found(failures == null ? rowsTotal : ((Number) failures).longValue(), rowsTotal > rows.size(), rows);
    }

    private static Found merge(Found... parts) {
        long failures = 0;
        boolean truncated = false;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Found f : parts) {
            failures += f.failures();
            truncated |= f.truncated();
            for (Map<String, Object> r : f.rows()) {
                if (rows.size() < ROW_LIMIT) {
                    rows.add(r);
                } else {
                    truncated = true;
                }
            }
        }
        return new Found(failures, truncated, rows);
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    /** Decimals as exact decimal strings, like the other accounting reports. */
    private static Map<String, Object> render(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> out.put(k, v instanceof BigDecimal b ? JsNumbers.dec(b) : v));
        return out;
    }

    private static IntegrityCheck check(String key, String invariant, BigDecimal tolerance, Found f, String note) {
        return new IntegrityCheck(key, f.failures() == 0, false, invariant, tolerance, f.failures(), f.truncated(),
                f.rows(), note);
    }

    private static IntegrityCheck skipped(String key, String invariant, BigDecimal tolerance, String note) {
        return new IntegrityCheck(key, true, true, invariant, tolerance, 0, false, List.of(), note);
    }
}
