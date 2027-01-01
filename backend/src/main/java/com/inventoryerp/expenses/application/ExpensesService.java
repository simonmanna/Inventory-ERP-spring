package com.inventoryerp.expenses.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.ControlAccountGuards;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.TreasuryGuards;
import com.inventoryerp.expenses.domain.Expense;
import com.inventoryerp.expenses.domain.ExpensePayment;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Standalone expenses (port of {@code expenses.service.ts}): create (CASH pays on the spot, CREDIT routes through the
 * approval engine), edit, approve / reject (SoD), pay, void (reverses every posted payment and the accrual), soft
 * delete, stats, audit trail and form lookups.
 *
 * <p>Accrual recognition (ADR-S051, deviation from Nest): a CREDIT expense is recognised when it is approved —
 * Dr expense / Cr accounts payable (the supplier's payable override, else the {@code accounts_payable} mapping; the
 * supplier is the line's partner), journal source {@code expense_accrual}. Its payments, full or partial, then clear
 * the payable (Dr payable / Cr cash-bank). A CASH expense still posts Dr expense / Cr cash-bank at once, and a CREDIT
 * expense approved before ADR-S051 (no accrual entry) keeps the old pay-time Dr expense posting.
 *
 * <p>EX-1 / EX-2 (ADR-S052): branch, department, cost centre, project, tax, currency, receipt and paid-by fields;
 * allocation lines that split the debit; category controls (receipt required, approval required / threshold,
 * reimbursable, budget control, capitalise); returned-for-correction and resubmission; payer separation of duties;
 * spending limits; GL budget check when an expense is recognised. An expense paid by an employee accrues to the
 * employee reimbursement payable instead of the supplier's.
 */
@Service
public class ExpensesService {

    /** {@code CreateExpenseDto}. */
    public record CreateInput(String title, String description, BigDecimal amount, String categoryId, String expenseDate,
            String notes, String supplierId, String paymentType, String paymentMethod, String accountId,
            String paymentReference) {}

    /** {@code UpdateExpenseDto}. */
    public record UpdateInput(String title, String description, BigDecimal amount, String categoryId, String expenseDate,
            String notes, String supplierId, String paymentType) {}

    /** {@code PayExpenseDto}; {@code amount} (ADR-S051) = a partial payment, null = the whole residual. */
    public record PayInput(String paymentMethod, String accountId, String reference, String paymentNotes,
            BigDecimal amount, BigDecimal exchangeRate, BigDecimal foreignAmount) {

        /** Pays the whole residual. */
        public PayInput(String paymentMethod, String accountId, String reference, String paymentNotes) {
            this(paymentMethod, accountId, reference, paymentNotes, null, null, null);
        }

        /** Pays {@code amount} (functional; null = the whole residual). */
        public PayInput(String paymentMethod, String accountId, String reference, String paymentNotes,
                BigDecimal amount) {
            this(paymentMethod, accountId, reference, paymentNotes, amount, null, null);
        }
    }

    /**
     * Tags of the expense-side line of an expense's payment postings (additive, for expenses raised by other modules,
     * e.g. fleet fuel): cost centre, branch, analytic dimensions and an optional expense account overriding the
     * category / default resolution. {@code null} tags = the line posts exactly as before.
     */
    public record PostingTags(String costCenterId, String branchId, Map<String, Object> dimensions,
            String expenseAccountId) {}

    private static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    /** One allocation line (EX-1): {@code amount} or {@code percent} of the net; ids override the expense's tags. */
    public record Allocation(BigDecimal amount, BigDecimal percent, String accountId, String costCenterId,
            String costAllocationRuleId, String branchId, String departmentId, String projectId, String description) {}

    /**
     * EX-1 fields of an expense, all optional. {@code paidBy}: COMPANY | EMPLOYEE (EMPLOYEE → reimbursed to
     * {@code claimantId}, default the raiser). {@code taxAmount} defaults to the tax-inclusive share of {@code taxId}'s
     * rate. When {@code foreignAmount} and {@code exchangeRate} are sent, {@code amount} must equal their product.
     * {@code allocations}: null keeps the current lines, an empty list removes them.
     */
    public record Details(String branchId, String departmentId, String costCenterId, String projectId,
            String receiptNumber, String dueDate, String paidBy, String claimantId, String currencyCode,
            BigDecimal exchangeRate, BigDecimal foreignAmount, String taxId, BigDecimal taxAmount, Boolean capitalize,
            List<Allocation> allocations, Integer prepaidMonths, String prepaidStart) {

        /** No EX-1 field sent. */
        public static final Details NONE = new Details(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    /** Journal source of the approval-time accrual of a CREDIT expense (ADR-S051). */
    public static final String ACCRUAL_SOURCE = "expense_accrual";

    private final JdbcClient jdbc;
    private final EventBus events;
    private final SequenceService sequence;
    private final AuditService audit;
    private final ApprovalsService approvals;
    private final PostingService posting;
    private final TransactionTemplate newTx;
    private final ObjectProvider<ExpensePostingTagger> taggers;
    private final AccountResolverService accounts;
    private final ExpenseControlService controls;
    private final SegregationOfDutiesService sod;
    private final PettyCashService pettyCash;
    private final ExpensePrepaymentService prepayments;
    private final com.inventoryerp.accounting.application.CurrencyService currency;

    public ExpensesService(JdbcClient jdbc, EventBus events, SequenceService sequence, AuditService audit,
            ApprovalsService approvals, PostingService posting, PlatformTransactionManager txm,
            ObjectProvider<ExpensePostingTagger> taggers, AccountResolverService accounts,
            ExpenseControlService controls, SegregationOfDutiesService sod, PettyCashService pettyCash,
            ExpensePrepaymentService prepayments, com.inventoryerp.accounting.application.CurrencyService currency) {
        this.currency = currency;
        this.taggers = taggers;
        this.accounts = accounts;
        this.controls = controls;
        this.sod = sod;
        this.pettyCash = pettyCash;
        this.prepayments = prepayments;
        this.jdbc = jdbc;
        this.events = events;
        this.sequence = sequence;
        this.audit = audit;
        this.approvals = approvals;
        this.posting = posting;
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** ADR-S103: the fixed-asset register (a capitalised expense debits asset clearing while the module is on). */
    private ObjectProvider<com.inventoryerp.fixedasset.application.AssetCapitalisationService> assetCapitalisation;
    private ObjectProvider<com.inventoryerp.kernel.modules.ModuleAccess> moduleAccess;

    @org.springframework.beans.factory.annotation.Autowired
    void setAssetRegister(ObjectProvider<com.inventoryerp.fixedasset.application.AssetCapitalisationService> register,
            ObjectProvider<com.inventoryerp.kernel.modules.ModuleAccess> access) {
        this.assetCapitalisation = register;
        this.moduleAccess = access;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * ACC-2 (B14): a foreign-currency expense posts in its own currency and rate, so the ledger keeps the foreign amount
     * and the rate snapshot. Line amounts are built in base; they are expressed in the document currency here (base ÷
     * rate) and {@code PostingService} converts them back. Base-currency expenses are unchanged.
     */
    PostingRequest inExpenseCurrency(Map<String, Object> exp, PostingRequest r) {
        String ccy = (String) exp.get("currencyCode");
        Object rateValue = exp.get("exchangeRate");
        if (ccy == null || ccy.isBlank() || rateValue == null) {
            return r;
        }
        String base = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(org())
                .query(String.class).optional().orElse(null);
        BigDecimal rate = Money.dec(rateValue);
        if (ccy.equals(base) || rate.signum() <= 0 || rate.compareTo(BigDecimal.ONE) == 0) {
            return r;
        }
        List<Line> lines = r.lines().stream().map(l -> new Line(l.accountId(), foreign(l.debit(), rate),
                foreign(l.credit(), rate), l.partnerId(), l.description(), l.branchId(), l.costCenterId(),
                l.dimensions())).toList();
        return new PostingRequest(r.journalCode(), r.date(), r.description(), ccy, rate, r.sourceType(), r.sourceId(),
                r.postingType(), r.postingKey(), r.branchId(), r.costCenterId(), r.dimensions(), lines);
    }

    /**
     * FX-1: a payment of a foreign-currency expense. The entry posts in base; the expense / payable lines keep the
     * expense currency and foreign amount (base ÷ expense rate) so the accrued payable clears in that currency, while
     * the functional cash or advance account in {@code baseAccounts} stays untagged. Tagging the functional cash line
     * with the expense currency made period-end revaluation treat it as a foreign balance.
     */
    PostingRequest inExpenseCurrencyLegs(Map<String, Object> exp, PostingRequest r, java.util.Set<String> baseAccounts) {
        String ccy = (String) exp.get("currencyCode");
        Object rateValue = exp.get("exchangeRate");
        if (ccy == null || ccy.isBlank() || rateValue == null) {
            return r;
        }
        String base = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(org())
                .query(String.class).optional().orElse(null);
        BigDecimal rate = Money.dec(rateValue);
        if (ccy.equals(base) || rate.signum() <= 0 || rate.compareTo(BigDecimal.ONE) == 0) {
            return r;
        }
        List<Line> lines = r.lines().stream().map(l -> baseAccounts.contains(l.accountId()) ? l
                : l.inCurrency(ccy, foreign(l.debit() != null && Money.dec(l.debit()).signum() != 0 ? l.debit()
                        : l.credit(), rate))).toList();
        return new PostingRequest(r.journalCode(), r.date(), r.description(), null, null, r.sourceType(), r.sourceId(),
                r.postingType(), r.postingKey(), r.branchId(), r.costCenterId(), r.dimensions(), lines);
    }

    private static Object foreign(Object baseAmount, BigDecimal rate) {
        if (baseAmount == null) {
            return null;
        }
        BigDecimal v = Money.dec(baseAmount);
        return v.signum() == 0 ? baseAmount : v.divide(rate, 6, RoundingMode.HALF_UP);
    }

    static String journalForMethod(String method) {
        return switch (method == null ? "" : method.toUpperCase()) {
            case "CASH" -> "CASH";
            case "BANK_TRANSFER", "MTN_MOBILE_MONEY", "AIRTEL_MONEY", "CHEQUE" -> "BANK";
            default -> "GEN";
        };
    }

    private void publish(String event, Map<String, Object> payload) {
        Map<String, Object> p = new HashMap<>(payload);
        p.put("organizationId", org());
        events.publish(event, p);
    }

    // ------------------------------------------------------------------ reads

    /** {@code {data, total, page, limit}} (limit default 15, max 200); the id settles the order of equal times. */
    @Transactional(readOnly = true)
    public Map<String, Object> list(Map<String, String> q) {
        int page = Math.max(1, JsNumbers.orDefault(q.get("page"), 1));
        int limit = Math.min(200, Math.max(1, JsNumbers.orDefault(q.get("limit"), 15)));
        List<Object> params = new ArrayList<>(List.of(org()));
        StringBuilder where = new StringBuilder(" \"organizationId\" = ? AND \"deletedAt\" IS NULL");
        for (String f : List.of("categoryId", "supplierId", "branchId", "departmentId", "costCenterId", "projectId",
                "claimantId", "paidBy")) {
            if (notBlank(q.get(f))) {
                where.append(" AND \"").append(f).append("\" = ?");
                params.add(q.get(f));
            }
        }
        if (notBlank(q.get("status"))) {
            where.append(" AND status::text = ?");
            params.add(q.get("status"));
        }
        if (notBlank(q.get("paymentStatus"))) {
            where.append(" AND \"paymentStatus\"::text = ?");
            params.add(q.get("paymentStatus"));
        }
        if (notBlank(q.get("paymentType"))) {
            where.append(" AND \"paymentType\"::text = ?");
            params.add(q.get("paymentType"));
        }
        if (notBlank(q.get("dateFrom"))) {
            where.append(" AND company_day(\"expenseDate\") >= ?");
            params.add(BusinessZone.date(q.get("dateFrom")));
        }
        if (notBlank(q.get("dateTo"))) {
            where.append(" AND company_day(\"expenseDate\") <= ?");
            params.add(BusinessZone.date(q.get("dateTo")));
        }
        if (notBlank(q.get("search"))) {
            String like = "%" + BaseCrudService.escapeLike(q.get("search")) + "%";
            where.append(" AND (title ILIKE ? OR \"expenseCode\" ILIKE ? OR description ILIKE ? OR \"categoryName\" ILIKE ?)");
            params.addAll(List.of(like, like, like, like));
        }
        List<Map<String, Object>> rows = SqlRows.list(Expense.class, jdbc.sql("SELECT * FROM \"Expense\" WHERE" + where
                + " ORDER BY \"createdAt\" DESC, id LIMIT " + limit + " OFFSET " + (page - 1) * limit).params(params));
        for (Map<String, Object> r : rows) {
            r.put("category", category(r.get("categoryId")));
        }
        long total = jdbc.sql("SELECT count(*) FROM \"Expense\" WHERE" + where).params(params).query(Long.class).single();
        return Obj.of("data", decorate(rows), "total", total, "page", page, "limit", limit);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isEmpty();
    }

    private Map<String, Object> category(Object id) {
        return id == null ? null : SqlRows.one(com.inventoryerp.expenses.domain.ExpenseCategory.class,
                jdbc.sql("SELECT * FROM \"ExpenseCategory\" WHERE id = ?").param(id));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        Map<String, Object> exp = SqlRows.one(Expense.class, jdbc.sql("SELECT * FROM \"Expense\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(id, org()));
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        return loaded(exp);
    }

    private Map<String, Object> loaded(Map<String, Object> exp) {
        exp.put("category", category(exp.get("categoryId")));
        exp.put("allocations", allocations((String) exp.get("id")).stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>(a);
            m.put("amount", JsNumbers.js(Money.dec(a.get("amount"))));
            m.put("percent", a.get("percent") == null ? null : JsNumbers.js(Money.dec(a.get("percent"))));
            return m;
        }).toList());
        exp.put("approvalRequest", approvals.latestRequest("expense", (String) exp.get("id")));
        exp.put("payments", SqlRows.list(ExpensePayment.class, jdbc.sql("SELECT * FROM \"ExpensePayment\" WHERE"
                + " \"expenseId\" = ? ORDER BY \"createdAt\" DESC").param(exp.get("id"))));
        return decorate(List.of(exp)).getFirst();
    }

    /** {@code loadDecorated}: no soft-delete filter (a voided expense still renders). */
    private Map<String, Object> loadDecorated(String id) {
        Map<String, Object> exp = SqlRows.one(Expense.class, jdbc.sql("SELECT * FROM \"Expense\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(id, org()));
        return exp == null ? null : loaded(exp);
    }

    /** Totals by payment state, category and supplier. */
    @Transactional(readOnly = true)
    public Map<String, Object> stats(String dateFrom, String dateTo) {
        List<Object> params = new ArrayList<>(List.of(org()));
        StringBuilder where = new StringBuilder(" \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " AND status NOT IN ('VOID', 'CANCELLED', 'REJECTED')");
        if (notBlank(dateFrom)) {
            where.append(" AND company_day(\"expenseDate\") >= ?");
            params.add(BusinessZone.date(dateFrom));
        }
        if (notBlank(dateTo)) {
            where.append(" AND company_day(\"expenseDate\") <= ?");
            params.add(BusinessZone.date(dateTo));
        }
        // EXP-R5: money summed as BigDecimal (was double)
        BigDecimal grand = BigDecimal.ZERO;
        BigDecimal unpaid = BigDecimal.ZERO;
        long unpaidCount = 0;
        BigDecimal partial = BigDecimal.ZERO;
        long partialCount = 0;
        BigDecimal totalPaid = BigDecimal.ZERO;
        long paidCount = 0;
        BigDecimal outstanding = BigDecimal.ZERO;
        long outstandingCount = 0;
        Map<String, BigDecimal> byCatSum = new LinkedHashMap<>();
        Map<String, Long> byCatCount = new LinkedHashMap<>();
        Map<String, BigDecimal> bySupSum = new LinkedHashMap<>();
        Map<String, Long> bySupCount = new LinkedHashMap<>();
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT amount, \"amountPaid\", \"paymentStatus\"::text AS ps,"
                + " \"categoryName\", \"supplierId\" FROM \"Expense\" WHERE" + where).params(params));
        for (Map<String, Object> e : rows) {
            BigDecimal amount = Money.dec(e.get("amount"));
            BigDecimal paid = Money.dec(e.get("amountPaid"));
            grand = grand.add(amount);
            String ps = (String) e.get("ps");
            if ("UNPAID".equals(ps)) {
                unpaid = unpaid.add(amount);
                unpaidCount++;
            } else if ("PARTIALLY_PAID".equals(ps)) {
                partial = partial.add(amount);
                partialCount++;
            } else if ("PAID".equals(ps)) {
                paidCount++;
            }
            totalPaid = totalPaid.add(paid);
            if (!"PAID".equals(ps)) {
                outstanding = outstanding.add(amount.subtract(paid));
                outstandingCount++;
            }
            String catKey = e.get("categoryName") != null ? (String) e.get("categoryName") : "—";
            byCatSum.merge(catKey, amount, BigDecimal::add);
            byCatCount.merge(catKey, 1L, Long::sum);
            if (e.get("supplierId") != null) {
                bySupSum.merge((String) e.get("supplierId"), amount, BigDecimal::add);
                bySupCount.merge((String) e.get("supplierId"), 1L, Long::sum);
            }
        }
        Map<String, String> names = new HashMap<>();
        if (!bySupSum.isEmpty()) {
            for (Map<String, Object> p : jdbc.sql("SELECT id, name FROM \"Partner\" WHERE id IN (:ids)"
                    + " AND \"organizationId\" = :org AND \"deletedAt\" IS NULL").param("ids", List.copyOf(bySupSum.keySet()))
                    .param("org", org()).query().listOfRows()) {
                names.put((String) p.get("id"), (String) p.get("name"));
            }
        }
        List<Map<String, Object>> categories = new ArrayList<>();
        byCatSum.forEach((k, v) -> categories.add(Obj.of("category", k, "_sum", Obj.of("amount", JsNumbers.js(v)),
                "_count", Obj.of("id", byCatCount.get(k)))));
        List<Map<String, Object>> suppliers = new ArrayList<>();
        bySupSum.forEach((k, v) -> suppliers.add(Obj.of("supplierName", names.getOrDefault(k, "Unspecified"), "_sum",
                Obj.of("amount", JsNumbers.js(v)), "_count", Obj.of("id", bySupCount.get(k)))));
        return Obj.of("count", rows.size(), "grandTotal", JsNumbers.js(grand), "totalUnpaid", JsNumbers.js(unpaid),
                "totalUnpaidCount", unpaidCount, "totalPartiallyPaid", JsNumbers.js(partial), "totalPartiallyPaidCount",
                partialCount, "totalPaid", JsNumbers.js(totalPaid), "totalPaidCount", paidCount, "byCategory", categories,
                "bySupplier", suppliers, "outstandingPayables", Obj.of("amount", JsNumbers.js(outstanding), "count",
                        outstandingCount));
    }

    /** Audit trail of an expense and its payments. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getAudit(String id) {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT id, action::text AS action, entity, \"actorId\","
                + " \"newValues\", \"createdAt\" FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity IN ('Expense',"
                + " 'ExpensePayment') AND \"entityId\" = ? ORDER BY \"createdAt\" DESC").params(org(), id));
        LinkedHashSet<String> actors = new LinkedHashSet<>();
        rows.forEach(r -> {
            if (r.get("actorId") != null) {
                actors.add((String) r.get("actorId"));
            }
        });
        Map<String, String> nameById = new HashMap<>();
        if (!actors.isEmpty()) {
            for (Map<String, Object> u : jdbc.sql("SELECT id, \"firstName\", \"lastName\", email FROM \"User\" WHERE id IN"
                    + " (:ids) AND \"organizationId\" = :org AND \"deletedAt\" IS NULL").param("ids", List.copyOf(actors))
                    .param("org", org()).query().listOfRows()) {
                String n = ((u.get("firstName") == null ? "" : u.get("firstName")) + " "
                        + (u.get("lastName") == null ? "" : u.get("lastName"))).trim();
                nameById.put((String) u.get("id"), n.isEmpty() ? (String) u.get("email") : n);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Object reason = null;
            if (r.get("newValues") instanceof tools.jackson.databind.JsonNode nv && nv.has("reason")
                    && !nv.get("reason").isNull()) {
                reason = nv.get("reason");
            }
            out.add(Obj.of("id", r.get("id"), "action", r.get("action"), "entityType", r.get("entity"), "userId",
                    r.get("actorId"), "userName", r.get("actorId") != null ? nameById.get((String) r.get("actorId")) : null,
                    "reason", reason, "createdAt", r.get("createdAt")));
        }
        return out;
    }

    /** Postable cash-equivalent accounts (register drawers excluded) with GL balances. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> paymentAccounts() {
        List<String> drawers = jdbc.sql("SELECT \"defaultAccountId\" FROM \"CashRegister\" WHERE \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL AND \"defaultAccountId\" IS NOT NULL").param(org()).query(String.class).list();
        List<Map<String, Object>> accounts = SqlRows.list(jdbc.sql("SELECT a.id, a.name FROM \"Account\" a JOIN"
                + " \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ? AND c.\"isCashEquivalent\" ="
                + " true AND a.\"isPostable\" = true AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL"
                + " AND a.\"deprecatedAt\" IS NULL AND NOT (a.id = ANY(?::text[])) ORDER BY a.\"sortOrder\" ASC, a.code ASC")
                .params(org(), drawers.toArray(String[]::new)));
        String currency = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(org())
                .query(String.class).optional().orElse(null);
        String base = currency != null ? currency : "UGX";
        Map<String, BigDecimal> balances = new HashMap<>();
        if (!accounts.isEmpty()) {
            for (Map<String, Object> b : jdbc.sql("SELECT l.\"accountId\", SUM(l.\"baseDebit\") AS d, SUM(l.\"baseCredit\") AS c"
                    + " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" ="
                    + " :org AND l.\"accountId\" IN (:ids) AND e.status IN ('posted', 'reversed') GROUP BY l.\"accountId\"")
                    .param("org", org()).param("ids", accounts.stream().map(a -> (String) a.get("id")).toList())
                    .query().listOfRows()) {
                balances.put((String) b.get("accountId"), Money.dec(b.get("d")).subtract(Money.dec(b.get("c"))));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : accounts) {
            out.add(Obj.of("id", a.get("id"), "name", a.get("name"), "currency", base, "currentBalance",
                    JsNumbers.js(balances.getOrDefault((String) a.get("id"), BigDecimal.ZERO))));
        }
        return out;
    }

    /** Partners flagged as suppliers ({@code phone} omitted when null, like {@code undefined}). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> suppliers() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT id, name, phone FROM \"Partner\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isSupplier\" = true ORDER BY name ASC").param(org()))) {
            out.add(supplierShape(r));
        }
        return out;
    }

    private static Map<String, Object> supplierShape(Map<String, Object> r) {
        Map<String, Object> m = Obj.of("id", r.get("id"), "name", r.get("name"));
        if (r.get("phone") != null) {
            m.put("phone", r.get("phone"));
        }
        return m;
    }

    // ------------------------------------------------------------------ writes

    /** Create an expense; CASH pays immediately, CREDIT goes through the approval engine. */
    @Transactional
    public Map<String, Object> create(CreateInput dto) {
        return create(dto, null, Details.NONE);
    }

    /**
     * {@link #create(CreateInput)} whose immediate (CASH) payment posting carries {@code tags} on the expense line;
     * later payments of a CREDIT expense take their tags from the {@link ExpensePostingTagger}s.
     */
    @Transactional
    public Map<String, Object> create(CreateInput dto, PostingTags tags) {
        return create(dto, tags, Details.NONE);
    }

    /** {@link #create(CreateInput, PostingTags)} with the EX-1 fields. */
    @Transactional
    public Map<String, Object> create(CreateInput dto, PostingTags tags, Details details) {
        String actorId = requireActor();
        boolean isCash = "CASH".equals(dto.paymentType());
        if (isCash && (dto.paymentMethod() == null || dto.paymentMethod().isEmpty() || dto.accountId() == null
                || dto.accountId().isEmpty())) {
            throw ApiException.badRequest("Cash expenses require paymentMethod and accountId");
        }
        Map<String, Object> category = dto.categoryId() != null && !dto.categoryId().isEmpty()
                ? SqlRows.one(jdbc.sql("SELECT * FROM \"ExpenseCategory\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL").params(dto.categoryId(), org())) : null;
        if (dto.categoryId() != null && !dto.categoryId().isEmpty() && category == null) {
            throw ApiException.badRequest("Category not found");
        }
        String[] created = insertExpense(dto, actorId, isCash, isCash ? actorId : null, category);
        String id = created[0];
        String code = created[1];
        applyDetails(id, details == null ? Details.NONE : details, category, true);
        Map<String, Object> fresh = expense(id);
        assertCategoryRules(fresh, category);
        if (tags == null) {
            controls.checkLimits(fresh);
        }
        if (isCash) {
            if (needsManualApproval(category, Money.dec(fresh.get("amount")))) {
                throw ApiException.badRequest("Expenses in category " + category.get("name") + " need approval before"
                        + " they are paid: record it as a CREDIT expense");
            }
            if (!TenantContext.has("expense:post")) {
                throw ApiException.forbidden("Paying an expense on creation requires expense:post; save it as a credit"
                        + " expense instead");
            }
            recordPayment(expense(id), actorId, dto.paymentMethod(), dto.accountId(), dto.paymentReference(), null,
                    category, tags, null);
        }
        publish("expense.created", Obj.of("expenseId", id, "expenseCode", code));
        BusinessOutcome.record(jdbc, Obj.of("id", id, "expenseCode", code), isCash);
        if (!isCash) {
            routeForApproval(id, category, tags != null ? tags : tagsFor(id), false);
        }
        return loadDecorated(id);
    }

    /** The approval snapshot (EX-2): what workflow conditions and the saved request copy are evaluated against. */
    private static Map<String, Object> approvalSnapshot(Map<String, Object> exp) {
        return Obj.of("amount", JsNumbers.js(Money.dec(exp.get("amount"))), "categoryId", exp.get("categoryId"),
                "title", exp.get("title"), "branchId", exp.get("branchId"), "departmentId", exp.get("departmentId"),
                "costCenterId", exp.get("costCenterId"), "projectId", exp.get("projectId"), "paidBy",
                exp.get("paidBy"), "claimantId", exp.get("claimantId"), "supplierId", exp.get("supplierId"));
    }

    /**
     * Send a CREDIT expense through the approval engine: a pending request keeps it DRAFT; no workflow → APPROVED and
     * accrued, unless its category asks for a manual approval (EX-2) — then it stays DRAFT for {@link #approve}.
     */
    private void routeForApproval(String id, Map<String, Object> category, PostingTags tags, boolean resubmit) {
        routeForApproval(id, category, tags, resubmit, false);
    }

    /**
     * {@link #routeForApproval(String, Map, PostingTags, boolean)}; {@code replacing}: the caller has just reversed the
     * live accrual in this transaction (EXP-R1 re-gating of an edited, approved expense).
     */
    private void routeForApproval(String id, Map<String, Object> category, PostingTags tags, boolean resubmit,
            boolean replacing) {
        Map<String, Object> exp = expense(id);
        Map<String, Object> snapshot = approvalSnapshot(exp);
        Map<String, Object> gate = newTx.execute(s -> resubmit
                ? approvals.checkOrRequestApprovalOfAmount("expense", id, snapshot)
                : approvals.checkOrRequestApproval("expense", id, snapshot));
        boolean pending = gate != null && Boolean.TRUE.equals(gate.get("needsApproval"));
        if (!pending && (gate != null || !needsManualApproval(category, Money.dec(exp.get("amount"))))) {
            jdbc.sql("UPDATE \"Expense\" SET status = 'APPROVED', \"approvedById\" = NULL, \"updatedAt\" = " + NOW
                    + " WHERE id = ?").param(id).update();
            postAccrual(expense(id), category, tags, replacing);
        } else if (resubmit) {
            jdbc.sql("UPDATE \"Expense\" SET status = 'DRAFT', \"updatedAt\" = " + NOW + " WHERE id = ?").param(id)
                    .update();
        }
    }

    /** Category approval rule (EX-2): approval required, or amount at / above the category threshold. */
    private static boolean needsManualApproval(Map<String, Object> category, BigDecimal amount) {
        if (category == null) {
            return false;
        }
        if (Boolean.TRUE.equals(category.get("approvalRequired"))) {
            return true;
        }
        Object threshold = category.get("approvalThreshold");
        return threshold != null && amount.compareTo(Money.dec(threshold)) >= 0;
    }

    /** Inserts the expense row (+ audit); returns {@code [id, expenseCode]}. */
    private String[] insertExpense(CreateInput dto, String actorId, boolean isCash, String approvedById,
            Map<String, Object> category) {
        int year = BusinessZone.date(dto.expenseDate()).getYear();
        // The counter restarts every year, so the number carries the year (Nest left it out: numbers repeated).
        String code = sequence.next("expense:" + year, "EXP-" + year + "-", 5);
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Expense\" (id, \"organizationId\", \"expenseCode\", title, description, amount, status,"
                        + " \"paymentStatus\", \"paymentType\", \"expenseDate\", notes, \"categoryId\", \"categoryName\","
                        + " \"supplierId\", \"createdById\", \"approvedById\", \"createdAt\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                        + " ?, ?, ?::\"ExpenseStatus\", 'UNPAID', ?::\"ExpensePaymentType\", ?, ?, ?, ?, ?, ?, ?, " + NOW
                        + ", " + NOW + ")")
                .params(id, org(), code, dto.title().trim(), dto.description(), dto.amount(), isCash ? "POSTED" : "DRAFT",
                        dto.paymentType(), SqlRows.ts(EntityPatch.toInstant(dto.expenseDate())), dto.notes(),
                        category == null ? null : category.get("id"), category == null ? null : category.get("name"),
                        supplierOrNull(dto.supplierId()), actorId,
                        approvedById)
                .update();
        audit.recordInTx(AuditInput.of("Expense", id, "create", null, Obj.of("expenseCode", code, "title",
                dto.title().trim(), "amount", JsNumbers.js(dto.amount()), "paymentType", dto.paymentType())));
        return new String[] {id, code};
    }

    /**
     * Posting tags of an expense raised by another module's document (e.g. a fleet traffic fine charged to the
     * company, ADR-S009 §6): the source document, the debit account its payment entries use instead of the
     * category / default expense account, and the cost centre + dimensions of that debit line.
     */
    public record SourceTags(String sourceType, String sourceId, String debitAccountId, String costCenterId,
            Map<String, Object> dimensions) {}

    /**
     * Public API for other modules: {@link #create} on behalf of the document {@code tags.sourceType / sourceId},
     * whose payment entries (on creation for CASH, on {@link #pay} for CREDIT) debit {@code tags.debitAccountId} on
     * {@code tags.costCenterId} with {@code tags.dimensions}. Idempotent per source document: while an expense raised
     * for it is live (not void, cancelled, rejected or deleted) that expense is returned instead of a second one.
     */
    @Transactional
    public Map<String, Object> createFromSource(CreateInput dto, SourceTags tags) {
        if (tags == null || tags.sourceType() == null || tags.sourceId() == null) {
            throw ApiException.badRequest("An expense raised from another document needs its source type and id");
        }
        String existing = jdbc.sql("SELECT l.\"expenseId\" FROM \"ExpenseSourceLink\" l JOIN \"Expense\" e ON e.id ="
                        + " l.\"expenseId\" WHERE l.\"organizationId\" = ? AND l.\"sourceType\" = ? AND l.\"sourceId\" = ?"
                        + " AND e.\"deletedAt\" IS NULL AND e.status::text NOT IN ('VOID', 'CANCELLED', 'REJECTED')"
                        + " ORDER BY l.\"createdAt\" DESC LIMIT 1")
                .params(org(), tags.sourceType(), tags.sourceId()).query(String.class).optional().orElse(null);
        if (existing != null) {
            return loadDecorated(existing);
        }
        Map<String, Object> created = create(dto, new PostingTags(tags.costCenterId(), null, tags.dimensions(),
                tags.debitAccountId()));
        jdbc.sql("INSERT INTO \"ExpenseSourceLink\" (id, \"organizationId\", \"expenseId\", \"sourceType\", \"sourceId\","
                        + " \"debitAccountId\", \"costCenterId\", dimensions, \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?,"
                        + " ?::jsonb, " + NOW + ")")
                .params(UUID.randomUUID().toString(), org(), created.get("id"), tags.sourceType(), tags.sourceId(),
                        tags.debitAccountId(), tags.costCenterId(),
                        tags.dimensions() == null ? null : com.inventoryerp.shared.web.EntityJson.toJson(tags.dimensions()))
                .update();
        return created;
    }

    /**
     * How a payment of an expense raised by another module is booked: the expense account (instead of the category
     * ledger / {@code default_expense} mapping) and the cost centre and analytic dimensions of the expense line.
     */
    public record SourcePosting(String expenseAccountId, String costCenterId, Map<String, Object> dimensions) {}

    /**
     * Record an expense another module has already approved (additive API, ADR-S009 §2 — fleet driver claims) and pay
     * it at once from a cash-equivalent account: the row is {@code POSTED} with {@code approvedById} = that module's
     * approver, the payment posts Dr {@code posting.expenseAccountId} (cost centre + dimensions on the line) / Cr the
     * account, with the same treasury guards as a cash expense. The caller checks {@code expense:post}. Void it with
     * {@link #voidExpense}, which reverses the payment journal.
     */
    @Transactional
    public Map<String, Object> createPaidFromSource(CreateInput dto, String approvedById, SourcePosting posting) {
        String actorId = requireActor();
        if (dto.paymentMethod() == null || dto.paymentMethod().isEmpty() || dto.accountId() == null
                || dto.accountId().isEmpty()) {
            throw ApiException.badRequest("Cash expenses require paymentMethod and accountId");
        }
        if (posting == null || posting.expenseAccountId() == null) {
            throw ApiException.badRequest("Configure an expense account (category ledger or default_expense mapping)"
                    + " before paying expenses");
        }
        String[] created = insertExpense(dto, actorId, true, approvedById == null ? actorId : approvedById, null);
        String id = created[0];
        recordPayment(expense(id), actorId, dto.paymentMethod(), dto.accountId(), dto.paymentReference(), null, null,
                new PostingTags(posting.costCenterId(), null, posting.dimensions(), posting.expenseAccountId()), null);
        publish("expense.created", Obj.of("expenseId", id, "expenseCode", created[1]));
        publish("expense.paid", Obj.of("expenseId", id));
        return loadDecorated(id);
    }

    /**
     * EXP-R1: the supplier of an expense must be a live partner of this organization (blank = none). The id was stored
     * unchecked, so a stray value (the web's "none") ended up as the AP line's partner.
     */
    private String supplierOrNull(String supplierId) {
        String id = blankToNull(supplierId);
        if (id != null && jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(id, org()).query(Long.class).single() == 0) {
            throw ApiException.badRequest("Supplier not found");
        }
        return id;
    }

    /**
     * EXP-R2 (D1): expense tax is posted to {@code tax_receivable} and reported as input VAT, so it must name a
     * recoverable VAT / GST / sales tax (not withholding, not a group, not non-recoverable).
     */
    private void assertInputTax(String taxId, BigDecimal tax) {
        if (tax.signum() > 0 && taxId == null) {
            throw ApiException.badRequest("Choose the tax (taxId) the tax amount is for");
        }
        if (taxId == null) {
            return;
        }
        Map<String, Object> t = SqlRows.one(jdbc.sql("SELECT type::text AS type, \"isGroup\", recoverability FROM \"Tax\""
                + " WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(taxId, org()));
        if (t == null) {
            throw ApiException.badRequest("Tax not found");
        }
        if ("withholding".equals(t.get("type")) || Boolean.TRUE.equals(t.get("isGroup"))
                || "none".equals(t.get("recoverability"))) {
            throw ApiException.badRequest("An expense can only carry a recoverable input tax (VAT, GST or sales tax)");
        }
    }

    /** EXP-R1: lock the expense row (like {@link #pay}), then read it; null when missing. */
    private Map<String, Object> lockedExpense(String id) {
        jdbc.sql("SELECT id FROM \"Expense\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org())
                .query().listOfRows();
        return expense(id);
    }

    private Map<String, Object> expense(String id) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"Expense\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(id, org()));
    }

    /** EX-3: a claim line is approved, returned and paid through its claim, never on its own. */
    private static void notClaimLine(Map<String, Object> exp) {
        if (exp != null && exp.get("claimId") != null) {
            throw ApiException.badRequest("This expense is a line of an expense claim: act on the claim instead");
        }
    }

    /** Edit an unpaid draft / approved expense. */
    @Transactional
    public Map<String, Object> update(String id, UpdateInput dto) {
        return update(id, dto, Details.NONE);
    }

    /** {@link #update(String, UpdateInput)} with the EX-1 fields; a RETURNED expense may be edited too. */
    @Transactional
    public Map<String, Object> update(String id, UpdateInput dto, Details details) {
        Details d = details == null ? Details.NONE : details;
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (!List.of("DRAFT", "APPROVED", "RETURNED").contains(String.valueOf(exp.get("status")))
                || !"UNPAID".equals(String.valueOf(exp.get("paymentStatus")))) {
            throw ApiException.badRequest("Only unpaid draft/approved expenses can be edited");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        List<Object> params = new ArrayList<>();
        StringBuilder set = new StringBuilder("\"updatedAt\" = " + NOW);
        if (EntityPatch.present("title", dto.title())) {
            data.put("title", dto.title().trim());
        }
        if (EntityPatch.present("description", dto.description())) {
            data.put("description", dto.description() == null || dto.description().isEmpty() ? null : dto.description());
        }
        if (EntityPatch.present("amount", dto.amount())) {
            data.put("amount", dto.amount());
        }
        if (EntityPatch.present("expenseDate", dto.expenseDate())) {
            data.put("expenseDate", EntityPatch.toInstant(dto.expenseDate()));
        }
        if (EntityPatch.present("notes", dto.notes())) {
            data.put("notes", dto.notes() == null || dto.notes().isEmpty() ? null : dto.notes());
        }
        if (EntityPatch.present("supplierId", dto.supplierId())) {
            data.put("supplierId", supplierOrNull(dto.supplierId()));
        }
        if (EntityPatch.present("paymentType", dto.paymentType())) {
            data.put("paymentType", dto.paymentType());
        }
        if (EntityPatch.present("categoryId", dto.categoryId())) {
            Map<String, Object> cat = dto.categoryId() != null && !dto.categoryId().isEmpty()
                    ? SqlRows.one(jdbc.sql("SELECT id, name FROM \"ExpenseCategory\" WHERE id = ? AND \"organizationId\" = ?"
                            + " AND \"deletedAt\" IS NULL").params(dto.categoryId(), org())) : null;
            if (dto.categoryId() != null && !dto.categoryId().isEmpty() && cat == null) {
                throw ApiException.badRequest("Category not found");
            }
            data.put("categoryId", cat == null ? null : cat.get("id"));
            data.put("categoryName", cat == null ? null : cat.get("name"));
        }
        for (Map.Entry<String, Object> e : data.entrySet()) {
            set.append(", \"").append(e.getKey()).append("\" = ?");
            if ("paymentType".equals(e.getKey())) {
                set.append("::\"ExpensePaymentType\"");
            }
            params.add(e.getValue() instanceof Instant i ? SqlRows.ts(i) : e.getValue());
        }
        params.add(id);
        String accrual = accrualEntry(id);
        boolean reAccrue = accrual != null && (touched(d) || data.keySet().stream()
                .anyMatch(k -> List.of("amount", "expenseDate", "supplierId", "categoryId", "title").contains(k)));
        // EXP-R1: an approval covers what was approved. A higher amount or another category / branch / department /
        // cost centre / project / payer sends an approved expense back through approval, and withdraws a pending
        // request so the approver decides on the edited figures.
        String status0 = String.valueOf(exp.get("status"));
        boolean regate = !"RETURNED".equals(status0) && approvalRelevantChange(exp, data, d);
        String pendingBefore = regate && "DRAFT".equals(status0) ? pendingRequest(id) : null;
        if (reAccrue && prepayments.hasReleases(id)) {
            throw ApiException.badRequest("Prepaid releases are already posted for this expense: void it and enter it"
                    + " again");
        }
        if (reAccrue) {
            posting.reverse(accrual, null, "Expense " + exp.get("expenseCode") + " edited: accrual re-posted");
        }
        jdbc.sql("UPDATE \"Expense\" SET " + set + " WHERE id = ?").params(params).update();
        Map<String, Object> editedCategory = categoryRow(expense(id).get("categoryId"));
        applyDetails(id, d, editedCategory, false);
        Map<String, Object> afterEdit = expense(id);
        assertCategoryRules(afterEdit, editedCategory);
        if (data.containsKey("amount") || data.containsKey("categoryId") || data.containsKey("expenseDate")
                || EntityPatch.present("branchId", d.branchId()) || EntityPatch.present("claimantId", d.claimantId())) {
            controls.checkLimits(afterEdit);
        }
        if (regate && "APPROVED".equals(status0)) {
            jdbc.sql("UPDATE \"Expense\" SET status = 'DRAFT', \"approvedById\" = NULL, \"updatedAt\" = " + NOW
                    + " WHERE id = ?").param(id).update();
            routeForApproval(id, editedCategory, tagsFor(id), true, reAccrue);
        } else if (regate && pendingBefore != null) {
            newTx.executeWithoutResult(s -> approvals.withdraw(pendingBefore, "Expense edited: approval requested again"));
            routeForApproval(id, editedCategory, tagsFor(id), true, false);
        } else if (reAccrue) {
            Map<String, Object> edited = expense(id);
            postAccrual(edited, categoryRow(edited.get("categoryId")), tagsFor(id), true);
        }
        Map<String, Object> auditValues = new LinkedHashMap<>(data);
        if (auditValues.get("amount") instanceof BigDecimal b) {
            auditValues.put("amount", JsNumbers.js(b));
        }
        audit.recordInTx(AuditInput.of("Expense", id, "update", null, auditValues));
        return loadDecorated(id);
    }

    /** EXP-R1: whether an edit changes what an approval was given for (a higher amount or a routing field). */
    private static boolean approvalRelevantChange(Map<String, Object> exp, Map<String, Object> data, Details d) {
        if (data.get("amount") instanceof BigDecimal a && a.compareTo(Money.dec(exp.get("amount"))) > 0) {
            return true;
        }
        if (data.containsKey("categoryId") && !java.util.Objects.equals(data.get("categoryId"), exp.get("categoryId"))) {
            return true;
        }
        String[][] fields = {{"branchId", d.branchId()}, {"departmentId", d.departmentId()},
            {"costCenterId", d.costCenterId()}, {"projectId", d.projectId()}, {"claimantId", d.claimantId()}};
        for (String[] f : fields) {
            if (EntityPatch.present(f[0], f[1]) && !java.util.Objects.equals(blankToNull(f[1]), exp.get(f[0]))) {
                return true;
            }
        }
        return d.paidBy() != null && !d.paidBy().equals(exp.get("paidBy"));
    }

    /** Approve a draft expense (decides the pending approval request when one exists). */
    @Transactional
    public Map<String, Object> approve(String id, String approvalNotes) {
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (!"DRAFT".equals(String.valueOf(exp.get("status")))) {
            throw ApiException.badRequest("Only draft expenses can be approved");
        }
        String approverId = requireActor();
        if (exp.get("createdById") != null && exp.get("createdById").equals(approverId)) {
            throw ApiException.forbidden("The person who raised an expense cannot approve it");
        }
        String pending = pendingRequest(id);
        if (pending != null) {
            approvals.decide(pending, "approved", approvalNotes);
            String status = jdbc.sql("SELECT status::text FROM \"ApprovalRequest\" WHERE id = ?").param(pending)
                    .query(String.class).single();
            if ("approved".equals(status)) {
                jdbc.sql("UPDATE \"Expense\" SET status = 'APPROVED', \"approvedById\" = ?, \"approvalNotes\" = ?,"
                        + " \"updatedAt\" = " + NOW + " WHERE id = ?").params(approverId, approvalNotes, id).update();
                accrueOnApproval(id);
            }
            return loadDecorated(id);
        }
        // EXP-R1: no pending request. A rejected request is final (the inbox decision), and a workflow that applies now
        // is asked first instead of being bypassed by a direct approval.
        String latest = jdbc.sql("SELECT status::text FROM \"ApprovalRequest\" WHERE \"organizationId\" = ? AND"
                + " \"entityType\" = 'expense' AND \"entityId\" = ? ORDER BY \"createdAt\" DESC LIMIT 1").params(org(), id)
                .query(String.class).optional().orElse(null);
        if ("rejected".equals(latest)) {
            throw ApiException.badRequest("The approval request for this expense was rejected: reject the expense or"
                    + " return it for correction");
        }
        if (!"approved".equals(latest)) {
            Map<String, Object> snapshot = approvalSnapshot(exp);
            Map<String, Object> gate = newTx.execute(s -> approvals.checkOrRequestApproval("expense", id, snapshot));
            if (gate != null && Boolean.TRUE.equals(gate.get("needsApproval"))) {
                throw ApiException.badRequest("Approval required before approving this expense. Pending approval"
                        + " request " + gate.get("requestId") + ".");
            }
        }
        jdbc.sql("UPDATE \"Expense\" SET status = 'APPROVED', \"approvedById\" = ?, \"approvalNotes\" = ?, \"updatedAt\" = "
                + NOW + " WHERE id = ?").params(approverId, approvalNotes, id).update();
        accrueOnApproval(id);
        audit.recordInTx(AuditInput.of("Expense", id, "approve", null, Obj.of("approvedBy", approverId, "reason",
                approvalNotes)));
        notifyRaiser(exp, "notifyOnDecision", "approved", approvalNotes);
        return loadDecorated(id);
    }

    private void notifyRaiser(Map<String, Object> exp, String setting, String what, String note) {
        String to = exp.get("claimantId") != null ? (String) exp.get("claimantId") : (String) exp.get("createdById");
        controls.notify(setting, to, "Expense " + exp.get("expenseCode") + " " + what, (String) exp.get("title")
                + (note == null || note.isBlank() ? "" : " — " + note), Obj.of("expenseId", exp.get("id"), "status",
                what));
    }

    /**
     * Send a DRAFT expense back to its raiser for correction (EX-2): the pending approval request is cancelled and the
     * expense becomes RETURNED; the raiser edits it and calls {@link #submit}.
     */
    @Transactional
    public Map<String, Object> returnForCorrection(String id, String reason) {
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (!"DRAFT".equals(String.valueOf(exp.get("status")))) {
            throw ApiException.badRequest("Only draft expenses can be returned for correction");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("A reason is required to return an expense");
        }
        String actorId = requireActor();
        if (actorId.equals(exp.get("createdById"))) {
            throw ApiException.forbidden("The person who raised an expense cannot return it");
        }
        String pending = pendingRequest(id);
        if (pending != null) {
            approvals.decide(pending, "rejected", "Returned for correction: " + reason);
        }
        jdbc.sql("UPDATE \"Expense\" SET status = 'RETURNED', \"approvalNotes\" = ?, \"updatedAt\" = " + NOW
                + " WHERE id = ?").params(reason, id).update();
        audit.recordInTx(AuditInput.of("Expense", id, "reject", null, Obj.of("reason", reason, "returned", true)));
        publish("expense.returned", Obj.of("expenseId", id));
        notifyRaiser(exp, "notifyOnDecision", "returned for correction", reason);
        return loadDecorated(id);
    }

    /** Resubmit a RETURNED expense to the approval engine (EX-2). */
    @Transactional
    public Map<String, Object> submit(String id) {
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (!"RETURNED".equals(String.valueOf(exp.get("status")))) {
            throw ApiException.badRequest("Only returned expenses can be resubmitted");
        }
        Map<String, Object> category = categoryRow(exp.get("categoryId"));
        assertCategoryRules(exp, category);
        controls.checkLimits(exp);
        routeForApproval(id, category, tagsFor(id), true);
        audit.recordInTx(AuditInput.of("Expense", id, "update", null, Obj.of("resubmitted", true)));
        publish("expense.submitted", Obj.of("expenseId", id));
        return loadDecorated(id);
    }

    private String pendingRequest(String id) {
        return jdbc.sql("SELECT id FROM \"ApprovalRequest\" WHERE \"organizationId\" = ? AND \"entityType\" = 'expense'"
                + " AND \"entityId\" = ? AND status = 'pending' LIMIT 1").params(org(), id).query(String.class)
                .optional().orElse(null);
    }

    /** Reject a draft expense. */
    @Transactional
    public Map<String, Object> reject(String id, String reason) {
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (!"DRAFT".equals(String.valueOf(exp.get("status")))) {
            throw ApiException.badRequest("Only draft expenses can be rejected");
        }
        String pending = pendingRequest(id);
        if (pending != null) {
            approvals.decide(pending, "rejected", reason);
        }
        jdbc.sql("UPDATE \"Expense\" SET status = 'REJECTED', \"approvalNotes\" = ?, \"updatedAt\" = " + NOW
                + " WHERE id = ?").params(reason, id).update();
        if (pending == null) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("reason", reason);
            audit.recordInTx(AuditInput.of("Expense", id, "reject", null, values));
        }
        notifyRaiser(exp, "notifyOnDecision", "rejected", reason);
        return loadDecorated(id);
    }

    /** Pay the residual of an approved / posted expense. */
    @Transactional
    public Map<String, Object> pay(String id, PayInput dto) {
        Map<String, Object> exp0 = expense(id);
        if (exp0 == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp0);
        Map<String, Object> gate = newTx.execute(s -> approvals.checkOrRequestApproval("expense", id,
                Obj.of("amount", JsNumbers.js(Money.dec(exp0.get("amount"))))));
        if (gate != null && Boolean.TRUE.equals(gate.get("needsApproval"))) {
            throw ApiException.badRequest("Approval required before paying this expense. Pending approval request "
                    + gate.get("requestId") + ".");
        }
        String payerId = requireActor();
        jdbc.sql("SELECT id FROM \"Expense\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org())
                .query().listOfRows();
        Map<String, Object> exp = expense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        String status = String.valueOf(exp.get("status"));
        if ("DRAFT".equals(status)) {
            throw ApiException.badRequest("Approve this expense before paying it");
        }
        if (!List.of("APPROVED", "POSTED").contains(status)) {
            throw ApiException.badRequest("Cannot pay an expense in status " + status);
        }
        if ("PAID".equals(String.valueOf(exp.get("paymentStatus")))) {
            throw ApiException.badRequest("Expense is already fully paid");
        }
        List<String> makers = new ArrayList<>();
        for (String k : List.of("createdById", "approvedById", "claimantId")) {
            if (exp.get(k) != null) {
                makers.add((String) exp.get(k));
            }
        }
        sod.assertSeparated(SegregationOfDutiesService.EXPENSE_PAYMENT, "Expense", id, makers);
        Map<String, Object> category = categoryRow(exp.get("categoryId"));
        payFx.set(new BigDecimal[] {dto.exchangeRate(), dto.foreignAmount()});
        try {
            recordPayment(exp, payerId, dto.paymentMethod(), dto.accountId(), dto.reference(), dto.paymentNotes(),
                    category, null, dto.amount());
        } finally {
            payFx.remove();
        }
        publish("expense.paid", Obj.of("expenseId", id));
        notifyRaiser(exp, "notifyOnPayment", "paid", null);
        Map<String, Object> result = loadDecorated(id);
        BusinessOutcome.record(jdbc, Obj.of("id", id, "paid", true), true);
        return result;
    }

    /** Void: reverse every posted payment JE and mark VOID. */
    @Transactional
    public Map<String, Object> voidExpense(String id, String voidReason) {
        if (voidReason == null || voidReason.trim().isEmpty()) {
            throw ApiException.badRequest("A void reason is required");
        }
        String actorId = requireActor();
        jdbc.sql("SELECT id FROM \"Expense\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org())
                .query().listOfRows();
        Map<String, Object> exp = expense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (List.of("VOID", "CANCELLED").contains(String.valueOf(exp.get("status")))) {
            throw ApiException.badRequest("Expense is already void/cancelled");
        }
        List<Map<String, Object>> payments = SqlRows.list(jdbc.sql("SELECT id, \"journalEntryId\", \"paidById\" FROM"
                + " \"ExpensePayment\" WHERE \"expenseId\" = ? AND \"organizationId\" = ? AND status = 'posted'")
                .params(id, org()));
        // EXP-R2: with the document-reversal pair on, whoever raised, approved or paid the expense does not void it
        List<String> makers = new ArrayList<>();
        for (String k : List.of("createdById", "approvedById")) {
            if (exp.get(k) != null) {
                makers.add((String) exp.get(k));
            }
        }
        payments.forEach(p -> {
            if (p.get("paidById") != null) {
                makers.add((String) p.get("paidById"));
            }
        });
        sod.assertSeparated(SegregationOfDutiesService.DOCUMENT_REVERSAL, "Expense", id, makers);
        for (Map<String, Object> p : payments) {
            if (p.get("journalEntryId") != null) {
                posting.reverse((String) p.get("journalEntryId"), null,
                        "Void expense " + exp.get("expenseCode") + ": " + voidReason);
            }
            jdbc.sql("UPDATE \"ExpensePayment\" SET status = 'void', \"voidReason\" = ? WHERE id = ?")
                    .params(voidReason, p.get("id")).update();
        }
        prepayments.cancelFor(id, "Void expense " + exp.get("expenseCode") + ": " + voidReason);
        String accrual = accrualEntry(id);
        if (accrual != null) {
            posting.reverse(accrual, null, "Void expense " + exp.get("expenseCode") + ": " + voidReason);
        }
        jdbc.sql("UPDATE \"Expense\" SET status = 'VOID', \"paymentStatus\" = 'UNPAID', \"amountPaid\" = 0, \"paidAt\" = NULL,"
                + " \"updatedAt\" = " + NOW + " WHERE id = ?").param(id).update();
        audit.recordInTx(AuditInput.of("Expense", id, "cancel", null, Obj.of("reason", voidReason, "reversedPayments",
                payments.size(), "reversedAccrual", accrual, "voidedBy", actorId)));
        BusinessOutcome.record(jdbc, Obj.of("id", id, "voided", true), true);
        publish("expense.voided", Obj.of("expenseId", id));
        return loadDecorated(id);
    }

    /** Soft delete an unpaid or voided expense. */
    @Transactional
    public Map<String, Object> remove(String id) {
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null) {
            throw ApiException.notFound("Expense not found");
        }
        notClaimLine(exp);
        if (!"UNPAID".equals(String.valueOf(exp.get("paymentStatus"))) && !"VOID".equals(String.valueOf(exp.get("status")))) {
            throw ApiException.badRequest("Only unpaid or voided expenses can be deleted");
        }
        String pendingOnDelete = pendingRequest(id);
        if (pendingOnDelete != null) {
            approvals.withdraw(pendingOnDelete, "Expense deleted");
        }
        prepayments.cancelFor(id, "Deleted expense " + exp.get("expenseCode"));
        String accrual = accrualEntry(id);
        if (accrual != null) {
            posting.reverse(accrual, null, "Deleted expense " + exp.get("expenseCode"));
        }
        jdbc.sql("UPDATE \"Expense\" SET \"deletedAt\" = " + NOW + ", \"updatedAt\" = " + NOW + " WHERE id = ?").param(id)
                .update();
        audit.recordInTx(AuditInput.of("Expense", id, "delete"));
        return Obj.of("id", id, "deleted", true);
    }

    /**
     * EXP-R1: apply a decision taken in the approvals inbox ({@code approval.decided}, delivered at least once) to a
     * DRAFT expense waiting on {@code requestId}. Approved → APPROVED and accrued; rejected → REJECTED. An expense no
     * longer waiting on that request (decided through this service, edited, voided) is left alone, and so is an
     * approval by the person who raised the expense (it stays DRAFT for a manual approval).
     */
    @Transactional
    public void applyInboxDecision(String id, String requestId, boolean approved) {
        Map<String, Object> exp = lockedExpense(id);
        if (exp == null || exp.get("claimId") != null || !"DRAFT".equals(String.valueOf(exp.get("status")))) {
            return;
        }
        String latest = jdbc.sql("SELECT id FROM \"ApprovalRequest\" WHERE \"organizationId\" = ? AND \"entityType\" ="
                + " 'expense' AND \"entityId\" = ? ORDER BY \"createdAt\" DESC LIMIT 1").params(org(), id)
                .query(String.class).optional().orElse(null);
        if (!requestId.equals(latest)) {
            return;
        }
        Map<String, Object> decision = SqlRows.one(jdbc.sql("SELECT \"approverId\", comment FROM \"ApprovalDecision\""
                + " WHERE \"requestId\" = ? AND \"organizationId\" = ? ORDER BY \"decidedAt\" DESC LIMIT 1")
                .params(requestId, org()));
        String approverId = decision == null ? null : (String) decision.get("approverId");
        String comment = decision == null ? null : (String) decision.get("comment");
        if (approved) {
            if (approverId != null && approverId.equals(exp.get("createdById"))) {
                return;
            }
            jdbc.sql("UPDATE \"Expense\" SET status = 'APPROVED', \"approvedById\" = ?, \"approvalNotes\" = ?,"
                    + " \"updatedAt\" = " + NOW + " WHERE id = ?").params(approverId, comment, id).update();
            accrueOnApproval(id);
            audit.recordInTx(AuditInput.of("Expense", id, "approve", null, Obj.of("approvedBy", approverId, "reason",
                    comment, "approvalRequestId", requestId)));
            notifyRaiser(exp, "notifyOnDecision", "approved", comment);
        } else {
            jdbc.sql("UPDATE \"Expense\" SET status = 'REJECTED', \"approvalNotes\" = ?, \"updatedAt\" = " + NOW
                    + " WHERE id = ?").params(comment, id).update();
            audit.recordInTx(AuditInput.of("Expense", id, "reject", null, Obj.of("reason", comment,
                    "approvalRequestId", requestId)));
            notifyRaiser(exp, "notifyOnDecision", "rejected", comment);
        }
    }

    // ------------------------------------------------------------------ EX-3 claim lines (ExpenseClaimService)

    /**
     * Insert one line of an expense claim: an employee-paid CREDIT expense in DRAFT, owned by {@code claimId}, with
     * category rules applied but no approval routing (the claim is approved as a whole). Returns the expense id.
     */
    @Transactional
    public String createClaimLine(CreateInput dto, Details details, String claimId, String claimantId) {
        String actorId = requireActor();
        Map<String, Object> category = dto.categoryId() != null && !dto.categoryId().isEmpty()
                ? categoryRow(dto.categoryId()) : null;
        if (dto.categoryId() != null && !dto.categoryId().isEmpty() && category == null) {
            throw ApiException.badRequest("Category not found");
        }
        String id = insertExpense(dto, actorId, false, null, category)[0];
        Details d = details == null ? Details.NONE : details;
        applyDetails(id, new Details(d.branchId(), d.departmentId(), d.costCenterId(), d.projectId(),
                d.receiptNumber(), d.dueDate(), "EMPLOYEE", claimantId, d.currencyCode(), d.exchangeRate(),
                d.foreignAmount(), d.taxId(), d.taxAmount(), d.capitalize(), d.allocations(), d.prepaidMonths(),
                d.prepaidStart()), category, true);
        jdbc.sql("UPDATE \"Expense\" SET \"claimId\" = ?, \"claimantId\" = ? WHERE id = ?").params(claimId, claimantId, id)
                .update();
        assertCategoryRules(expense(id), category);
        return id;
    }

    /** Lines of a claim (live rows), oldest first, in the decorated expense shape. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> claimLines(String claimId) {
        return decorate(SqlRows.list(Expense.class, jdbc.sql("SELECT * FROM \"Expense\" WHERE \"claimId\" = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY \"createdAt\", \"expenseCode\"")
                .params(claimId, org())).stream().peek(r -> r.put("category", category(r.get("categoryId")))).toList());
    }

    /** Spending limits for a claim line (EX-2 limits apply to claims on submit). */
    void checkClaimLineLimits(String expenseId) {
        controls.checkLimits(expense(expenseId));
    }

    /** Remove a claim line (draft / returned claim): soft delete, nothing was posted. */
    void deleteClaimLine(String expenseId) {
        jdbc.sql("UPDATE \"Expense\" SET \"deletedAt\" = " + NOW + ", \"updatedAt\" = " + NOW + " WHERE id = ? AND"
                + " \"organizationId\" = ?").params(expenseId, org()).update();
        audit.recordInTx(AuditInput.of("Expense", expenseId, "delete"));
    }

    /** Set the status of every live line of a claim (DRAFT, REJECTED, CANCELLED). */
    void setClaimLinesStatus(String claimId, String status, String notes) {
        jdbc.sql("UPDATE \"Expense\" SET status = ?::\"ExpenseStatus\", \"approvalNotes\" = COALESCE(?, \"approvalNotes\"),"
                + " \"updatedAt\" = " + NOW + " WHERE \"claimId\" = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(status, notes, claimId, org()).update();
    }

    /** Approve one claim line: APPROVED + accrual (Dr expense / Cr employee reimbursement payable). */
    void approveClaimLine(String expenseId, String approverId, String notes) {
        jdbc.sql("UPDATE \"Expense\" SET status = 'APPROVED', \"approvedById\" = ?, \"approvalNotes\" = ?, \"updatedAt\" = "
                + NOW + " WHERE id = ?").params(approverId, notes, expenseId).update();
        Map<String, Object> exp = expense(expenseId);
        postAccrual(exp, categoryRow(exp.get("categoryId")), null, false);
    }

    /** Pay {@code amount} of an approved claim line from a cash-equivalent account (Dr reimbursement payable / Cr cash). */
    void payClaimLine(String expenseId, String payerId, String method, String accountId, String reference,
            BigDecimal amount) {
        Map<String, Object> exp = expense(expenseId);
        recordPayment(exp, payerId, method, accountId, reference, null, categoryRow(exp.get("categoryId")), null, amount);
    }

    /** Residual (amount − paid) of an expense. */
    BigDecimal residual(String expenseId) {
        Map<String, Object> exp = expense(expenseId);
        return Money.dec(exp.get("amount")).subtract(Money.dec(exp.get("amountPaid")));
    }

    /**
     * Clear {@code amount} of an accrued expense's payable against a non-cash account (EX-3: an employee advance):
     * Dr the accrued payable / Cr {@code creditAccountId}, recorded as a payment with method {@code method}.
     * Returns the journal entry id.
     */
    String settleAgainst(String expenseId, BigDecimal amount, String creditAccountId, String method, String reference,
            String actorId) {
        Map<String, Object> exp = expense(expenseId);
        Map<String, Object> payable = accruedPayable(expenseId);
        if (payable == null) {
            throw ApiException.badRequest("Expense " + exp.get("expenseCode") + " is not accrued");
        }
        BigDecimal residual = Money.dec(exp.get("amount")).subtract(Money.dec(exp.get("amountPaid")));
        if (amount.signum() <= 0 || amount.compareTo(residual) > 0) {
            throw ApiException.badRequest("Settlement amount must be between 0 and the outstanding balance of "
                    + JsNumbers.dec(residual));
        }
        String paymentId = UUID.randomUUID().toString();
        String value = JsNumbers.dec(amount);
        String title = (String) exp.get("title");
        Map<String, Object> entry = posting.post(inExpenseCurrencyLegs(exp, PostingRequest.of("GEN", Instant.now(),
                "Expense " + exp.get("expenseCode") + " - " + title + " (" + method.toLowerCase() + ")",
                "expense_payment", expenseId, "expense_payment:" + paymentId,
                List.of(new Line((String) payable.get("accountId"), value, null, (String) payable.get("partnerId"),
                        title, null, null, null), Line.credit(creditAccountId, value, "Settled: " + title))),
                java.util.Set.of(creditAccountId)));
        jdbc.sql("INSERT INTO \"ExpensePayment\" (id, \"organizationId\", \"expenseId\", amount, \"paymentMethod\", reference,"
                        + " \"accountId\", \"paidById\", \"journalEntryId\", status, \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?, 'posted', " + NOW + ")")
                .params(paymentId, org(), expenseId, amount, method, reference, creditAccountId, actorId, entry.get("id"))
                .update();
        BigDecimal newPaid = Money.dec(exp.get("amountPaid")).add(amount);
        jdbc.sql("UPDATE \"Expense\" SET \"amountPaid\" = ?, \"paymentStatus\" = ?::\"ExpensePaymentStatus\", \"paidAt\" = "
                        + NOW + ", status = 'POSTED', \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(newPaid, newPaid.compareTo(Money.dec(exp.get("amount"))) >= 0 ? "PAID" : "PARTIALLY_PAID",
                        expenseId)
                .update();
        return (String) entry.get("id");
    }

    // ------------------------------------------------------------------ internals

    /** FX-2 E: the pay request's {exchangeRate, foreignAmount} for the current payment (null = not stated). */
    private static final ThreadLocal<BigDecimal[]> payFx = new ThreadLocal<>();

    /**
     * FX-2 E: how a payment of a foreign-currency expense settles. All amounts are functional except
     * {@code foreign}: the payable / expense side is relieved at the expense's own rate ({@code relief}), the cash side
     * at {@code cashBase} (functional account: foreign × payment rate; account held in the expense currency: its
     * carrying value) and the difference is realised FX.
     */
    record FxPay(String currency, BigDecimal foreign, BigDecimal relief, BigDecimal cashBase, boolean foreignCash) {}

    private void recordPayment(Map<String, Object> expense, String paidBy, String paymentMethod, String accountId,
            String reference, String paymentNotes, Map<String, Object> category, PostingTags explicitTags,
            BigDecimal requested) {
        BigDecimal residual = Money.dec(expense.get("amount")).subtract(Money.dec(expense.get("amountPaid")));
        if (residual.signum() <= 0) {
            throw ApiException.badRequest("Nothing left to pay");
        }
        BigDecimal[] fxIn = payFx.get();
        BigDecimal statedForeign = fxIn == null ? null : fxIn[1];
        BigDecimal amount = requested == null ? residual : requested;
        String expCcy = foreignCurrencyOf(expense);
        BigDecimal expRate = expCcy == null ? BigDecimal.ONE : Money.dec(expense.get("exchangeRate"));
        if (expCcy != null && statedForeign != null) {
            // FX-2 E: a foreign amount states the payment in the expense currency; relieved at the expense's rate
            if (statedForeign.signum() <= 0) {
                throw ApiException.badRequest("foreignAmount must be greater than zero");
            }
            BigDecimal foreignResidual = residual.divide(expRate, 6, RoundingMode.HALF_UP);
            amount = statedForeign.compareTo(foreignResidual) >= 0 ? residual
                    : statedForeign.multiply(expRate).setScale(6, RoundingMode.HALF_UP);
            if (statedForeign.compareTo(foreignResidual) > 0) {
                throw ApiException.badRequest("Payment amount " + JsNumbers.dec(statedForeign) + " " + expCcy
                        + " exceeds the outstanding balance of " + JsNumbers.dec(foreignResidual) + " " + expCcy);
            }
        }
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Payment amount must be greater than zero");
        }
        if (amount.compareTo(residual) > 0) {
            throw ApiException.badRequest("Payment amount " + JsNumbers.dec(amount)
                    + " exceeds the outstanding balance of " + JsNumbers.dec(residual));
        }
        String org = org();
        Map<String, Object> payable = accruedPayable((String) expense.get("id"));
        PostingTags tags = payable != null ? null
                : explicitTags != null ? explicitTags : tagsFor((String) expense.get("id"));
        String debit = payable != null ? (String) payable.get("accountId")
                : tags != null && tags.expenseAccountId() != null ? tags.expenseAccountId()
                : baseDebitAccount(expense, category);
        if (debit == null) {
            throw ApiException.badRequest("Configure an expense account (category ledger or default_expense mapping)"
                    + " before paying expenses");
        }
        TreasuryGuards.lockAccounts(jdbc, org, List.of(accountId));
        Map<String, Object> credit = SqlRows.one(jdbc.sql("SELECT a.id, a.name, c.\"isCashEquivalent\" FROM \"Account\" a"
                + " LEFT JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.id = ? AND a.\"organizationId\" = ?"
                + " AND a.\"isPostable\" = true AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL").params(accountId, org));
        if (credit == null || !Boolean.TRUE.equals(credit.get("isCashEquivalent"))) {
            throw ApiException.badRequest("Pay expenses from an active cash, bank or mobile-money account");
        }
        TreasuryGuards.assertNotDrawerAccount(jdbc, org, (String) credit.get("id"), "An expense payment");
        FxPay fx = fxPay(expense, expCcy, expRate, amount, residual, (String) credit.get("id"), (String) credit.get("name"),
                payable != null, fxIn == null ? null : fxIn[0]);
        BigDecimal cashOut = fx == null ? amount : fx.cashBase();
        pettyCash.assertCanSpend((String) credit.get("id"), cashOut);
        if (fx == null || !fx.foreignCash()) {
            TreasuryGuards.assertSufficientFunds(jdbc, org, (String) credit.get("id"), cashOut,
                    (String) credit.get("name"));
        }
        String paymentId = UUID.randomUUID().toString();
        String title = (String) expense.get("title");
        String value = JsNumbers.dec(amount);
        List<Line> lines = new ArrayList<>();
        if (payable != null) {
            lines.add(new Line(debit, value, null, (String) payable.get("partnerId"), title, null, null, null));
        } else {
            if (tags == null) {
                checkBudgets(expense, category, amount);
            }
            lines.addAll(debitLines(expense, category, tags, amount));
        }
        java.util.Set<String> untagged = new java.util.HashSet<>(java.util.Set.of((String) credit.get("id")));
        if (fx == null) {
            lines.add(Line.credit((String) credit.get("id"), value, "Paid: " + title));
        } else {
            // FX-2 E: cash at its own value; the gap to the expense-rate relief is realised FX
            lines.add(Line.credit((String) credit.get("id"), JsNumbers.dec(fx.cashBase()), "Paid: " + title));
            BigDecimal diff = fx.relief().subtract(fx.cashBase());
            String fxLabel = "Realised FX · " + fx.currency() + " expense " + expense.get("expenseCode");
            if (diff.signum() > 0) {
                String gain = accounts.byMapping("fx_gain");
                untagged.add(gain);
                lines.add(Line.credit(gain, JsNumbers.dec(diff), fxLabel));
            } else if (diff.signum() < 0) {
                String loss = accounts.byMapping("fx_loss");
                untagged.add(loss);
                lines.add(Line.debit(loss, JsNumbers.dec(diff.negate()), fxLabel));
            }
        }
        PostingRequest req = inExpenseCurrencyLegs(expense, PostingRequest.of(journalForMethod(paymentMethod),
                Instant.now(), "Expense " + expense.get("expenseCode") + " - " + title, "expense_payment",
                (String) expense.get("id"), "expense_payment:" + paymentId, lines), untagged);
        if (fx != null && fx.foreignCash()) {
            String cash = (String) credit.get("id");
            String fxQty = JsNumbers.dec(fx.foreign());
            req = new PostingRequest(req.journalCode(), req.date(), req.description(), req.currencyId(),
                    req.exchangeRate(), req.sourceType(), req.sourceId(), req.postingType(), req.postingKey(),
                    req.branchId(), req.costCenterId(), req.dimensions(), req.lines().stream()
                            .map(l -> cash.equals(l.accountId()) ? l.inCurrency(fx.currency(), fxQty) : l).toList());
        }
        Map<String, Object> entry = posting.post(req);
        if (payable == null && tags == null) {
            prepayments.ensureSchedule(expense, resolveExpenseAccountId(category), net(expense));
        }
        jdbc.sql("INSERT INTO \"ExpensePayment\" (id, \"organizationId\", \"expenseId\", amount, \"paymentMethod\", reference,"
                        + " \"paymentNotes\", \"accountId\", \"paidById\", \"journalEntryId\", status, \"createdAt\") VALUES (?,"
                        + " ?, ?, ?, ?, ?, ?, ?, ?, ?, 'posted', " + NOW + ")")
                .params(paymentId, org, expense.get("id"), amount, paymentMethod, reference, paymentNotes, accountId,
                        paidBy, entry.get("id"))
                .update();
        BigDecimal newPaid = Money.dec(expense.get("amountPaid")).add(amount);
        String status = String.valueOf(expense.get("status"));
        jdbc.sql("UPDATE \"Expense\" SET \"amountPaid\" = ?, \"paymentStatus\" = ?::\"ExpensePaymentStatus\", \"paidAt\" = "
                        + NOW + ", status = ?::\"ExpenseStatus\", \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(newPaid, newPaid.compareTo(Money.dec(expense.get("amount"))) >= 0 ? "PAID" : "PARTIALLY_PAID",
                        "APPROVED".equals(status) || "DRAFT".equals(status) ? "POSTED" : status, expense.get("id"))
                .update();
        Map<String, Object> values = Obj.of("paymentId", paymentId, "amount", value, "method", paymentMethod, "reason",
                paymentNotes, "journalEntryId", entry.get("id"));
        audit.recordInTx(AuditInput.of("ExpensePayment", (String) expense.get("id"), "post", null, values));
    }

    /** The expense's currency when it is foreign (differs from the functional currency, with a rate), else null. */
    private String foreignCurrencyOf(Map<String, Object> exp) {
        String ccy = (String) exp.get("currencyCode");
        Object rate = exp.get("exchangeRate");
        if (ccy == null || ccy.isBlank() || rate == null || Money.dec(rate).signum() <= 0) {
            return null;
        }
        String base = ForeignCash.functional(jdbc, org());
        return ccy.equalsIgnoreCase(base) ? null : ccy.toUpperCase();
    }

    /**
     * FX-2 E (owner decision 5): settlement of a payment from {@code cashAccount}.
     * <ul>
     *   <li>functional expense: only a functional account (an account held in another currency is refused);</li>
     *   <li>foreign expense from an account held in its currency: cash relieved at carrying value (funds checked in the
     *       currency), relief at the expense rate, difference realised;</li>
     *   <li>foreign accrued expense from a functional account: cash = foreign × the payment-date rate (stated, else the
     *       {@code expense} rate policy), difference realised;</li>
     *   <li>foreign expense paid at recognition from a functional account: at the expense's own rate, no FX (null).</li>
     * </ul>
     * An account held in a third currency is refused.
     */
    private FxPay fxPay(Map<String, Object> expense, String expCcy, BigDecimal expRate, BigDecimal amount,
            BigDecimal residual, String cashAccount, String cashName, boolean accrued, BigDecimal statedRate) {
        String org = org();
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org, cashAccount);
        if (held != null && (expCcy == null || !held.currency().equalsIgnoreCase(expCcy))) {
            throw ApiException.badRequest("Account " + held.name() + " is held in " + held.currency() + "; it can only"
                    + " pay " + held.currency() + " expenses");
        }
        if (expCcy == null) {
            return null;
        }
        BigDecimal relief = amount;
        BigDecimal foreign = amount.compareTo(residual) == 0
                ? residual.divide(expRate, 6, RoundingMode.HALF_UP)
                : amount.divide(expRate, 6, RoundingMode.HALF_UP);
        if (held != null) {
            ForeignCash.Balance bal = ForeignCash.balance(jdbc, org, cashAccount, expCcy);
            ForeignCash.assertFunds(bal, foreign, cashName, expCcy);
            BigDecimal spot = statedRate != null ? statedRate
                    : currency.resolve(expCcy, ForeignCash.functional(jdbc, org), null, Instant.now(), "expense").rate();
            return new FxPay(expCcy, foreign, relief, ForeignCash.relieve(bal, foreign, spot), true);
        }
        if (!accrued) {
            return null;
        }
        BigDecimal payRate = currency.resolveStated(expCcy, ForeignCash.functional(jdbc, org), statedRate, Instant.now(),
                "expense").rate();
        return new FxPay(expCcy, foreign, relief, foreign.multiply(payRate).setScale(6, RoundingMode.HALF_UP), false);
    }

    // ------------------------------------------------------------------ accrual (ADR-S051)

    private Map<String, Object> categoryRow(Object categoryId) {
        return categoryId == null ? null : SqlRows.one(jdbc.sql("SELECT * FROM \"ExpenseCategory\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(categoryId, org()));
    }

    private void accrueOnApproval(String id) {
        Map<String, Object> exp = expense(id);
        postAccrual(exp, categoryRow(exp.get("categoryId")), tagsFor(id), false);
    }

    /** The live (posted, not reversed) accrual entry of an expense, or null. */
    private String accrualEntry(String expenseId) {
        return jdbc.sql("SELECT id FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND \"sourceType\" = ?"
                        + " AND \"sourceId\" = ? AND status = 'posted' ORDER BY \"createdAt\" DESC LIMIT 1")
                .params(org(), ACCRUAL_SOURCE, expenseId).query(String.class).optional().orElse(null);
    }

    /** Payable account + partner credited by the live accrual of an expense, or null (no accrual). */
    private Map<String, Object> accruedPayable(String expenseId) {
        String entry = accrualEntry(expenseId);
        return entry == null ? null : SqlRows.one(jdbc.sql("SELECT \"accountId\", \"partnerId\" FROM \"JournalLine\""
                + " WHERE \"journalEntryId\" = ? AND credit > 0 ORDER BY \"accountId\" LIMIT 1").param(entry));
    }

    /**
     * Recognise an approved CREDIT expense: Dr expense (category ledger / default, or the source module's account
     * and tags) / Cr the supplier's payable (override, else {@code accounts_payable}) on the expense date. CASH
     * expenses and already-accrued ones are skipped ({@code replacing}: the caller has just reversed the live
     * accrual in this transaction, whose status flip is not yet visible to JDBC).
     */
    private void postAccrual(Map<String, Object> exp, Map<String, Object> category, PostingTags tags,
            boolean replacing) {
        if (exp == null || !"CREDIT".equals(String.valueOf(exp.get("paymentType")))
                || (!replacing && accrualEntry((String) exp.get("id")) != null)) {
            return;
        }
        String id = (String) exp.get("id");
        String debit = tags != null && tags.expenseAccountId() != null ? tags.expenseAccountId()
                : baseDebitAccount(exp, category);
        if (debit == null) {
            throw ApiException.badRequest("Configure an expense account (category ledger or default_expense mapping)"
                    + " before approving expenses");
        }
        if (tags == null) {
            checkBudgets(exp, category, Money.dec(exp.get("amount")));
        }
        boolean employee = "EMPLOYEE".equals(exp.get("paidBy"));
        String supplierId = employee ? null : (String) exp.get("supplierId");
        String payable = supplierId == null ? null : jdbc.sql("SELECT \"payableAccountId\" FROM \"Partner\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(supplierId, org()).query(String.class).optional().orElse(null);
        if (payable == null) {
            payable = employee ? reimbursementPayable() : accounts.byMapping("accounts_payable");
        }
        String value = JsNumbers.dec(Money.dec(exp.get("amount")));
        String title = (String) exp.get("title");
        long seq = jdbc.sql("SELECT count(*) FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND \"sourceType\" = ?"
                + " AND \"sourceId\" = ?").params(org(), ACCRUAL_SOURCE, id).query(Long.class).single();
        Object d = exp.get("expenseDate");
        Instant date = d instanceof java.sql.Timestamp t ? t.toInstant()
                : d instanceof java.time.LocalDateTime l ? l.toInstant(ZoneOffset.UTC)
                : d instanceof Instant i ? i : EntityPatch.toInstant(String.valueOf(d));
        List<Line> lines = new ArrayList<>(debitLines(exp, category, tags, Money.dec(exp.get("amount"))));
        lines.add(new Line(payable, null, value, supplierId, "Payable: " + title, null, null, null));
        Map<String, Object> entry = posting.post(inExpenseCurrency(exp, PostingRequest.of("GEN", date, "Expense "
                + exp.get("expenseCode") + " - " + title + " (accrued)", ACCRUAL_SOURCE, id, ACCRUAL_SOURCE + ":" + id
                + ":" + (seq + 1), lines)));
        audit.recordInTx(AuditInput.of("Expense", id, "post", null, Obj.of("accrualJournalEntryId", entry.get("id"),
                "amount", value)));
        if (tags == null) {
            prepayments.ensureSchedule(exp, resolveExpenseAccountId(category), net(exp));
        }
    }

    // ------------------------------------------------------------------ EX-1 details, allocations, debit lines

    /** Employee reimbursement payable (created with its mapping on first use). */
    String reimbursementPayable() {
        return accounts.ensureByCode("2189", "Employee Reimbursements Payable", "current_liability",
                "employee_reimbursement_payable");
    }

    private static boolean touched(Details d) {
        for (java.lang.reflect.RecordComponent c : Details.class.getRecordComponents()) {
            try {
                if (EntityPatch.present(c.getName(), c.getAccessor().invoke(d))) {
                    return true;
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return false;
    }

    private List<Map<String, Object>> allocations(String expenseId) {
        return SqlRows.list(jdbc.sql("SELECT * FROM \"ExpenseAllocation\" WHERE \"expenseId\" = ? AND"
                + " \"organizationId\" = ? ORDER BY \"lineNo\"").params(expenseId, org()));
    }

    /** Net of tax. */
    static BigDecimal net(Map<String, Object> exp) {
        return Money.dec(exp.get("amount")).subtract(Money.dec(exp.get("taxAmount")));
    }

    private boolean exists(String table, String id) {
        return id == null || jdbc.sql("SELECT count(*) FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()).query(Long.class).single() > 0;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /**
     * Write the EX-1 fields of an expense (on create: every non-null field plus category defaults; on update: the
     * fields sent) and its allocation lines; validates references, tax, currency and the allocation total.
     */
    private void applyDetails(String id, Details d, Map<String, Object> category, boolean creating) {
        Map<String, Object> exp = expense(id);
        Map<String, Object> set = new LinkedHashMap<>();
        for (String[] ref : new String[][] {{"branchId", d.branchId(), "Branch"},
                {"costCenterId", d.costCenterId(), "CostCenter"}, {"projectId", d.projectId(), "Project"},
                {"claimantId", d.claimantId(), "User"}}) {
            if (EntityPatch.present(ref[0], ref[1])) {
                String v = blankToNull(ref[1]);
                if (!exists(ref[2], v)) {
                    throw ApiException.badRequest(ref[2].replaceAll("([a-z])([A-Z])", "$1 $2") + " not found");
                }
                set.put(ref[0], v);
            }
        }
        for (String[] f : new String[][] {{"departmentId", d.departmentId()}, {"receiptNumber", d.receiptNumber()},
                {"currencyCode", d.currencyCode()}}) {
            if (EntityPatch.present(f[0], f[1])) {
                set.put(f[0], blankToNull(f[1]));
            }
        }
        if (EntityPatch.present("dueDate", d.dueDate())) {
            set.put("dueDate", blankToNull(d.dueDate()) == null ? null : SqlRows.ts(EntityPatch.toInstant(d.dueDate())));
        }
        if (d.paidBy() != null) {
            if (!List.of("COMPANY", "EMPLOYEE").contains(d.paidBy())) {
                throw ApiException.badRequest("paidBy must be one of the following values: COMPANY, EMPLOYEE");
            }
            set.put("paidBy", d.paidBy());
        }
        if (d.capitalize() != null) {
            set.put("capitalize", d.capitalize());
        }
        if (EntityPatch.present("prepaidMonths", d.prepaidMonths())) {
            if (d.prepaidMonths() != null && (d.prepaidMonths() < 1 || d.prepaidMonths() > 120)) {
                throw ApiException.badRequest("prepaidMonths must be between 1 and 120");
            }
            set.put("prepaidMonths", d.prepaidMonths());
        }
        if (EntityPatch.present("prepaidStart", d.prepaidStart())) {
            set.put("prepaidStart", blankToNull(d.prepaidStart()) == null ? null
                    : java.sql.Date.valueOf(BusinessZone.date(d.prepaidStart())));
        }
        if (EntityPatch.present("exchangeRate", d.exchangeRate())) {
            set.put("exchangeRate", d.exchangeRate());
        }
        if (EntityPatch.present("foreignAmount", d.foreignAmount())) {
            set.put("foreignAmount", d.foreignAmount());
        }
        boolean taxSent = EntityPatch.present("taxId", d.taxId()) || EntityPatch.present("taxAmount", d.taxAmount());
        String taxId = EntityPatch.present("taxId", d.taxId()) ? blankToNull(d.taxId()) : (String) exp.get("taxId");
        if (creating && taxId == null && d.taxAmount() == null && category != null) {
            taxId = (String) category.get("defaultTaxId");
            taxSent = taxId != null;
        }
        if (creating && !set.containsKey("costCenterId") && category != null && category.get("defaultCostCenterId") != null) {
            set.put("costCenterId", category.get("defaultCostCenterId"));
        }
        BigDecimal amount = Money.dec(exp.get("amount"));
        if (taxSent || (EntityPatch.present("amount", null) && exp.get("taxId") != null)) {
            BigDecimal tax = d.taxAmount();
            if (tax == null && taxId != null) {
                Map<String, Object> t = SqlRows.one(jdbc.sql("SELECT rate FROM \"Tax\" WHERE id = ? AND"
                        + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(taxId, org()));
                if (t == null) {
                    throw ApiException.badRequest("Tax not found");
                }
                BigDecimal rate = Money.dec(t.get("rate"));
                tax = amount.multiply(rate).divide(new BigDecimal("100").add(rate), 2, RoundingMode.HALF_UP);
            }
            tax = tax == null ? BigDecimal.ZERO : tax;
            if (tax.signum() < 0 || tax.compareTo(amount) >= 0) {
                throw ApiException.badRequest("Tax amount must be at least 0 and less than the expense amount");
            }
            assertInputTax(taxId, tax);
            set.put("taxId", taxId);
            set.put("taxAmount", tax);
        }
        if (!set.isEmpty()) {
            StringBuilder sql = new StringBuilder("\"updatedAt\" = " + NOW);
            List<Object> params = new ArrayList<>();
            set.forEach((k, v) -> {
                sql.append(", \"").append(k).append("\" = ?");
                params.add(v);
            });
            params.add(id);
            jdbc.sql("UPDATE \"Expense\" SET " + sql + " WHERE id = ?").params(params).update();
        }
        if (creating && set.get("claimantId") == null && "EMPLOYEE".equals(set.get("paidBy"))) {
            jdbc.sql("UPDATE \"Expense\" SET \"claimantId\" = \"createdById\" WHERE id = ?").param(id).update();
        }
        if (d.allocations() != null) {
            writeAllocations(id, d.allocations());
        }
    }

    private void writeAllocations(String id, List<Allocation> lines) {
        jdbc.sql("DELETE FROM \"ExpenseAllocation\" WHERE \"expenseId\" = ? AND \"organizationId\" = ?")
                .params(id, org()).update();
        if (lines.isEmpty()) {
            return;
        }
        boolean byPercent = lines.getFirst().percent() != null && lines.getFirst().amount() == null;
        int n = 0;
        for (Allocation a : lines) {
            n++;
            if (byPercent ? a.percent() == null || a.amount() != null : a.amount() == null) {
                throw ApiException.badRequest("Allocation lines must all use either amount or percent");
            }
            if (!exists("CostCenter", blankToNull(a.costCenterId())) || !exists("Branch", blankToNull(a.branchId()))
                    || !exists("Project", blankToNull(a.projectId()))) {
                throw ApiException.badRequest("Allocation line " + n + ": cost center, branch or project not found");
            }
            if (a.accountId() != null && jdbc.sql("SELECT count(*) FROM \"Account\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"isPostable\" AND \"isActive\" AND \"deletedAt\" IS NULL")
                    .params(a.accountId(), org()).query(Long.class).single() == 0) {
                throw ApiException.badRequest("Allocation line " + n + ": account must be a postable, active account");
            }
            // Control-account policy (V518, "close now"): an expense line never debits a designated AR / AP account.
            ControlAccountGuards.assertNotControl(jdbc, org(), "Expense allocation line " + n, blankToNull(a.accountId()));
            jdbc.sql("INSERT INTO \"ExpenseAllocation\" (id, \"organizationId\", \"expenseId\", \"lineNo\", amount,"
                            + " percent, \"accountId\", \"costCenterId\", \"costAllocationRuleId\", \"branchId\","
                            + " \"departmentId\", \"projectId\", description) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), org(), id, n, byPercent ? BigDecimal.ONE : a.amount(),
                            a.percent(), blankToNull(a.accountId()), blankToNull(a.costCenterId()),
                            blankToNull(a.costAllocationRuleId()), blankToNull(a.branchId()),
                            blankToNull(a.departmentId()), blankToNull(a.projectId()), a.description())
                    .update();
        }
    }

    /**
     * Category and allocation rules on the saved row: receipt required, reimbursable for EMPLOYEE, capitalise allowed,
     * EMPLOYEE = CREDIT, currency product, and allocation lines that add up to the net (percent lines are re-spread).
     */
    private void assertCategoryRules(Map<String, Object> exp, Map<String, Object> category) {
        String id = (String) exp.get("id");
        BigDecimal amount = Money.dec(exp.get("amount"));
        String cat = category == null ? null : (String) category.get("name");
        if (category != null && Boolean.TRUE.equals(category.get("receiptRequired"))
                && blankToNull((String) exp.get("receiptNumber")) == null) {
            throw ApiException.badRequest("Category " + cat + " requires a receipt: enter the receipt or invoice number");
        }
        boolean employee = "EMPLOYEE".equals(exp.get("paidBy"));
        if (employee && category != null && Boolean.FALSE.equals(category.get("reimbursable"))) {
            throw ApiException.badRequest("Category " + cat + " is not reimbursable");
        }
        if (employee && !"CREDIT".equals(String.valueOf(exp.get("paymentType")))) {
            throw ApiException.badRequest("An expense paid by an employee is reimbursed later: record it as CREDIT");
        }
        if (exp.get("prepaidMonths") != null && Boolean.TRUE.equals(exp.get("capitalize"))) {
            throw ApiException.badRequest("An expense is either prepaid or capitalised, not both");
        }
        if (exp.get("prepaidMonths") != null && !allocations(id).isEmpty()) {
            throw ApiException.badRequest("A prepaid expense is released to one cost centre: remove the allocation lines");
        }
        if (Boolean.TRUE.equals(exp.get("capitalize")) && (category == null
                || !Boolean.TRUE.equals(category.get("canCapitalise")))) {
            throw ApiException.badRequest("Only expenses in a category that allows capitalisation can be capitalised");
        }
        if (exp.get("foreignAmount") != null && exp.get("exchangeRate") != null) {
            BigDecimal expected = Money.dec(exp.get("foreignAmount")).multiply(Money.dec(exp.get("exchangeRate")))
                    .setScale(2, RoundingMode.HALF_UP);
            if (expected.subtract(amount).abs().compareTo(new BigDecimal("0.01")) > 0) {
                throw ApiException.badRequest("Amount " + JsNumbers.dec(amount) + " must equal foreignAmount × exchangeRate ("
                        + expected.toPlainString() + ")");
            }
        }
        List<Map<String, Object>> allocs = allocations(id);
        if (allocs.isEmpty()) {
            return;
        }
        BigDecimal net = net(exp);
        if (allocs.getFirst().get("percent") != null) {
            BigDecimal total = allocs.stream().map(a -> Money.dec(a.get("percent"))).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (total.subtract(new BigDecimal("100")).abs().compareTo(new BigDecimal("0.0001")) > 0) {
                throw ApiException.badRequest("Allocation percentages must add up to 100 (got " + total.stripTrailingZeros()
                        .toPlainString() + ")");
            }
            BigDecimal left = net;
            for (int i = 0; i < allocs.size(); i++) {
                Map<String, Object> a = allocs.get(i);
                BigDecimal part = i == allocs.size() - 1 ? left
                        : net.multiply(Money.dec(a.get("percent"))).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
                left = left.subtract(part);
                if (part.signum() <= 0) {
                    throw ApiException.badRequest("Allocation line " + (i + 1) + " is zero");
                }
                jdbc.sql("UPDATE \"ExpenseAllocation\" SET amount = ? WHERE id = ?").params(part, a.get("id")).update();
            }
            return;
        }
        BigDecimal total = allocs.stream().map(a -> Money.dec(a.get("amount"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.subtract(net).abs().compareTo(new BigDecimal("0.005")) > 0) {
            throw ApiException.badRequest("Allocation lines must add up to the net amount " + JsNumbers.dec(net)
                    + " (got " + JsNumbers.dec(total) + ")");
        }
    }

    /** The account the net of an expense debits: the category's asset account when capitalised, else the expense one. */
    private String baseDebitAccount(Map<String, Object> exp, Map<String, Object> category) {
        if (exp.get("prepaidMonths") != null) {
            return prepayments.prepaidAccount();
        }
        if (Boolean.TRUE.equals(exp.get("capitalize"))) {
            String asset = category != null && category.get("assetAccountId") != null
                    ? (String) category.get("assetAccountId") : accounts.byMapping("fixed_asset_valuation");
            return toAssetClearing(asset);
        }
        return resolveExpenseAccountId(category);
    }

    /**
     * ADR-S103: cost on an account the fixed-asset register carries would be in the GL without an asset behind it
     * (the register and the GL would disagree). While the fixed-asset module is on, a capitalised expense debits the
     * asset clearing account instead; the asset's acquisition record (Dr cost / Cr asset clearing) clears it.
     */
    private String toAssetClearing(String account) {
        var register = assetCapitalisation == null ? null : assetCapitalisation.getIfAvailable();
        var access = moduleAccess == null ? null : moduleAccess.getIfAvailable();
        if (register == null || access == null || !access.allowed("fixed-asset")
                || !register.isRegisterCostAccount(account)) {
            return account;
        }
        return register.clearingAccount();
    }

    private static Map<String, Object> dims(Object departmentId, Object projectId, Object ruleId) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (departmentId != null) {
            d.put("departmentId", departmentId);
        }
        if (projectId != null) {
            d.put("projectId", projectId);
        }
        if (ruleId != null) {
            d.put("costAllocationRuleId", ruleId);
        }
        return d.isEmpty() ? null : d;
    }

    private static Object either(Object a, Object b) {
        return a != null ? a : b;
    }

    /**
     * Debit lines for {@code gross} of an expense (its whole amount, or a payment's share of it): a source module's
     * tags give one line as before; otherwise the net is spread over the allocation lines (or one line with the
     * expense's branch / cost centre / department / project) and the tax share goes to {@code tax_receivable}.
     */
    private List<Line> debitLines(Map<String, Object> exp, Map<String, Object> category, PostingTags tags,
            BigDecimal gross) {
        String title = (String) exp.get("title");
        if (tags != null) {
            String acc = tags.expenseAccountId() != null ? tags.expenseAccountId() : baseDebitAccount(exp, category);
            assertDebitAccounts(java.util.Collections.singletonList(acc));
            return List.of(new Line(acc, JsNumbers.dec(gross), null, null, title, tags.branchId(), tags.costCenterId(),
                    tags.dimensions()));
        }
        BigDecimal amount = Money.dec(exp.get("amount"));
        BigDecimal taxTotal = Money.dec(exp.get("taxAmount"));
        BigDecimal tax = gross.compareTo(amount) == 0 ? taxTotal
                : taxTotal.multiply(gross).divide(amount, 2, RoundingMode.HALF_UP);
        BigDecimal net = gross.subtract(tax);
        String base = baseDebitAccount(exp, category);
        List<Line> lines = new ArrayList<>();
        List<Map<String, Object>> allocs = allocations((String) exp.get("id"));
        if (allocs.isEmpty()) {
            Map<String, Object> d = dims(exp.get("departmentId"), exp.get("projectId"), null);
            lines.add(exp.get("branchId") == null && exp.get("costCenterId") == null && d == null
                    ? Line.debit(base, JsNumbers.dec(net), title)
                    : new Line(base, JsNumbers.dec(net), null, null, title, (String) exp.get("branchId"),
                            (String) exp.get("costCenterId"), d));
        } else {
            BigDecimal allocTotal = allocs.stream().map(a -> Money.dec(a.get("amount"))).reduce(BigDecimal.ZERO,
                    BigDecimal::add);
            BigDecimal left = net;
            for (int i = 0; i < allocs.size(); i++) {
                Map<String, Object> a = allocs.get(i);
                BigDecimal part = i == allocs.size() - 1 ? left
                        : net.multiply(Money.dec(a.get("amount"))).divide(allocTotal, 2, RoundingMode.HALF_UP);
                left = left.subtract(part);
                if (part.signum() == 0) {
                    continue;
                }
                String acc = a.get("accountId") != null ? (String) a.get("accountId") : base;
                lines.add(new Line(acc, JsNumbers.dec(part), null, null,
                        a.get("description") != null ? (String) a.get("description") : title,
                        (String) either(a.get("branchId"), exp.get("branchId")),
                        (String) either(a.get("costCenterId"), exp.get("costCenterId")),
                        dims(either(a.get("departmentId"), exp.get("departmentId")),
                                either(a.get("projectId"), exp.get("projectId")), a.get("costAllocationRuleId"))));
            }
        }
        assertDebitAccounts(lines.stream().map(Line::accountId).toList());
        if (tax.signum() > 0) {
            lines.add(Line.debit(accounts.byMapping("tax_receivable"), JsNumbers.dec(tax), "Input tax: " + title));
        }
        return lines;
    }

    /**
     * EXP-R2: the budget check runs per debit account, branch and cost centre with that line's share of the net, as the
     * expense will actually post (allocation lines can debit other accounts and branches than the base account).
     */
    private void checkBudgets(Map<String, Object> exp, Map<String, Object> category, BigDecimal gross) {
        String mode = category == null ? null : (String) category.get("budgetControl");
        if (mode == null || "none".equals(mode)) {
            return;
        }
        String taxAccount = Money.dec(exp.get("taxAmount")).signum() > 0 ? accounts.byMappingOptional("tax_receivable")
                : null;
        Map<List<String>, BigDecimal> shares = new LinkedHashMap<>();
        for (Line l : debitLines(exp, category, null, gross)) {
            if (l.debit() == null || l.accountId().equals(taxAccount)) {
                continue;
            }
            shares.merge(java.util.Arrays.asList(l.accountId(), l.branchId(), l.costCenterId()),
                    new BigDecimal(String.valueOf(l.debit())), BigDecimal::add);
        }
        shares.forEach((k, v) -> {
            Map<String, Object> scoped = new HashMap<>(exp);
            scoped.put("branchId", k.get(1));
            scoped.put("costCenterId", k.get(2));
            controls.checkBudget(scoped, category, k.get(0), v);
        });
    }

    /**
     * Control-account policy (V518, "close now"), at posting: the expense side of an expense posts in system context,
     * so an allocation account saved before the policy, a category ledger / asset account or a source module's account
     * on a designated AR / AP control account would move AR / AP outside the sub-ledger. Refused.
     */
    private void assertDebitAccounts(List<String> accountIds) {
        ControlAccountGuards.assertNotControl(jdbc, org(), "Expense debit account (allocation line, category ledger"
                + " or asset account, or the source module's account)", accountIds);
    }

    /** The first tagger claiming the expense, or null (no tagger registered / none owns it). */
    private PostingTags tagsFor(String expenseId) {
        for (ExpensePostingTagger t : taggers) {
            PostingTags tags = t.tagsFor(expenseId);
            if (tags != null) {
                return tags;
            }
        }
        Map<String, Object> link = SqlRows.one(jdbc.sql("SELECT \"debitAccountId\", \"costCenterId\", dimensions::text AS dims"
                + " FROM \"ExpenseSourceLink\" WHERE \"expenseId\" = ? AND \"organizationId\" = ?").params(expenseId, org()));
        return link == null ? null : new PostingTags((String) link.get("costCenterId"), null,
                sourceDimensions((String) link.get("dims")), (String) link.get("debitAccountId"));
    }

    private static Map<String, Object> sourceDimensions(String json) {
        if (json == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        com.inventoryerp.shared.web.EntityJson.tree(json).properties()
                .forEach(e -> out.put(e.getKey(), e.getValue().isNull() ? null : e.getValue().asString()));
        return out.isEmpty() ? null : out;
    }

    private String resolveExpenseAccountId(Map<String, Object> category) {
        String org = org();
        if (category != null && category.get("ledgerAccountId") != null) {
            String acc = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                            + " WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL AND a.\"isPostable\" = true"
                            + " AND a.\"isActive\" = true AND c.classification = 'expense'")
                    .params(category.get("ledgerAccountId"), org).query(String.class).optional().orElse(null);
            if (acc != null) {
                return acc;
            }
        }
        String mapping = jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key ="
                + " 'default_expense' AND \"deletedAt\" IS NULL LIMIT 1").param(org).query(String.class).optional()
                .orElse(null);
        if (mapping != null) {
            return mapping;
        }
        return jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE"
                        + " a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL AND c.classification = 'expense'"
                        + " AND a.\"isPostable\" = true AND a.\"isActive\" = true AND a.\"deprecatedAt\" IS NULL"
                        + " ORDER BY a.\"sortOrder\" ASC, a.code ASC LIMIT 1")
                .param(org).query(String.class).optional().orElse(null);
    }

    private static String requireActor() {
        String userId = TenantContext.userId();
        if (userId == null) {
            throw ApiException.forbidden("An authenticated user is required");
        }
        return userId;
    }

    /** Frontend shape: nested category / supplier / createdBy / approvedBy + latest payment method / reference. */
    private List<Map<String, Object>> decorate(List<Map<String, Object>> rows) {
        LinkedHashSet<String> supplierIds = new LinkedHashSet<>();
        LinkedHashSet<String> userIds = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            if (r.get("supplierId") != null) {
                supplierIds.add((String) r.get("supplierId"));
            }
            for (String k : List.of("createdById", "approvedById")) {
                if (r.get(k) != null) {
                    userIds.add((String) r.get(k));
                }
            }
        }
        Map<String, Map<String, Object>> suppliers = new HashMap<>();
        if (!supplierIds.isEmpty()) {
            for (Map<String, Object> s : jdbc.sql("SELECT id, name, phone FROM \"Partner\" WHERE id IN (:ids)"
                    + " AND \"organizationId\" = :org AND \"deletedAt\" IS NULL").param("ids", List.copyOf(supplierIds))
                    .param("org", org()).query().listOfRows()) {
                suppliers.put((String) s.get("id"), s);
            }
        }
        Map<String, Map<String, Object>> users = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (Map<String, Object> u : jdbc.sql("SELECT id, \"firstName\", \"lastName\" FROM \"User\" WHERE id IN (:ids)"
                    + " AND \"organizationId\" = :org AND \"deletedAt\" IS NULL").param("ids", List.copyOf(userIds))
                    .param("org", org()).query().listOfRows()) {
                users.put((String) u.get("id"), u);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            m.put("amount", JsNumbers.js(Money.dec(r.get("amount"))));
            m.put("amountPaid", JsNumbers.js(Money.dec(r.get("amountPaid"))));
            if (r.containsKey("taxAmount")) {
                m.put("taxAmount", JsNumbers.js(Money.dec(r.get("taxAmount"))));
                m.put("netAmount", JsNumbers.js(Money.dec(r.get("amount")).subtract(Money.dec(r.get("taxAmount")))));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> cat = (Map<String, Object>) r.get("category");
            m.put("category", cat == null ? null : Obj.of("id", cat.get("id"), "name", cat.get("name"), "icon",
                    cat.get("icon")));
            Map<String, Object> supplier = r.get("supplierId") == null ? null : suppliers.get((String) r.get("supplierId"));
            m.put("supplier", supplier == null ? null : supplierShape(supplier));
            m.put("createdBy", staff(users, r.get("createdById")));
            m.put("approvedBy", staff(users, r.get("approvedById")));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> payments = (List<Map<String, Object>>) r.get("payments");
            Map<String, Object> latest = payments == null || payments.isEmpty() ? null : payments.getFirst();
            m.put("paymentMethod", latest == null ? null : latest.get("paymentMethod"));
            m.put("paymentReference", latest == null ? null : latest.get("reference"));
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> staff(Map<String, Map<String, Object>> users, Object uid) {
        if (uid == null) {
            return null;
        }
        Map<String, Object> u = users.get((String) uid);
        if (u == null) {
            return null;
        }
        return Obj.of("staff", Obj.of("firstName", u.get("firstName") == null ? "" : u.get("firstName"), "lastName",
                u.get("lastName") == null ? "" : u.get("lastName")));
    }
}
