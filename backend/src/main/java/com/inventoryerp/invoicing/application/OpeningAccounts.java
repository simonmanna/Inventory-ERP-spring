package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.InventoryValuationService;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TreasuryGuards;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * ADR-S108: which accounts take an old balance of their own, and as what: money in the bank, cash, tax, or any other
 * account. Reads only.
 *
 * <p>An account that a register keeps takes none. The customers' debts, the stock, the asset register and the gift
 * cards are lists that must add up to their account, every night. An amount written straight on such an account could
 * never be found in its list. Those balances come in through their own register.
 */
@Component
class OpeningAccounts {

    /** Accounts of taxes that somebody else is owed, by the mapping they are set under. */
    private static final String TAX_KEYS = "('tax_payable', 'tax_receivable', 'withholding_payable',"
            + " 'withholding_receivable', 'paye_payable', 'local_service_tax_payable')";

    private static final Set<String> CASH_CATEGORIES = Set.of("cash", "petty_cash");

    private static final String ADVANCES = "customer_deposit";

    private static final String UNEARNED = "sales that are not earned yet";

    /** What an account is for whose amounts the system keeps one by one, by the mapping it is set under. */
    private static final Map<String, String> KEPT = Map.ofEntries(
            Map.entry(ADVANCES, "advances of customers"),
            Map.entry("customer_refundable_deposit", "refundable deposits of customers"),
            Map.entry("store_credit", "store credit"),
            Map.entry("gift_card", "gift cards"),
            Map.entry("gift_card_liability", "gift cards"),
            Map.entry("pos_tips_payable", "tips at the tills"),
            Map.entry("rental_deposit", "rental deposits"),
            Map.entry("unbilled_receivable", "deliveries that are not billed yet"),
            Map.entry("unearned_revenue", UNEARNED),
            Map.entry("grni_accrued", "goods receipts that are not billed yet"),
            Map.entry("landed_cost_clearing", "landed cost vouchers"),
            Map.entry("landed_cost_accrual", "landed cost vouchers"),
            Map.entry("employee_reimbursement_payable", "expenses paid by employees"),
            Map.entry("expense_advance", "expense advances of employees"),
            Map.entry("net_pay_payable", "payroll"),
            Map.entry("wip", "production orders"),
            Map.entry("stock_in_transit", "stock that is on its way"),
            Map.entry("project_wip", "projects"),
            Map.entry("construction_in_progress", "projects the company builds for itself"),
            Map.entry("contract_asset_unbilled", "contracts of projects"),
            Map.entry("contract_asset_retention", "contracts of projects"),
            Map.entry("contract_billings", "contracts of projects"),
            Map.entry("contract_advances", "contracts of projects"),
            Map.entry("retention_payable", "contracts of projects"),
            Map.entry("subcontract_clearing", "contracts of projects"),
            Map.entry("onerous_provision", "contracts of projects"));

    /**
     * How the accounts of the company are used now; read once for all lines of an entry.
     *
     * @param needs what every entry on an account has to name, such as a cost center, by account
     */
    record Uses(Map<String, String> kept, Set<String> stock, Set<String> assets, Set<String> taxes,
            Map<String, String> needs) {}

    private final JdbcClient jdbc;
    private final AccountResolverService accounts;
    private final InventoryValuationService valuation;
    private final PostingService posting;

