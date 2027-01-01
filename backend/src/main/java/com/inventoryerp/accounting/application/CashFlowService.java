package com.inventoryerp.accounting.application;

import static com.inventoryerp.accounting.application.PostingService.plain;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Money accounts and explicit treasury operations (port of {@code cash-flow.service.ts}): payment-account
 * listing with balances / today's flow / restrictions, deposits and withdrawals constrained by operation type,
 * per-account transactions with running balances and the org-wide movement log.
 */
@Service
public class CashFlowService {

    private record Operation(String key, String label, List<String> classifications) {}

    private static final List<Operation> DEPOSIT_OPERATIONS = List.of(
            new Operation("owner_contribution", "Owner contribution", List.of("equity")),
            new Operation("loan_received", "Loan received", List.of("liability")),
            new Operation("other_income", "Other income (non-sales)", List.of("revenue")),
            new Operation("refund_received", "Refund received from supplier", List.of("expense")));

    private static final List<Operation> WITHDRAWAL_OPERATIONS = List.of(
            new Operation("owner_drawing", "Owner drawing", List.of("equity")),
            new Operation("bank_charge", "Bank / provider charge", List.of("expense")),
            new Operation("expense", "Direct expense", List.of("expense")),
            new Operation("loan_repayment", "Loan repayment", List.of("liability")),
            new Operation("tax_payment", "Tax payment", List.of("liability")));

    private static final Map<String, String> PAYMENT_TYPE_TO_CATEGORY = Map.of("cash", "cash", "bank", "bank",
            "mobile_money", "mobile_money", "petty_cash", "petty_cash");

    /** Deposit / withdrawal body. */
    public record OperationInput(String accountId, String counterpartAccountId, String operationType, BigDecimal amount,
            String description, String date, BigDecimal exchangeRate) {

        public OperationInput(String accountId, String counterpartAccountId, String operationType, BigDecimal amount,
                String description, String date) {
            this(accountId, counterpartAccountId, operationType, amount, description, date, null);
        }
    }

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final AccountResolverService accounts;
    private final AuditService audit;
    private final CurrencyService currency;
    private final AccountDeterminationService determination;
    private final AccountService accountService;

    public CashFlowService(JdbcClient jdbc, PostingService posting, AccountResolverService accounts, AuditService audit,
            CurrencyService currency, AccountDeterminationService determination, AccountService accountService) {
        this.jdbc = jdbc;
        this.posting = posting;
        this.accounts = accounts;
        this.audit = audit;
        this.currency = currency;
        this.determination = determination;
        this.accountService = accountService;
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String fixed2(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** Payment (cash-equivalent) accounts with balances, today's flow, registers, POS methods and restrictions. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getCashAccounts() {
        String orgId = TenantContext.organizationId();
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT a.*, c.key AS cat_key FROM \"Account\" a"
                + " JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ? AND c.\"isCashEquivalent\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL ORDER BY a.\"sortOrder\" ASC, a.code ASC").param(orgId));
        Map<String, BigDecimal> balance = new HashMap<>();
        Map<String, Object> lastActivity = new HashMap<>();
        for (Map<String, Object> g : SqlRows.list(jdbc.sql("SELECT l.\"accountId\", sum(l.\"baseDebit\") AS d, sum(l.\"baseCredit\") AS c,"
                + " max(l.\"createdAt\") AS last FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\""
                + " WHERE l.\"organizationId\" = ? AND l.\"accountId\" IN (" + MONEY_ACCOUNT_IDS + ") AND e.status::text IN"
                + " ('posted', 'reversed') GROUP BY l.\"accountId\"").params(orgId, orgId))) {
            balance.put((String) g.get("accountId"), SqlRows.dec(g, "d").subtract(SqlRows.dec(g, "c")));
            lastActivity.put((String) g.get("accountId"), g.get("last"));
        }
        Map<String, Object> org = SqlRows.one(jdbc.sql("SELECT \"currencyCode\", timezone FROM \"Organization\" WHERE id = ?").param(orgId));
        ZoneId zone = OrgDates.orgTimezone(jdbc, orgId);
        Instant[] today = OrgDates.zonedDayRange(OrgDates.orgToday(zone, Instant.now()), zone);
        Map<String, BigDecimal[]> todayMap = new HashMap<>();
        for (Map<String, Object> t : SqlRows.list(jdbc.sql("SELECT l.\"accountId\", sum(l.\"baseDebit\") AS d, sum(l.\"baseCredit\") AS c"
                + " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ?"
                + " AND l.\"accountId\" IN (" + MONEY_ACCOUNT_IDS + ")"
                + " AND e.status::text IN ('posted', 'reversed') AND e.\"postingDate\" >= ? AND e.\"postingDate\" < ?"
                + LedgerQueries.MOVEMENTS + " GROUP BY l.\"accountId\"").params(orgId, orgId,
                FiscalPeriodControl.ts(today[0]),
                        FiscalPeriodControl.ts(today[1])))) {
            todayMap.put((String) t.get("accountId"), new BigDecimal[] {SqlRows.dec(t, "d"), SqlRows.dec(t, "c")});
        }
        Map<String, List<Map<String, Object>>> methodsOf = new HashMap<>();
        for (Map<String, Object> m : SqlRows.list(jdbc.sql("SELECT id, code, label, kind, \"isActive\", \"accountId\" FROM \"PosPaymentMethod\""
                + " WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"accountId\" IS NOT NULL"
                + " ORDER BY \"sortOrder\" ASC, label ASC").param(orgId))) {
            methodsOf.computeIfAbsent((String) m.get("accountId"), k -> new ArrayList<>())
                    .add(body("id", m.get("id"), "code", m.get("code"), "label", m.get("label"), "kind", m.get("kind"),
                            "isActive", m.get("isActive")));
        }
        Set<String> openDrawerIds = new HashSet<>(jdbc.sql("SELECT \"drawerAccountId\" FROM \"CashSession\" WHERE \"organizationId\" = ?"
                + " AND status = 'open' AND \"drawerAccountId\" IS NOT NULL").param(orgId).query(String.class).list());
        // ADR-S106: the drawer a register keeps for another currency is a drawer like its own
        Set<String> currencyDrawerIds = new HashSet<>(jdbc.sql("SELECT m.\"accountId\" FROM"
                + " \"CashRegisterCurrencyAccount\" m JOIN \"CashRegister\" r ON r.id = m.\"cashRegisterId\""
                + " WHERE m.\"organizationId\" = ? AND r.\"deletedAt\" IS NULL").param(orgId).query(String.class).list());
        Object baseCurrency = org == null ? null : org.get("currencyCode");
        Map<String, List<Map<String, Object>>> registersOf = new HashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT id, name, code, \"isActive\", \"defaultAccountId\" FROM"
                + " \"CashRegister\" WHERE \"organizationId\" = ? AND \"defaultAccountId\" IS NOT NULL AND \"deletedAt\" IS NULL"
                + " ORDER BY name ASC, id ASC").param(orgId))) {
            registersOf.computeIfAbsent((String) r.remove("defaultAccountId"), k -> new ArrayList<>()).add(r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : rows) {
            String id = (String) a.get("id");
            List<Map<String, Object>> registers = registersOf.getOrDefault(id, List.of());
            boolean isDrawer = !registers.isEmpty() || openDrawerIds.contains(id)
                    || currencyDrawerIds.contains(id);
            BigDecimal[] t = todayMap.get(id);
            BigDecimal bal = balance.get(id);
            // only an account with a currency of its own can be foreign
            ForeignCash.Denomination fx = a.get("currencyId") == null || a.get("currencyId").equals(baseCurrency) ? null
                    : ForeignCash.of(jdbc, orgId, id);
            Map<String, Object> row = body("id", id, "code", a.get("code"), "name", a.get("name"), "accountType", a.get("cat_key"),
                    "currencyId", a.get("currencyId"), "currencyCode", a.get("currencyId") != null ? a.get("currencyId") : baseCurrency,
                    "baseCurrency", baseCurrency, "bankName", a.get("bankName"), "accountNumber", a.get("accountNumber"),
                    "isDefault", a.get("isDefault"), "balance", bal == null ? "0" : plain(bal),
                    "cashRegister", registers.isEmpty() ? null : registers.getFirst(), "registers", registers,
                    "posMethods", methodsOf.getOrDefault(id, List.of()), "restrictions", isDrawer ? List.of("drawer") : List.of(),
                    "lastActivityAt", lastActivity.get(id), "todayIn", fixed2(t == null ? BigDecimal.ZERO : t[0]),
                    "todayOut", fixed2(t == null ? BigDecimal.ZERO : t[1]));
            // R-8 (ADR-S076): a foreign account's balance in its own currency; "balance" stays functional
            row.put("foreignBalance", fx == null ? null : plain(ForeignCash.balance(jdbc, orgId, id, fx.currency())
                    .foreign()));
            row.put("currencyState", fx == null ? "functional" : fx.designated() ? "designated" : "undesignated");
            out.add(row);
        }
        return out;
    }

    /** Ids of the company's money accounts, so balances never sum the rest of the ledger; takes the organisation id. */
    private static final String MONEY_ACCOUNT_IDS = "SELECT ma.id FROM \"Account\" ma JOIN \"AccountCategory\" mc ON mc.id ="
            + " ma.\"categoryId\" WHERE ma.\"organizationId\" = ? AND mc.\"isCashEquivalent\"";

    /** The stored code of a known currency; an unknown one would leave the account unusable for posting. */
    private String knownCurrency(Object currency) {
        if (currency == null || String.valueOf(currency).isBlank()) {
            return null;
        }
        return jdbc.sql("SELECT code FROM \"Currency\" WHERE upper(code) = upper(?) LIMIT 1").param(String.valueOf(currency)
                .trim()).query(String.class).optional().orElseThrow(() -> ApiException.badRequest("Currency "
                        + currency + " is not known"));
    }

    /** What the audit trail keeps of a money account; of its bank account number only the last four characters. */
    private static Map<String, Object> auditView(Map<String, Object> a) {
        Object number = a.get("accountNumber");
        String text = number == null ? null : number.toString();
        return body("code", a.get("code"), "name", a.get("name"), "currencyId", a.get("currencyId"), "bankName",
                a.get("bankName"), "accountNumber", text == null ? null
                        : "•••" + (text.length() > 4 ? text.substring(text.length() - 4) : ""),
                "isDefault", a.get("isDefault"));
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    /** Create a payment account under its payment category. */
    @Transactional
    public Map<String, Object> create(String code, String name, String accountType, String currencyId, String bankName,
            String accountNumber, Boolean isDefault) {
        String orgId = TenantContext.organizationId();
        if (code == null || code.isEmpty() || name == null || name.isEmpty()) {
            throw ApiException.badRequest("Code and name are required");
        }
        String categoryKey = PAYMENT_TYPE_TO_CATEGORY.get(accountType);
        if (categoryKey == null) {
            throw ApiException.badRequest("Account type must be a payment account type");
        }
        Map<String, Object> category = SqlRows.one(jdbc.sql("SELECT id, \"normalBalance\"::text AS nb FROM \"AccountCategory\""
                + " WHERE key = ? LIMIT 1").param(categoryKey));
        if (category == null) {
            throw ApiException.badRequest("Account category '" + categoryKey + "' is missing for this organization. Run the"
                    + " accounting backfill (prisma/backfill-account-category.ts).");
        }
        long existing = jdbc.sql("SELECT count(*) FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?").params(orgId, code)
                .query(Long.class).single();
        if (existing > 0) {
            throw ApiException.badRequest("Account code already exists");
        }
        if (Boolean.TRUE.equals(isDefault)) {
            jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE id = ? FOR UPDATE").param(category.get("id")).query(String.class).list();
            jdbc.sql("UPDATE \"Account\" SET \"isDefault\" = false, \"updatedAt\" = now() WHERE \"organizationId\" = ?"
                    + " AND \"categoryId\" = ? AND \"isDefault\" = true AND \"deletedAt\" IS NULL").params(orgId, category.get("id")).update();
        }
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Account\" (id, \"organizationId\", code, name, \"categoryId\", \"normalBalance\", \"currencyId\","
                        + " \"bankName\", \"accountNumber\", \"isDefault\", \"cashFlowCategory\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?, ?, ?::\"NormalBalance\", ?, ?, ?, ?, 'operating', now())")
                .params(id, orgId, code, name, category.get("id"), category.get("nb"), knownCurrency(currencyId),
                        blankToNull(bankName), blankToNull(accountNumber), Boolean.TRUE.equals(isDefault))
                .update();
        accounts.invalidate(orgId);
        Map<String, Object> created = accountRow(id);
        audit.recordInTx(AuditInput.of("Account", id, "create", null, auditView(created)));
        return created;
    }

    private Map<String, Object> accountRow(String id) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"Account\" WHERE id = ?").param(id));
    }

    /**
     * Change a payment account; a field that is absent (null) stays. Bank readiness (2026-12-22): an empty bank name or
     * number clears it, and the change is audited, since these details decide where money is paid.
     */
    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> dto) {
        String orgId = TenantContext.organizationId();
        Map<String, Object> account = SqlRows.one(jdbc.sql("SELECT * FROM \"Account\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(id, orgId));
        if (account == null) {
            throw ApiException.notFound("Account not found");
        }
        if (dto.get("currencyId") != null) {
            ForeignCash.assertCurrencyChangeable(jdbc, orgId, id, String.valueOf(dto.get("currencyId")));
            dto = new LinkedHashMap<>(dto);
            dto.put("currencyId", knownCurrency(dto.get("currencyId")));
        }
        if (Boolean.TRUE.equals(dto.get("isDefault"))) {
            jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE id = ? FOR UPDATE").param(account.get("categoryId")).query(String.class).list();
            jdbc.sql("UPDATE \"Account\" SET \"isDefault\" = false, \"updatedAt\" = now() WHERE \"organizationId\" = ?"
                            + " AND \"categoryId\" = ? AND \"isDefault\" = true AND id <> ? AND \"deletedAt\" IS NULL")
                    .params(orgId, account.get("categoryId"), id).update();
        }
        for (String f : List.of("name", "currencyId", "bankName", "accountNumber", "isDefault")) {
            if (dto.get(f) != null) {
                Object value = "bankName".equals(f) || "accountNumber".equals(f) ? blankToNull((String) dto.get(f)) : dto.get(f);
                jdbc.sql("UPDATE \"Account\" SET \"" + f + "\" = ?, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                        .params(value, id, orgId).update();
            }
        }
        jdbc.sql("UPDATE \"Account\" SET \"updatedAt\" = now() WHERE id = ?").param(id).update();
        accounts.invalidate(orgId);
        Map<String, Object> changed = accountRow(id);
        audit.recordInTx(AuditInput.of("Account", id, "update", auditView(account), auditView(changed)));
        return changed;
    }

    @Transactional
    public void remove(String id) {
        String orgId = TenantContext.organizationId();
        long found = jdbc.sql("SELECT count(*) FROM \"Account\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(id, orgId).query(Long.class).single();
        if (found == 0) {
            throw ApiException.notFound("Account not found");
        }
        long registers = jdbc.sql("SELECT count(*) FROM \"CashRegister\" WHERE \"organizationId\" = ? AND \"defaultAccountId\" = ?"
                + " AND \"isActive\" = true AND \"deletedAt\" IS NULL").params(orgId, id).query(Long.class).single();
        long methods = jdbc.sql("SELECT count(*) FROM \"PosPaymentMethod\" WHERE \"organizationId\" = ? AND \"accountId\" = ?"
                + " AND \"isActive\" = true AND \"deletedAt\" IS NULL").params(orgId, id).query(Long.class).single();
        long openSessions = jdbc.sql("SELECT count(*) FROM \"CashSession\" s JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\""
                + " WHERE s.\"organizationId\" = ? AND s.status = 'open' AND r.\"defaultAccountId\" = ?").params(orgId, id)
                .query(Long.class).single();
        if (registers > 0 || methods > 0 || openSessions > 0) {
            throw ApiException.badRequest("Account is in active use by a register, payment method or open shift");
        }
        // Finance readiness audit B5: the checks of DELETE /accounts/:id too, so an account with history, children or a
        // mapping is never soft-deleted out of the reports (Nest deletes it here without them).
        accountService.assertDeletable(id);
        audit.recordInTx(AuditInput.of("Account", id, "delete", auditView(accountRow(id)), null));
        jdbc.sql("UPDATE \"Account\" SET \"deletedAt\" = now(), \"isActive\" = false, \"updatedAt\" = now() WHERE id = ?")
                .param(id).update();
        accounts.invalidate(orgId);
    }

    /** Operation catalogue + the counterpart accounts each operation may use. */
    @Transactional(readOnly = true)
    public Map<String, Object> operationTypes() {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT a.id, a.code, a.name, c.classification::text AS cls,"
                + " coalesce(c.\"isCashEquivalent\", false) AS cash_eq FROM \"Account\" a LEFT JOIN \"AccountCategory\" c"
                + " ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ? AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL"
                + " AND a.\"isPostable\" = true AND (a.\"controlAccountType\" IS NULL"
                + " OR a.\"controlAccountType\"::text NOT IN ('ar', 'ap')) ORDER BY a.code ASC")
                .param(TenantContext.organizationId()));
        java.util.function.Function<Operation, List<Map<String, Object>>> eligible = op -> rows.stream()
                .filter(a -> !Boolean.TRUE.equals(a.get("cash_eq")) && op.classifications().contains(String.valueOf(a.get("cls"))))
                .map(a -> body("id", a.get("id"), "code", a.get("code"), "name", a.get("name"), "classification", a.get("cls")))
                .toList();
        return body("deposit", DEPOSIT_OPERATIONS.stream().map(op -> body("key", op.key(), "label", op.label(),
                        "accounts", eligible.apply(op))).toList(),
                "withdrawal", WITHDRAWAL_OPERATIONS.stream().map(op -> body("key", op.key(), "label", op.label(),
                        "accounts", eligible.apply(op))).toList());
    }

    @Transactional
    public Map<String, Object> deposit(OperationInput dto) {
        return postOperation("deposit", dto);
    }

    @Transactional
    public Map<String, Object> withdraw(OperationInput dto) {
        return postOperation("withdrawal", dto);
    }

    private Map<String, Object> postOperation(String direction, OperationInput dto) {
        BigDecimal amount = dto.amount() == null ? BigDecimal.ZERO : Money.dec(dto.amount());
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Amount must be positive");
        }
        List<Operation> catalogue = "deposit".equals(direction) ? DEPOSIT_OPERATIONS : WITHDRAWAL_OPERATIONS;
        Operation op = catalogue.stream().filter(o -> o.key().equals(dto.operationType())).findFirst().orElse(null);
        if (op == null) {
            throw ApiException.badRequest("Choose a " + direction + " type: "
                    + String.join(", ", catalogue.stream().map(Operation::key).toList()));
        }
        if (dto.description() == null || dto.description().trim().isEmpty()) {
            throw ApiException.badRequest("A description is required for every treasury operation");
        }
        if (dto.counterpartAccountId().equals(dto.accountId())) {
            throw ApiException.badRequest("Counterpart account must differ from the payment account");
        }
        String orgId = TenantContext.organizationId();
        Instant postingDate = OrgDates.orgPostingInstant(dto.date(), OrgDates.orgTimezone(jdbc, orgId), Instant.now());
        TreasuryGuards.lockAccounts(jdbc, orgId, List.of(dto.accountId(), dto.counterpartAccountId()));
        TreasuryGuards.AccountRow account = TreasuryGuards.requireAccount(jdbc, orgId, dto.accountId(), "Payment account");
        if (!account.isCashEquivalent()) {
            throw ApiException.badRequest("Account is not a cash, bank or mobile-money account");
        }
        TreasuryGuards.assertNotDrawerAccount(jdbc, orgId, account.id(), "deposit".equals(direction) ? "A deposit" : "A withdrawal");
        TreasuryGuards.AccountRow counterpart = TreasuryGuards.requireAccount(jdbc, orgId, dto.counterpartAccountId(),
                "Counterpart account");
        // Control-account policy (V518): money to / from a customer or supplier goes through a payment, never a
        // treasury deposit / withdrawal straight on the AR / AP control account.
        posting.assertNotReceivablePayableControl(List.of(counterpart.id()));
        if (counterpart.isCashEquivalent()) {
            throw ApiException.badRequest("Moving money between payment accounts is a transfer, not a deposit or withdrawal");
        }
        String classification = jdbc.sql("SELECT c.classification::text FROM \"Account\" a LEFT JOIN \"AccountCategory\" c"
                + " ON c.id = a.\"categoryId\" WHERE a.id = ?").param(counterpart.id()).query(String.class).optional().orElse(null);
        if (!op.classifications().contains(String.valueOf(classification))) {
            throw ApiException.badRequest(op.label() + " must use a " + String.join(" or ", op.classifications()) + " account; "
                    + counterpart.code() + " is " + (classification == null ? "undefined" : classification));
        }
        ForeignCash.Denomination foreign = ForeignCash.of(jdbc, orgId, account.id());
        if (foreign != null) {
            return postForeign(direction, dto, op, account, counterpart, foreign, amount, postingDate, orgId);
        }
        if ("withdrawal".equals(direction)) {
            TreasuryGuards.assertSufficientFunds(jdbc, orgId, account.id(), amount, account.name());
        }
        String id = TreasuryGuards.operationId();
        String description = op.label() + ": " + dto.description().trim();
        String amt = plain(amount);
        List<PostingRequest.Line> lines = "deposit".equals(direction)
                ? List.of(PostingRequest.Line.debit(account.id(), amt, null), PostingRequest.Line.credit(counterpart.id(), amt, null))
                : List.of(PostingRequest.Line.debit(counterpart.id(), amt, null), PostingRequest.Line.credit(account.id(), amt, null));
        String journal = "cash".equals(account.categoryKey()) || "petty_cash".equals(account.categoryKey()) ? "CASH" : "BANK";
        Map<String, Object> entry = posting.post(new PostingRequest(journal, postingDate, description, null, null,
                "deposit".equals(direction) ? "cash_flow_deposit" : "cash_flow_withdrawal", id, null,
                "cash-flow:" + direction + ":" + id, null, null, Map.of("treasuryOperation", op.key()), lines));
        audit.recordInTx(AuditInput.of("TreasuryOperation", id, "create", null, body("direction", direction,
                "operationType", op.key(), "accountId", account.id(), "counterpartAccountId", counterpart.id(),
                "amount", amt, "journalEntryId", entry.get("id"), "description", description)));
        BusinessOutcome.record(jdbc, entry, true);
        return entry;
    }

    /**
     * Deposit into / withdrawal from a foreign-currency account (R-8, ADR-S076). {@code amount} is in the account's
     * currency. The counterpart takes the functional value at the transaction rate (stated {@code exchangeRate}, else
     * the rate table). A deposit adds that value to the account; a withdrawal relieves the account at its carrying
     * value and the difference is realised FX. The funds check is in the account's currency.
     */
    private Map<String, Object> postForeign(String direction, OperationInput dto, Operation op,
            TreasuryGuards.AccountRow account, TreasuryGuards.AccountRow counterpart, ForeignCash.Denomination foreign,
            BigDecimal amount, Instant postingDate, String orgId) {
        ForeignCash.requireDesignated(foreign);
        String ccy = foreign.currency();
        ForeignCash.assertDecimals(jdbc, ccy, amount);
        String functional = ForeignCash.functional(jdbc, orgId);
        CurrencyService.Resolution rate = currency.resolveStated(ccy, functional, dto.exchangeRate(), postingDate, "treasury");
        BigDecimal valued = amount.multiply(rate.rate()).setScale(6, RoundingMode.HALF_UP);
        boolean deposit = "deposit".equals(direction);
        BigDecimal cashBase = valued;
        if (!deposit) {
            ForeignCash.Balance bal = ForeignCash.balance(jdbc, orgId, account.id(), ccy);
            ForeignCash.assertFunds(bal, amount, account.name(), ccy);
            cashBase = ForeignCash.relieve(bal, amount, rate.rate());
        }
        // FX-2 F: a loan received into / repaid from a currency account is a monetary liability in that currency. The
        // liability line carries the currency (so it is revalued); a repayment relieves it at its carrying value.
        boolean loan = LOAN_OPERATIONS.contains(op.key());
        BigDecimal counterBase = valued;
        if (loan && !deposit) {
            ForeignCash.Balance owed = ForeignCash.balance(jdbc, orgId, counterpart.id(), ccy);
            counterBase = ForeignCash.relieve(new ForeignCash.Balance(owed.foreign().negate(), owed.base().negate()),
                    amount, rate.rate());
        }
        BigDecimal fx = deposit ? BigDecimal.ZERO : counterBase.subtract(cashBase);
        String id = TreasuryGuards.operationId();
        String description = op.label() + ": " + dto.description().trim();
        String fxLabel = "Realised FX · " + ccy + " @ " + plain(rate.rate());
        List<PostingRequest.Line> lines = new ArrayList<>();
        if (deposit) {
            lines.add(PostingRequest.Line.debit(account.id(), plain(cashBase), null).inCurrency(ccy, plain(amount)));
            PostingRequest.Line counter = PostingRequest.Line.credit(counterpart.id(), plain(valued), null);
            lines.add(loan ? counter.inCurrency(ccy, plain(amount)) : counter);
        } else {
            PostingRequest.Line counter = PostingRequest.Line.debit(counterpart.id(), plain(counterBase), null);
            lines.add(loan ? counter.inCurrency(ccy, plain(amount)) : counter);
            lines.add(PostingRequest.Line.credit(account.id(), plain(cashBase), null).inCurrency(ccy, plain(amount)));
            if (fx.signum() > 0) {
                lines.add(PostingRequest.Line.credit(determination.mapped("fx_gain"), plain(fx), fxLabel));
            } else if (fx.signum() < 0) {
                lines.add(PostingRequest.Line.debit(determination.mapped("fx_loss"), plain(fx.negate()), fxLabel));
            }
        }
        String journal = "cash".equals(account.categoryKey()) || "petty_cash".equals(account.categoryKey()) ? "CASH" : "BANK";
        Map<String, Object> entry = posting.post(new PostingRequest(journal, postingDate, description, null, null,
                deposit ? "cash_flow_deposit" : "cash_flow_withdrawal", id, null, "cash-flow:" + direction + ":" + id,
                null, null, Map.of("treasuryOperation", op.key()), lines), List.of(rate));
        Map<String, Object> values = body("direction", direction, "operationType", op.key(), "accountId", account.id(),
                "counterpartAccountId", counterpart.id(), "amount", plain(amount), "currencyCode", ccy, "exchangeRate",
                plain(rate.rate()), "rateSource", rate.source(), "functionalAmount", plain(counterBase), "fxAmount",
                plain(fx), "journalEntryId", entry.get("id"), "description", description);
        audit.recordInTx(AuditInput.of("TreasuryOperation", id, "create", null, values));
        BusinessOutcome.record(jdbc, entry, true);
        return entry;
    }

    /** FX-2 F: operations whose counterpart is a loan liability held in the account's currency. */
    private static final java.util.Set<String> LOAN_OPERATIONS = java.util.Set.of("loan_received", "loan_repayment");

    /** One account's lines, newest posting date first, with running balances. */
    @Transactional(readOnly = true)
    public Map<String, Object> getTransactions(String accountId, int page, int pageSize) {
        return getTransactions(accountId, page, pageSize, null, null);
    }

    /**
     * One account's lines between two days of the company's calendar (either may be null), newest posting date first.
     * Bank readiness (2026-12-22): the order is the posting date's, as on a bank statement, so a back-dated entry stands
     * on its day and the running balance is the balance after that line.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getTransactions(String accountId, int pageIn, int pageSizeIn, String from, String to) {
        int page = page(pageIn);
        int pageSize = pageSize(pageSizeIn);
        String orgId = TenantContext.organizationId();
        Map<String, Object> account = SqlRows.one(jdbc.sql("SELECT a.*, c.key AS cat_key FROM \"Account\" a LEFT JOIN \"AccountCategory\" c"
                + " ON c.id = a.\"categoryId\" WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL").params(accountId, orgId));
        if (account == null) {
            throw ApiException.badRequest("Account not found");
        }
        List<Map<String, Object>> registers = SqlRows.list(jdbc.sql("SELECT id, code, name FROM \"CashRegister\""
                + " WHERE \"defaultAccountId\" = ? AND \"deletedAt\" IS NULL").param(accountId));
        String base = " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ?"
                + " AND l.\"accountId\" = ? AND e.status::text IN ('posted', 'reversed')";
        ZoneId zone = OrgDates.orgTimezone(jdbc, orgId);
        Instant start = OrgDates.orgDateBound(from, "from", zone, true);
        Instant end = OrgDates.orgDateBound(to, "to", zone, false);
        if (start != null && end != null && start.isAfter(end)) {
            throw ApiException.badRequest("`from` must be on or before `to`");
        }
        List<Object> through = new ArrayList<>(List.of(orgId, accountId));
        String throughSql = base;
        if (end != null) {
            throughSql += " AND e.\"postingDate\" <= ?";
            through.add(FiscalPeriodControl.ts(end));
        }
        List<Object> within = new ArrayList<>(through);
        String withinSql = throughSql;
        if (start != null) {
            withinSql += " AND e.\"postingDate\" >= ?";
            within.add(FiscalPeriodControl.ts(start));
        }
        String newestFirst = " ORDER BY e.\"postingDate\" DESC, l.\"createdAt\" DESC, l.id DESC LIMIT ?";
        long total = jdbc.sql("SELECT count(*)" + withinSql).params(within).query(Long.class).single();
        List<Map<String, Object>> lines = SqlRows.list(jdbc.sql("SELECT l.*, e.\"entryNumber\" AS e_number, e.\"postingDate\" AS e_date,"
                        + " e.description AS e_description, e.\"sourceType\" AS e_source, e.\"sourceId\" AS e_source_id"
                        + withinSql + newestFirst + " OFFSET ?").params(plus(within, pageSize, (page - 1L) * pageSize)));
        // a designated foreign account also runs in its own currency; revaluations move only its book value
        ForeignCash.Denomination fx = ForeignCash.of(jdbc, orgId, accountId);
        String ownCurrency = fx != null && fx.designated() ? fx.currency() : null;
        String sums = "SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) AS book, coalesce(sum(CASE WHEN"
                + " upper(l.\"currencyId\") = ? THEN l.debit - l.credit ELSE 0 END), 0) AS own";
        Running current = running(sums + base, first(ownCurrency, List.of(orgId, accountId)));
        BigDecimal currentBalance = current.book();
        Running closing = end == null ? current : running(sums + throughSql, first(ownCurrency, through));
        long offset = (page - 1L) * pageSize;
        BigDecimal newerDelta = BigDecimal.ZERO;
        BigDecimal newerOwn = BigDecimal.ZERO;
        if (offset > 0) {
            Running newer = running(sums + " FROM (SELECT l.*" + withinSql + newestFirst + ") l", first(ownCurrency,
                    plus(within, offset)));
            newerDelta = newer.book();
            newerOwn = newer.own();
        }
        Map<String, String[]> paymentOf = paymentsOf(orgId, lines.stream().filter(l -> "payment".equals(l.get("e_source"))
                && l.get("e_source_id") != null).map(l -> (String) l.get("e_source_id")).toList());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            String[] p = paymentOf.get((String) l.get("e_source_id"));
            String effective = MoneyActivityTaxonomy.effectiveSourceType((String) l.get("e_source"), p == null ? null : p[0],
                    p == null ? null : p[1], p != null);
            BigDecimal running = closing.book().subtract(newerDelta);
            BigDecimal own = ownCurrency == null ? null : ownCurrency.equalsIgnoreCase((String) l.get("currencyId"))
                    ? SqlRows.dec(l, "debit").subtract(SqlRows.dec(l, "credit")) : BigDecimal.ZERO;
            String ownRunning = own == null ? null : plain(closing.own().subtract(newerOwn));
            newerOwn = own == null ? newerOwn : newerOwn.add(own);
            newerDelta = newerDelta.add(SqlRows.dec(l, "baseDebit").subtract(SqlRows.dec(l, "baseCredit")));
            String category = MoneyActivityTaxonomy.categoryOf(effective);
            rows.add(body("id", l.get("id"), "journalEntryId", l.get("journalEntryId"), "entryNumber", l.get("e_number"),
                    "postingDate", l.get("e_date"), "description", l.get("e_description") != null ? l.get("e_description") : l.get("description"),
                    "sourceType", l.get("e_source"), "sourceId", l.get("e_source_id"), "category", category,
                    "categoryLabel", MoneyActivityTaxonomy.CATEGORY_LABEL.getOrDefault(category, "Other"),
                    "debit", plain(SqlRows.dec(l, "debit")), "credit", plain(SqlRows.dec(l, "credit")),
                    "baseDebit", plain(SqlRows.dec(l, "baseDebit")), "baseCredit", plain(SqlRows.dec(l, "baseCredit")),
                    "runningBalance", plain(running), "currencyId", l.get("currencyId"), "foreignAmount",
                    own == null ? null : plain(own), "foreignRunningBalance", ownRunning));
        }
        ForeignCash.Balance fxBal = fx == null ? null : ForeignCash.balance(jdbc, orgId, accountId, fx.currency());
        return body("data", rows, "total", total, "page", page, "pageSize", pageSize,
                "totalPages", (long) Math.ceil(total / (double) pageSize),
                "account", body("id", account.get("id"), "code", account.get("code"), "name", account.get("name"),
                        "accountType", account.get("cat_key"), "bankName", account.get("bankName"),
                        "accountNumber", account.get("accountNumber"), "currencyId", account.get("currencyId"),
                        "currentBalance", plain(currentBalance), "cashRegister", registers.isEmpty() ? null : registers.getFirst(),
                        "registers", registers, "foreignBalance", fxBal == null ? null : plain(fxBal.foreign()),
                        "carryingValue", fxBal == null ? null : plain(fxBal.base()), "currencyState", fx == null
                                ? "functional" : fx.designated() ? "designated" : "undesignated"));
    }

    /** A balance in the books and, for a foreign account, in its own currency. */
    private record Running(BigDecimal book, BigDecimal own) {}

    private Running running(String sql, List<Object> params) {
        return jdbc.sql(sql).params(params).query((rs, n) -> new Running(rs.getBigDecimal("book"), rs.getBigDecimal("own")))
                .single();
    }

    private static List<Object> first(String currency, List<Object> rest) {
        List<Object> out = new ArrayList<>();
        out.add(currency == null ? "" : currency.toUpperCase(java.util.Locale.ROOT));
        out.addAll(rest);
        return out;
    }

    private static List<Object> plus(List<Object> params, Object... more) {
        List<Object> out = new ArrayList<>(params);
        out.addAll(List.of(more));
        return out;
    }

    /** Page numbers start at 1; anything below (or not a number, which reads as 0) is the first page. */
    private static int page(int page) {
        return Math.max(1, page);
    }

    private static int pageSize(int pageSize) {
        return pageSize < 1 ? 25 : Math.min(200, pageSize);
    }

    private Map<String, String[]> paymentsOf(String orgId, List<String> ids) {
        Map<String, String[]> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.sql("SELECT id, \"cashSessionId\", direction::text FROM \"Payment\" WHERE \"organizationId\" = :org AND id IN (:ids)")
                .param("org", orgId).param("ids", ids)
                .query((rs, n) -> out.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3)})).list();
        return out;
    }

    /**
     * Org-wide movement log: every entry touching a cash-equivalent account, classified by the shared taxonomy. Money
     * that was there already at the cut-off date (ADR-S108) did not move.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getAllTransactions(int pageIn, int pageSizeIn, String type, String search) {
        int page = page(pageIn);
        int pageSize = pageSize(pageSizeIn);
        String orgId = TenantContext.organizationId();
        Set<String> cashIds = new HashSet<>(accounts.cashEquivalentIds());
        String typeSource = "deposit".equals(type) ? "cash_flow_deposit" : "withdrawal".equals(type) ? "cash_flow_withdrawal"
                : "transfer".equals(type) ? "treasury_transfer" : null;
        String q = search == null ? null : search.trim();
        StringBuilder where = new StringBuilder(" FROM \"JournalEntry\" je WHERE je.\"organizationId\" = :org"
                + " AND je.status::text IN ('posted', 'reversed')" + LedgerQueries.movements("je")
                + " AND EXISTS (SELECT 1 FROM \"JournalLine\" l WHERE l.\"journalEntryId\" = je.id AND l.\"accountId\" IN (:cash))");
        if (typeSource != null) {
            where.append(" AND je.\"sourceType\" = :src");
        }
        if (q != null && !q.isEmpty()) {
            where.append(" AND (je.\"entryNumber\" ILIKE :q ESCAPE '\\' OR je.description ILIKE :q ESCAPE '\\'"
                    + " OR EXISTS (SELECT 1 FROM \"JournalLine\" l2 JOIN \"Account\" a2 ON a2.id = l2.\"accountId\""
                    + " WHERE l2.\"journalEntryId\" = je.id AND (a2.name ILIKE :q ESCAPE '\\' OR a2.code ILIKE :q ESCAPE '\\')))");
        }
        List<String> cash = cashIds.isEmpty() ? List.of("") : List.copyOf(cashIds);
        var count = jdbc.sql("SELECT count(*)" + where).param("org", orgId).param("cash", cash);
        var list = jdbc.sql("SELECT je.*" + where + " ORDER BY je.\"postingDate\" DESC, je.\"createdAt\" DESC LIMIT :lim OFFSET :off")
                .param("org", orgId).param("cash", cash).param("lim", pageSize).param("off", (page - 1L) * pageSize);
        if (typeSource != null) {
            count = count.param("src", typeSource);
            list = list.param("src", typeSource);
        }
        if (q != null && !q.isEmpty()) {
            String pattern = "%" + BaseCrudService.escapeLike(q) + "%";
            count = count.param("q", pattern);
            list = list.param("q", pattern);
        }
        long total = count.query(Long.class).single();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> entry : SqlRows.list(list)) {
            List<Map<String, Object>> cashLines = SqlRows.list(jdbc.sql("SELECT l.*, a.name AS a_name, a.code AS a_code FROM \"JournalLine\" l"
                    + " LEFT JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE l.\"journalEntryId\" = ? ORDER BY l.\"lineNumber\" ASC")
                    .param(entry.get("id"))).stream().filter(l -> cashIds.contains((String) l.get("accountId"))).toList();
            String sourceType = (String) entry.get("sourceType");
            List<MoneyActivityTaxonomy.MoneyLine> money = cashLines.stream().map(l -> new MoneyActivityTaxonomy.MoneyLine(
                    (String) l.get("accountId"), accountName(l), null, plain(SqlRows.dec(l, "baseDebit")),
                    plain(SqlRows.dec(l, "baseCredit")))).toList();
            Map<String, Object> figures = MoneyActivityTaxonomy.classify(sourceType, money);
            String direction = (String) figures.get("direction");
            String txType = "internal".equals(direction) ? "transfer" : "out".equals(direction) ? "withdrawal" : "deposit";
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> legs = (List<Map<String, Object>>) figures.get("legs");
            Map<String, Object> outLeg = legs.stream().filter(l -> "out".equals(l.get("side"))).findFirst().orElse(null);
            Map<String, Object> inLeg = legs.stream().filter(l -> "in".equals(l.get("side"))).findFirst().orElse(null);
            Map<String, Object> primaryLeg = "out".equals(direction) ? outLeg : inLeg != null ? inLeg : outLeg;
            Map<String, Object> primary = cashLines.stream()
                    .filter(l -> primaryLeg != null && l.get("accountId").equals(primaryLeg.get("accountId"))).findFirst()
                    .orElse(cashLines.isEmpty() ? null : cashLines.getFirst());
            Object amount = "internal".equals(direction) ? figures.get("internalMoved")
                    : "out".equals(direction) ? figures.get("externalOut")
                    : "in".equals(direction) ? figures.get("externalIn") : figures.get("grossAmount");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", entry.get("id"));
            row.put("journalEntryId", entry.get("id"));
            row.put("entryNumber", entry.get("entryNumber"));
            row.put("date", entry.get("postingDate"));
            row.put("description", entry.get("description") != null ? entry.get("description")
                    : primary == null ? null : primary.get("description"));
            row.put("sourceType", sourceType);
            row.put("type", txType);
            row.put("category", figures.get("category"));
            row.put("categoryLabel", figures.get("categoryLabel"));
            row.put("amount", amount);
            row.put("direction", "out".equals(direction) ? "out" : "internal".equals(direction) ? "internal" : "in");
            row.put("accountId", primary == null ? null : primary.get("accountId"));
            row.put("accountName", primary == null ? "—" : accountName(primary));
            row.put("fromName", "transfer".equals(txType) && outLeg != null ? outLeg.get("accountName") : null);
            row.put("toName", "transfer".equals(txType) && inLeg != null ? inLeg.get("accountName") : null);
            rows.add(row);
        }
        return body("data", rows, "total", total, "page", page, "pageSize", pageSize,
                "totalPages", (long) Math.ceil(total / (double) pageSize));
    }

    private static String accountName(Map<String, Object> l) {
        if (l == null) {
            return "—";
        }
        Object n = l.get("a_name") != null ? l.get("a_name") : l.get("a_code");
        return n == null ? "—" : n.toString();
    }
}