    OpeningAccounts(JdbcClient jdbc, AccountResolverService accounts, InventoryValuationService valuation,
            PostingService posting) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.valuation = valuation;
        this.posting = posting;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    Uses uses() {
        Map<String, String> kept = new HashMap<>();
        record Mapped(String key, String accountId) {}
        jdbc.sql("SELECT key, \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS"
                + " NULL ORDER BY key").param(org()).query((rs, n) -> new Mapped(rs.getString(1), rs.getString(2)))
                .list().stream().filter(m -> KEPT.containsKey(m.key()))
                .forEach(m -> kept.putIfAbsent(m.accountId(), KEPT.get(m.key())));
        jdbc.sql("SELECT DISTINCT \"liabilityAccountId\" FROM \"SalesRevenueDeferral\" WHERE \"organizationId\" = ?")
                .param(org()).query(String.class).list().forEach(id -> kept.putIfAbsent(id, UNEARNED));
        Set<String> assets = new HashSet<>(jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE"
                        + " \"organizationId\" = :org AND key IN ('fixed_asset_valuation', 'accumulated_depreciation',"
                        + " 'accumulated_impairment') AND \"deletedAt\" IS NULL UNION SELECT x.account FROM"
                        + " \"AssetCategory\" c CROSS JOIN LATERAL (VALUES (c.\"assetAccountId\"),"
                        + " (c.\"accumulatedDepreciationAccountId\")) x (account) WHERE c.\"organizationId\" = :org AND"
                        + " c.\"deletedAt\" IS NULL AND x.account IS NOT NULL").param("org", org()).query(String.class)
                .list());
        Set<String> taxes = new HashSet<>(jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE"
                        + " \"organizationId\" = :org AND key IN " + TAX_KEYS + " AND \"deletedAt\" IS NULL UNION"
                        + " SELECT \"accountId\" FROM \"Tax\" WHERE \"organizationId\" = :org AND \"deletedAt\" IS NULL"
                        + " AND \"accountId\" IS NOT NULL").param("org", org()).query(String.class).list());
        Map<String, String> needs = new HashMap<>();
        jdbc.sql("SELECT r.\"accountId\", coalesce(d.name, r.dimension) FROM \"AccountDimensionRule\" r LEFT JOIN"
                + " \"AnalyticDimension\" d ON d.\"organizationId\" = r.\"organizationId\" AND d.code = r.dimension"
                + " WHERE r.\"organizationId\" = ? AND r.rule = 'required' AND (r.dimension = 'costCenter' OR d.id IS"
                + " NOT NULL) ORDER BY r.dimension").param(org()).query((rs, n) -> new Mapped(rs.getString(1),
                        rs.getString(2))).list().forEach(r -> needs.putIfAbsent(r.key(), "costCenter".equals(
                                r.accountId()) ? "cost center" : r.accountId()));
        return new Uses(kept, new HashSet<>(valuation.inventoryAccountIds()), assets, taxes, needs);
    }

    /** Why account {@code a} takes no old balance of its own, or null when it does. */
    String refusal(AccountMeta a, Uses u) {
        String name = "Account " + a.code() + " " + a.name();
        boolean tax = u.taxes().contains(a.id()); // input VAT is often a kind of receivable
        if ("ar".equals(a.controlAccountType()) || "receivable".equals(a.categoryKey()) && !tax) {
            return name + " holds what customers owe: enter it for each customer";
        }
        if ("ap".equals(a.controlAccountType()) || "payable".equals(a.categoryKey()) && !tax) {
            return name + " holds what is owed to suppliers: enter it for each supplier";
        }
        if (u.stock().contains(a.id())) {
            return name + " holds the stock: bring old stock in with an opening count or the import of opening stock";
        }
        if (u.assets().contains(a.id())) {
            return name + " holds the fixed assets: bring old assets in with the import of the asset register";
        }
        String kept = u.kept().get(a.id());
        if (KEPT.get(ADVANCES).equals(kept)) {
            return name + " holds what customers paid in advance: enter it for each customer";
        }
        if (kept != null) {
            return name + " is for " + kept + ". The system keeps those one by one, and an old total would not be among"
                    + " them: choose or create another account for it.";
        }
        if ("equity".equals(a.classification())) {
            return name + " is equity: the owner's capital is what remains once everything else has been entered";
        }
        if (!a.allowManualPosting() && !tax) {
            return name + " does not allow manual posting";
        }
        if (u.needs().containsKey(a.id())) {
            return name + " asks for a " + u.needs().get(a.id()) + " with every entry, and an old balance has none:"
                    + " choose or create another account for it";
        }
        return posting.openingRefusal(a.id());
    }

    /** What an old balance on this account is entered as. */
    static OpeningArea area(AccountMeta a, Uses u) {
        return CASH_CATEGORIES.contains(a.categoryKey()) ? OpeningArea.CASH : a.isCashEquivalent() ? OpeningArea.BANK
                : u.taxes().contains(a.id()) || "tax".equals(a.categoryKey()) ? OpeningArea.TAX : OpeningArea.ACCOUNT;
    }

    /** The currency an account of money is kept in; null = the company's own, or no account of money. */
    ForeignCash.Denomination heldIn(AccountMeta a) {
        return a.isCashEquivalent() ? ForeignCash.of(jdbc, org(), a.id()) : null;
    }

    // ------------------------------------------------------------------ the drawer of a till

    /** What whoever enters the cash of a till should know, or null: its shift is open, or it was counted already. */
    String drawerWarning(AccountMeta a) {
        String till = TreasuryGuards.openShiftOn(jdbc, org(), a.id(), false);
        if (till != null) {
            return openShift(till, a.code() + " " + a.name()) + " It can be posted once that shift is closed.";
        }
        // Counting more than the ledger knew brought the money in from a cash account, or from cash clearing.
        return jdbc.sql("SELECT o.code || ' ' || o.name FROM \"JournalEntry\" e JOIN \"JournalLine\" l ON"
                        + " l.\"journalEntryId\" = e.id JOIN \"JournalLine\" f ON f.\"journalEntryId\" = e.id JOIN"
                        + " \"Account\" o ON o.id = f.\"accountId\" WHERE e.\"organizationId\" = ? AND e.\"sourceType\""
                        + " = 'cash_session_opening' AND e.status::text = 'posted' AND l.\"accountId\" = ? AND"
                        + " l.\"baseDebit\" > 0 AND f.\"baseCredit\" > 0 GROUP BY o.id, o.code, o.name ORDER BY"
                        + " sum(f.\"baseCredit\") DESC, o.code LIMIT 1").params(org(), a.id()).query(String.class)
                .optional().map(from -> "A shift has been opened on this till since the cut-off date, and what was"
                        + " counted then came from " + from + ". If that was old cash, enter it there instead, or it"
                        + " counts twice.").orElse(null);
    }

    private static String openShift(String till, String account) {
        return "A shift is open on till " + till + ", and it counts everything that goes through " + account + ".";
    }

    /**
     * Before the cash of a till is posted or taken back: refused while a shift is open there, and none is opened until
     * the caller is done.
     */
    void assertNoOpenShift(Collection<String> accountIds) {
        for (String id : new TreeSet<>(accountIds)) {
            String till = TreasuryGuards.openShiftOn(jdbc, org(), id, true);
            if (till != null) {
                AccountMeta a = accounts.metaById(id);
                throw ApiException.conflict(openShift(till, a.code() + " " + a.name()) + " Close that shift first.");
            }
        }
    }

    /** The accounts that take an old balance now, by code. */
    List<AccountMeta> open(Uses u) {
        List<String> ids = jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " AND \"isActive\" AND \"isPostable\" ORDER BY code").param(org()).query(String.class).list();
        return accounts.meta(ids).values().stream().filter(a -> refusal(a, u) == null).toList();
    }
}
