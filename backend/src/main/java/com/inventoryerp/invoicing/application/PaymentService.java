package com.inventoryerp.invoicing.application;

import static com.inventoryerp.invoicing.application.DocumentBuilderService.NOW;
import static com.inventoryerp.invoicing.application.DocumentBuilderService.ts;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.CashCurrencyMovements;
import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.TreasuryGuards;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.accounting.application.TillTenderService;
import com.inventoryerp.documents.domain.Document;
import com.inventoryerp.invoicing.domain.Payment;
import com.inventoryerp.invoicing.domain.PaymentAllocation;
import com.inventoryerp.kernel.approvals.ApprovalsService;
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
import com.inventoryerp.kernel.workflow.WorkflowService;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Customer receipts (inbound) and supplier payments (outbound) (port of {@code payment.service.ts}): tender account
 * resolution, withholding, supplier-overpayment guard, store credit, allocations against documents / POS invoices,
 * the cash-session movement, and void through the payment workflow. Public API used by POS settle / refund.
 */
@Service
public class PaymentService {

    /** {@code PaymentAllocationDto}. */
    public record AllocationInput(String documentId, String invoiceId, BigDecimal amount) {}

    /** {@code CreatePaymentDto} (+ the programmatic {@code refundOfId}). */
    public record PaymentInput(String partnerId, String paymentDate, BigDecimal amount, String paymentMethod,
            String accountId, String reference, String branchId, List<AllocationInput> allocations,
            String cashSessionId, Boolean allowOverpayment, BigDecimal withholdingAmount, String refundOfId,
            String currencyCode, BigDecimal exchangeRate, String withholdingTaxId,
            String withholdingCertificateNumber, String supplierBankAccountId) {

        /** A payment without a supplier bank account (purchase readiness H7). */
        public PaymentInput(String partnerId, String paymentDate, BigDecimal amount, String paymentMethod,
                String accountId, String reference, String branchId, List<AllocationInput> allocations,
                String cashSessionId, Boolean allowOverpayment, BigDecimal withholdingAmount, String refundOfId,
                String currencyCode, BigDecimal exchangeRate, String withholdingTaxId,
                String withholdingCertificateNumber) {
            this(partnerId, paymentDate, amount, paymentMethod, accountId, reference, branchId, allocations,
                    cashSessionId, allowOverpayment, withholdingAmount, refundOfId, currencyCode, exchangeRate,
                    withholdingTaxId, withholdingCertificateNumber, null);
        }

        /** A payment without a withholding tax reference (ADR-S071). */
        public PaymentInput(String partnerId, String paymentDate, BigDecimal amount, String paymentMethod,
                String accountId, String reference, String branchId, List<AllocationInput> allocations,
                String cashSessionId, Boolean allowOverpayment, BigDecimal withholdingAmount, String refundOfId,
                String currencyCode, BigDecimal exchangeRate) {
            this(partnerId, paymentDate, amount, paymentMethod, accountId, reference, branchId, allocations,
                    cashSessionId, allowOverpayment, withholdingAmount, refundOfId, currencyCode, exchangeRate, null,
                    null);
        }

        /** A payment in the organisation's base currency (the original contract). */
        public PaymentInput(String partnerId, String paymentDate, BigDecimal amount, String paymentMethod,
                String accountId, String reference, String branchId, List<AllocationInput> allocations,
                String cashSessionId, Boolean allowOverpayment, BigDecimal withholdingAmount, String refundOfId) {
            this(partnerId, paymentDate, amount, paymentMethod, accountId, reference, branchId, allocations,
                    cashSessionId, allowOverpayment, withholdingAmount, refundOfId, null, null);
        }
    }

    /** Foreign-currency settlement of a payment (PC-0, ADR-S054): rate used and per-document carrying rates. */
    /**
     * {@code counterCurrency} is the currency the relieved open items were posted in (the documents' own
     * {@code currencyId}), so the AR / AP line carries it and FX revaluation sees the item settled (review 2026-11-15,
     * G-1).
     */
    private record FxSettlement(CurrencyService.Resolution rate, Map<String, BigDecimal> carrying,
            BigDecimal counterBase, BigDecimal cashBase, BigDecimal fx, String counterCurrency, BigDecimal amount) {}

    /** Payment method of a customer-deposit application (only through {@link #createDepositApplication}). */
    public static final String DEPOSIT_METHOD = "customer_deposit";
    private static final ThreadLocal<Boolean> DEPOSIT_APPLICATION = new ThreadLocal<>();

    private final JdbcClient jdbc;
    private final EventBus events;
    private final SequenceService sequence;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final CashSessionService cashSessions;
    private final WorkflowService workflow;
    private final AuditService audit;
    private final ApprovalsService approvals;
    private final TransactionTemplate newTx;
    private final CurrencyService currency;
    private final DocumentFxRates fxRates;

    public PaymentService(JdbcClient jdbc, EventBus events, SequenceService sequence, PostingService posting,
            AccountDeterminationService determination, CashSessionService cashSessions, WorkflowService workflow,
            AuditService audit, ApprovalsService approvals, PlatformTransactionManager txm, CurrencyService currency,
            DocumentFxRates fxRates) {
        this.currency = currency;
        this.fxRates = fxRates;
        this.jdbc = jdbc;
        this.events = events;
        this.sequence = sequence;
        this.posting = posting;
        this.determination = determination;
        this.cashSessions = cashSessions;
        this.workflow = workflow;
        this.audit = audit;
        this.approvals = approvals;
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Supplier payment controls (guards, status, bank account, approval; purchase readiness H5–H7). */
    private SupplierPaymentControls controls;

    @org.springframework.beans.factory.annotation.Autowired
    void setControls(SupplierPaymentControls controls) {
        this.controls = controls;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    private WithholdingCertificateService withholdingCertificates;
    private com.inventoryerp.accounting.application.AccountResolverService accountResolver;

    /** ADR-S071 collaborators (setter-injected so existing constructions stay valid). */
    @org.springframework.beans.factory.annotation.Autowired
    void setWithholding(WithholdingCertificateService withholdingCertificates,
            com.inventoryerp.accounting.application.AccountResolverService accountResolver) {
        this.withholdingCertificates = withholdingCertificates;
        this.accountResolver = accountResolver;
    }

    /** The {@code withholding_receivable} account (created on first use, ADR-S071). */
    private String withholdingReceivableAccount() {
        return accountResolver.ensureByCode(WithholdingCertificateService.RECEIVABLE_CODE, "Withholding Tax Receivable",
                "current_asset", WithholdingCertificateService.RECEIVABLE_KEY);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static BigDecimal r6(BigDecimal v) {
        return v.setScale(6, RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------ queries

    /** Payments of one direction, newest first. */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(int pageIn, int pageSizeIn, String search, String direction,
            String partnerId, String dateFrom, String dateTo) {
        int page = Math.max(1, pageIn == 0 ? 1 : pageIn);
        int pageSize = Math.min(200, Math.max(1, pageSizeIn == 0 ? 25 : pageSizeIn));
        List<Object> params = new ArrayList<>(List.of(org()));
        StringBuilder where = new StringBuilder(" \"organizationId\" = ?");
        if (direction != null) {
            where.append(" AND direction::text = ?");
            params.add(direction);
        }
        if (partnerId != null && !partnerId.isEmpty()) {
            where.append(" AND \"partnerId\" = ?");
            params.add(partnerId);
        }
        if (search != null && !search.isEmpty()) {
            String like = "%" + BaseCrudService.escapeLike(search) + "%";
            where.append(" AND (\"paymentNumber\" ILIKE ? OR reference ILIKE ?)");
            params.add(like);
            params.add(like);
        }
        if (dateFrom != null && !dateFrom.isEmpty()) {
            where.append(" AND company_day(\"paymentDate\") >= ?");
            params.add(BusinessZone.date(dateFrom));
        }
        if (dateTo != null && !dateTo.isEmpty()) {
            where.append(" AND company_day(\"paymentDate\") <= ?");
            params.add(BusinessZone.date(dateTo));
        }
        List<Map<String, Object>> rows = SqlRows.list(Payment.class, jdbc.sql("SELECT * FROM \"Payment\" WHERE" + where
                + " ORDER BY \"createdAt\" DESC LIMIT " + pageSize + " OFFSET " + (page - 1) * pageSize).params(params));
        for (Map<String, Object> p : rows) {
            p.put("partner", partner(p.get("partnerId")));
            p.put("_count", Obj.of("allocations", jdbc.sql("SELECT count(*) FROM \"PaymentAllocation\" WHERE"
                    + " \"paymentId\" = ?").param(p.get("id")).query(Long.class).single()));
        }
        long total = jdbc.sql("SELECT count(*) FROM \"Payment\" WHERE" + where).params(params).query(Long.class).single();
        return PageResult.of(rows, page, pageSize, total);
    }

    private Map<String, Object> partner(Object id) {
        return id == null ? null : SqlRows.one(com.inventoryerp.core.domain.Partner.class,
                jdbc.sql("SELECT * FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?").params(id, org()));
    }

    /** One payment with partner and allocations (+ document); null when missing. */
    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        Map<String, Object> p = SqlRows.one(Payment.class, jdbc.sql("SELECT * FROM \"Payment\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(id, org()));
        if (p == null) {
            return null;
        }
        p.put("partner", partner(p.get("partnerId")));
        List<Map<String, Object>> allocs = SqlRows.list(PaymentAllocation.class, jdbc.sql("SELECT * FROM"
                + " \"PaymentAllocation\" WHERE \"paymentId\" = ?").param(id));
        for (Map<String, Object> a : allocs) {
            a.put("document", a.get("documentId") == null ? null : SqlRows.one(Document.class,
                    jdbc.sql("SELECT * FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?").params(a.get("documentId"), org())));
        }
        p.put("allocations", allocs);
        return p;
    }

    // ------------------------------------------------------------------ record

    /**
     * SF-31: money is received on or before today (organization zone); a receipt dated a year ahead was accepted and
     * numbered in that year. "Today" is the organization's accounting day ({@code Organization.timezone}, ADR-S070),
     * not the server's {@code APP_TIMEZONE}: after 21:00 UTC a Kampala receipt dated today was refused on a UTC server.
     */
    public static void notInFuture(JdbcClient jdbc, String date, String what) {
        if (date == null || date.length() < 10) {
            return;
        }
        java.time.LocalDate day = BusinessZone.date(date);
        if (day.isAfter(java.time.LocalDate.now(AccountingDay.zone(jdbc)))) {
            throw ApiException.badRequest(what + " cannot be dated in the future (" + day + ")");
        }
    }

    /** Customer receipt: Dr Cash/Bank / Cr AR. */
    @Transactional
    public Map<String, Object> createReceipt(PaymentInput dto, boolean nested, boolean allowSessionOwnerMismatch) {
        notInFuture(jdbc, dto.paymentDate(), "A receipt");
        return record(dto, "inbound", null, allowSessionOwnerMismatch, nested);
    }

    /**
     * Settle invoices from a customer deposit (ADR-S011 S6, sales-postings.md P9): an inbound receipt whose debit is the
     * deposit liability account ({@code dto.accountId}); allocations work exactly like a cash receipt. Only the
     * customer-deposit service calls this.
     */
    @Transactional
    public Map<String, Object> createDepositApplication(PaymentInput dto) {
        DEPOSIT_APPLICATION.set(true);
        try {
            return record(dto, "inbound", null, true, true);
        } finally {
            DEPOSIT_APPLICATION.remove();
        }
    }

    /**
     * Supplier payment: Dr AP / Cr Cash|Bank (+ Cr withholding), behind the supplier payment controls (purchase
     * readiness H5–H7): ADR-S074 guards, the supplier's status, the {@code supplier_payment} approval gate on the
     * functional amount (an approval is used up by the payment it authorised) and, in {@link #record}, the verified
     * supplier bank account and the overpayment cap.
     */
    @Transactional
    public Map<String, Object> createSupplierPayment(PaymentInput dto, boolean nested) {
        List<String> billIds = dto.allocations() == null ? List.of() : dto.allocations().stream()
                .map(AllocationInput::documentId).filter(d -> d != null && !d.isEmpty()).toList();
        controls.runGuards(dto.partnerId(), billIds);
        controls.assertPayable(dto.partnerId());
        String approvalId = controls.requireApproval(dto.partnerId(), functionalAmount(dto), dto.paymentMethod());
        Map<String, Object> payment = record(dto, "outbound", null, false, nested);
        controls.consume(approvalId, "Payment:" + payment.get("id"));
        return payment;
    }

    /** The payment amount in the functional currency (at the stated, else the policy rate), for the approval gate. */
    private BigDecimal functionalAmount(PaymentInput dto) {
        BigDecimal amount = Money.dec(dto.amount());
        String base = fxRates.base();
        String ccy = dto.currencyCode() == null || dto.currencyCode().isBlank() ? base
                : dto.currencyCode().trim().toUpperCase();
        if (ccy.equals(base) || amount.signum() <= 0 || dto.paymentDate() == null) {
            return amount;
        }
        return r6(amount.multiply(currency.resolveStated(ccy, base, dto.exchangeRate(),
                EntityPatch.toInstant(dto.paymentDate()), "payment_out").rate()));
    }

    /** Customer refund: outbound against the receivable (Dr AR / Cr Cash). */
    @Transactional
    public Map<String, Object> createCustomerRefund(PaymentInput dto, boolean nested, boolean allowSessionOwnerMismatch) {
        return record(dto, "outbound", "receivable", allowSessionOwnerMismatch, nested);
    }

    private static final ThreadLocal<BigDecimal> REFUND_CARRYING_RATE = new ThreadLocal<>();

    private static final ThreadLocal<TillTenderService.Side> TILL_SIDE = new ThreadLocal<>();

    /**
     * ADR-S106 (MC-2): a POS receipt whose tender, or whose change, is in a till currency. {@code dto.amount} stays what
     * the tender pays of the invoice in the functional currency, so allocations and every existing reader are
     * unchanged; {@code side} carries what was handed over and what goes back as change, each with its rate row. One
     * journal entry: the tender in at the buy rate, the receivable, each change leg out at the drawer's carrying value,
     * and the difference to the value given as realised exchange gain or loss. Runs in the caller's transaction.
     */
    @Transactional
    public Map<String, Object> createTillReceipt(PaymentInput dto, TillTenderService.Side side,
            boolean allowSessionOwnerMismatch) {
        notInFuture(jdbc, dto.paymentDate(), "A receipt");
        TILL_SIDE.set(side);
        try {
            return record(dto, "inbound", null, allowSessionOwnerMismatch, true);
        } finally {
            TILL_SIDE.remove();
        }
    }

    /**
     * ADR-S106 (MC-2, rule 8): a POS refund paid out, in part or in full, in the currency its original tender came in.
     * {@code dto.amount} is the functional value refunded; {@code side.legs} say what leaves which drawer. Runs in the
     * caller's transaction.
     */
    @Transactional
    public Map<String, Object> createTillRefund(PaymentInput dto, TillTenderService.Side side,
            boolean allowSessionOwnerMismatch) {
        TILL_SIDE.set(side);
        try {
            return record(dto, "outbound", "receivable", allowSessionOwnerMismatch, true);
        } finally {
            TILL_SIDE.remove();
        }
    }

    /** A change or refund leg as it was posted: the leg and the carrying value the ledger relieved for it. */
    private record TillPosted(TillTenderService.Leg leg, BigDecimal carrying) {}

    /**
     * FX-3: refund a foreign-currency credit in its own currency ({@code dto.currencyCode}). The receivable is relieved
     * at the credit's carrying rate; the cash at the refund rate (functional account) or at the foreign account's
     * carrying value; the difference is realised FX. Runs in the caller's transaction.
     */
    public Map<String, Object> createForeignCreditRefund(PaymentInput dto, BigDecimal carryingRate) {
        if (dto.currencyCode() == null || carryingRate == null || carryingRate.signum() <= 0) {
            throw ApiException.badRequest("A foreign credit refund needs the credit's currency and carrying rate");
        }
        REFUND_CARRYING_RATE.set(carryingRate);
        try {
            return record(dto, "outbound", "receivable", true, true);
        } finally {
            REFUND_CARRYING_RATE.remove();
        }
    }

    private Map<String, Object> record(PaymentInput dto, String direction, String counterOverride,
            boolean allowSessionOwnerMismatch, boolean nested) {
        String org = org();
        String userId = TenantContext.userId();
        Map<String, Object> partner = SqlRows.one(jdbc.sql("SELECT * FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL LIMIT 1").params(dto.partnerId(), org));
        if (partner == null) {
            throw ApiException.badRequest("Partner not found");
        }
        BigDecimal amount = r6(Money.dec(dto.amount()));
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Payment amount must be positive");
        }
        String method = dto.paymentMethod() != null ? dto.paymentMethod() : "cash";
        List<AllocationInput> allocations = dto.allocations() == null ? List.of() : dto.allocations();
        for (AllocationInput a : allocations) {
            if ((a.invoiceId() != null && !a.invoiceId().isEmpty()) == (a.documentId() != null && !a.documentId().isEmpty())) {
                throw ApiException.badRequest("Each allocation must identify exactly one invoice or document");
            }
        }
        String counterType = counterOverride != null ? counterOverride : "inbound".equals(direction) ? "receivable"
                : "payable";
        BigDecimal withholding = r6(Money.dec(dto.withholdingAmount()));
        // ADR-S071: a customer may withhold tax from our receipt (withholding receivable, certificate received).
        boolean customerWithholding = "inbound".equals(direction) && "receivable".equals(counterType)
                && dto.refundOfId() == null && !DEPOSIT_METHOD.equals(method);
        if (withholding.signum() > 0) {
            if (!customerWithholding && (!"outbound".equals(direction) || !"payable".equals(counterType))) {
                throw ApiException.badRequest("Withholding tax applies to supplier payments only");
            }
            if (customerWithholding && allocations.stream().anyMatch(a -> a.invoiceId() != null
                    && !a.invoiceId().isEmpty())) {
                throw ApiException.badRequest("Withholding tax cannot be recorded on a POS invoice collection");
            }
            if ("store_credit".equals(method) || "gift_card".equals(method)) {
                throw ApiException.badRequest("Withholding tax cannot be deducted from a store-credit payment");
            }
            if (withholding.compareTo(amount) >= 0) {
                throw ApiException.badRequest("Withholding tax must be less than the payment amount");
            }
        }
        BigDecimal netCash = amount.subtract(withholding);
        if (withholding.signum() > 0 && !customerWithholding) {
            // ADR-S071: a bill that withheld at posting is paid net; withholding again would deduct the tax twice.
            List<String> docIds = allocations.stream().map(AllocationInput::documentId)
                    .filter(x -> x != null && !x.isEmpty()).toList();
            String withheld = docIds.isEmpty() ? null : jdbc.sql("SELECT \"documentNumber\" FROM \"Document\" WHERE"
                    + " \"organizationId\" = ? AND id = ANY(?::text[]) AND \"withholdingAmount\" > 0 LIMIT 1")
                    .params(org, docIds.toArray(String[]::new)).query(String.class).optional().orElse(null);
            if (withheld != null) {
                throw ApiException.badRequest("Bill " + withheld + " already withheld tax when it was posted; pay it"
                        + " without withholding");
            }
        }
        String withholdingTaxId = withholding.signum() > 0 ? blankToNull(dto.withholdingTaxId()) : null;
        if (withholdingTaxId != null && jdbc.sql("SELECT count(*) FROM \"Tax\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND type::text = 'withholding' AND \"deletedAt\" IS NULL").params(withholdingTaxId, org)
                .query(Long.class).single() == 0) {
            throw ApiException.badRequest("withholdingTaxId must be a withholding tax of this organization");
        }
        String baseCode = fxRates.base();
        String payCurrency = dto.currencyCode() == null || dto.currencyCode().isBlank() ? baseCode
                : dto.currencyCode().trim().toUpperCase();
        boolean foreign = !payCurrency.equals(baseCode);
        // ADR-S080: a deposit application may be foreign (the deposit's currency, at the deposit's own rate)
        if (foreign && (withholding.signum() > 0 || "store_credit".equals(method) || "gift_card".equals(method)
                || (DEPOSIT_METHOD.equals(method) && !Boolean.TRUE.equals(DEPOSIT_APPLICATION.get()))
                || dto.cashSessionId() != null || dto.refundOfId() != null
                || allocations.stream().anyMatch(a -> a.invoiceId() != null && !a.invoiceId().isEmpty()))) {
            throw ApiException.badRequest("A foreign-currency payment settles documents only: no withholding, store"
                    + " credit, deposit, cash session, refund or POS invoice");
        }
        TillTenderService.Side till = TILL_SIDE.get();
        if (till != null && (foreign || withholding.signum() > 0 || !"receivable".equals(counterType)
                || !TillTenderService.FOREIGN_METHODS.contains(method)
                || ("inbound".equals(direction) && allocations.stream().anyMatch(a -> a.invoiceId() == null
                        || a.invoiceId().isEmpty()))
                || ("outbound".equals(direction) && dto.refundOfId() == null))) {
            throw ApiException.badRequest("A tender in a till currency settles a POS invoice, or refunds one");
        }
        String supplierBankAccountId = null;
        if ("outbound".equals(direction) && "payable".equals(counterType)) {
            // Purchase readiness B1: serialise payments to one supplier (the PO pay route takes the same row lock,
            // after its PO lock), so two payments cannot both pass the cap below.
            jdbc.sql("SELECT id FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ? FOR NO KEY UPDATE")
                    .params(dto.partnerId(), org).query().listOfRows();
            BigDecimal outstanding = supplierOutstanding(org, dto.partnerId(), foreign ? payCurrency : null,
                    foreign ? Money.div(functionalAmount(dto), amount) : BigDecimal.ONE);
            if (amount.compareTo(outstanding) > 0 && !Boolean.TRUE.equals(dto.allowOverpayment())) {
                throw ApiException.badRequest("Payment amount " + JsNumbers.dec(amount) + " exceeds supplier outstanding"
                        + " balance " + JsNumbers.dec(outstanding.max(Money.ZERO)) + " (open bills less payments not yet"
                        + " allocated to a bill). Overpayments require allowOverpayment=true.");
            }
            supplierBankAccountId = controls.bankAccount(dto.partnerId(), method, dto.supplierBankAccountId());
        }
        TenderAccount.Resolved resolved;
        if (DEPOSIT_METHOD.equals(method)) {
            // Deposit application (ADR-S011 S6): the "tender" is the customer-deposit liability — Dr deposits / Cr AR.
            if (!Boolean.TRUE.equals(DEPOSIT_APPLICATION.get()) || dto.accountId() == null) {
                throw ApiException.badRequest("Unsupported payment method");
            }
            // Control-account policy (V518): the deposit liability side is never an AR / AP control account.
            com.inventoryerp.accounting.application.ControlAccountGuards.assertNotControl(jdbc, org,
                    "Deposit application account", dto.accountId());
            resolved = new TenderAccount.Resolved(dto.accountId(), "GEN", null);
        } else if (till != null && till.tender() != null) {
            // ADR-S106: the drawer the register keeps for the tender currency, or the named account held in it
            resolved = TenderAccount.resolveTill(jdbc, determination, org, method, dto.accountId(), dto.cashSessionId(),
                    till.tender().currency());
        } else {
            resolved = TenderAccount.resolve(jdbc, determination, org, method, dto.accountId(), dto.cashSessionId(),
                    foreign ? payCurrency : null);
        }
        String cashAccount = resolved.accountId();
        if ("outbound".equals(direction) && "payable".equals(counterType) && resolved.cashSessionId() == null
                && !DEPOSIT_METHOD.equals(method)) {
            // Purchase readiness (M): a register's drawer is paid out only from that register's shift.
            TreasuryGuards.assertNotDrawerAccount(jdbc, org, cashAccount, "A supplier payment");
        }
        String sessionOwner = resolved.cashSessionId() == null ? null : jdbc.sql("SELECT \"userId\" FROM \"CashSession\""
                + " WHERE id = ?").param(resolved.cashSessionId()).query(String.class).optional().orElse(null);
        if (resolved.cashSessionId() != null && !java.util.Objects.equals(sessionOwner, userId)
                && !allowSessionOwnerMismatch) {
            throw ApiException.badRequest("Cash session belongs to a different cashier");
        }
        if ("cash".equals(method) && "outbound".equals(direction) && resolved.cashSessionId() != null
                && (till == null ? netCash : till.baseLegTotal())
                        .compareTo(cashSessions.expectedCash(resolved.cashSessionId())) > 0) {
            throw ApiException.badRequest("The drawer does not contain enough cash for this payment");
        }
        String counterAccount = "receivable".equals(counterType)
                ? determination.receivableAccount((String) partner.get("receivableAccountId"))
                : determination.payableAccount((String) partner.get("payableAccountId"));
        TreeSet<String> invoiceIds = new TreeSet<>();
        allocations.forEach(a -> {
            if (a.invoiceId() != null && !a.invoiceId().isEmpty()) {
                invoiceIds.add(a.invoiceId());
            }
        });
        Set<String> invoiceAccounts = new HashSet<>();
        for (String id : invoiceIds) {
            jdbc.sql("SELECT id FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org)
                    .query().listOfRows();
            String receivable = jdbc.sql("SELECT \"receivableAccountId\" FROM \"Invoice\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(id, org).query(String.class).optional().orElse(null);
            if (receivable == null) {
                throw ApiException.badRequest("Reconcile the original invoice receivable account before collecting this"
                        + " payment");
            }
            invoiceAccounts.add(receivable);
        }
        boolean anyDocument = allocations.stream().anyMatch(a -> a.documentId() != null && !a.documentId().isEmpty());
        if (invoiceAccounts.size() > 1 || (!invoiceAccounts.isEmpty() && anyDocument)) {
            throw ApiException.badRequest("Collect invoices with different receivable accounts separately");
        }
        if (!invoiceAccounts.isEmpty()) {
            counterAccount = invoiceAccounts.iterator().next();
        }
        if (dto.refundOfId() != null) {
            counterAccount = refundCounterAccount(dto, direction, counterType, method, amount, cashAccount, org);
        }
        FxSettlement fxs = foreign ? fxSettlement(dto, direction, payCurrency, baseCode, amount, allocations, org)
                : null;
        // R-8 (ADR-S076): through a foreign account held in the payment currency the cash line carries that currency;
        // money paid out is relieved at the account's carrying value and the cash-side difference joins the FX.
        ForeignCash.Denomination held = fxs == null ? null : ForeignCash.of(jdbc, org, cashAccount);
        boolean foreignCash = held != null;
        if (foreignCash && "outbound".equals(direction)) {
            TreasuryGuards.lockAccounts(jdbc, org, List.of(cashAccount));
            ForeignCash.Balance cashBalance = ForeignCash.balance(jdbc, org, cashAccount, payCurrency);
            // FX-1: like treasury and deposit refunds, a foreign payment cannot overdraw the account it is paid from.
            ForeignCash.assertFunds(cashBalance, r6(amount), held.name(), payCurrency);
            BigDecimal relieved = ForeignCash.relieve(cashBalance, r6(amount), fxs.rate().rate());
            fxs = new FxSettlement(fxs.rate(), fxs.carrying(), fxs.counterBase(), relieved,
                    fxs.counterBase().subtract(relieved), fxs.counterCurrency(), fxs.amount());
        }
        // ADR-S106: the currency side is worked out before the row is written: a payment is evidence, and its tender
        // and exchange difference cannot be added afterwards (guard_payment)
        List<TillPosted> tillPosted = new ArrayList<>();
        List<Line> tillJournal = till == null ? null : tillLines(till, direction, cashAccount, counterAccount, amount,
                dto.partnerId(), org, tillPosted);
        BigDecimal tillFx = Money.ZERO;
        for (TillPosted p : tillPosted) {
            tillFx = tillFx.add(p.leg().value().subtract(p.carrying()));
        }
        TillTenderService.Tender tendered = till == null ? null : till.tender();
        String journalCode = resolved.journalCode();
        int year = BusinessZone.day(EntityPatch.toInstant(dto.paymentDate())).getYear();
        String paymentNumber = "inbound".equals(direction) ? sequence.next("payment:" + year, "PAY-" + year + "-", 6)
                : sequence.next("supplier-payment:" + year, "PV-" + year + "-", 6);
        String paymentId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Payment\" (id, \"organizationId\", \"paymentNumber\", direction, \"partnerId\","
                        + " \"paymentDate\", \"paymentMethod\", \"accountId\", \"cashSessionId\", \"refundOfId\", amount,"
                        + " \"withholdingAmount\", \"allocatedAmount\", \"unallocatedAmount\", reference, status, \"branchId\","
                        + " \"currencyId\", \"exchangeRate\", \"rateSource\", \"fxAmount\", \"supplierBankAccountId\","
                        + " \"tenderCurrencyId\", \"tenderAmount\", \"tenderRate\", \"tenderRateId\","
                        + " \"tenderRateReview\", \"createdAt\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?::\"PaymentDirection\", ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 'posted', ?, ?, ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?, " + NOW + ", " + NOW + ")")
                .params(paymentId, org, paymentNumber, direction, dto.partnerId(), ts(dto.paymentDate()), method,
                        cashAccount, dto.cashSessionId(), dto.refundOfId(), amount, withholding, amount, dto.reference(),
                        dto.branchId(), fxs == null ? null : payCurrency, fxs == null ? BigDecimal.ONE : fxs.rate().rate(),
                        fxs == null ? null : fxs.rate().source(), till != null ? tillFx : fxs == null ? Money.ZERO
                                : fxs.fx(),
                        supplierBankAccountId, tendered == null ? null : tendered.currency(),
                        tendered == null ? null : tendered.amount(), tendered == null ? null : tendered.rate(),
                        tendered == null ? null : tendered.rateId(),
                        tendered != null && tendered.review() ? Boolean.TRUE : null)
                .update();
        if ("store_credit".equals(method)) {
            storeCredit(dto, direction, amount, paymentId, org, userId);
        }
        List<Line> lines = new ArrayList<>();
        if (till != null) {
            lines.addAll(tillJournal);
        } else if (fxs != null) {
            lines.addAll(fxLines(fxs, direction, counterAccount, cashAccount, dto.partnerId(), payCurrency, foreignCash,
                    DEPOSIT_METHOD.equals(method)));
        } else if ("inbound".equals(direction) && withholding.signum() > 0) {
            // ADR-S071: Dr cash (net) + Dr withholding receivable / Cr AR (gross).
            lines.add(new Line(cashAccount, JsNumbers.dec(netCash), null, null, null, null, null, null));
            lines.add(new Line(withholdingReceivableAccount(), JsNumbers.dec(withholding), null, dto.partnerId(),
                    "Withholding tax suffered", null, null, null));
            lines.add(new Line(counterAccount, null, JsNumbers.dec(amount), dto.partnerId(), null, null, null, null));
        } else if ("inbound".equals(direction)) {
            // a deposit application debits the customer's deposit liability: keep the partner on that line
            lines.add(new Line(cashAccount, JsNumbers.dec(amount), null, DEPOSIT_METHOD.equals(method) ? dto.partnerId()
                    : null, null, null, null, null));
            lines.add(new Line(counterAccount, null, JsNumbers.dec(amount), dto.partnerId(), null, null, null, null));
        } else {
            lines.add(new Line(counterAccount, JsNumbers.dec(amount), null, dto.partnerId(), null, null, null, null));
            lines.add(new Line(cashAccount, null, JsNumbers.dec(netCash), null, null, null, null, null));
            if (withholding.signum() > 0) {
                lines.add(new Line(determination.mapped("withholding_payable"), null, JsNumbers.dec(withholding),
                        dto.partnerId(), "Withholding tax deducted", null, null, null));
            }
        }
        String verb = "inbound".equals(direction) ? "Receipt" : "Payment";
        // FX-2 B: a foreign payment snapshots the rate it settled at (type, context, policy rate, override reason).
        Map<String, Object> entry = posting.post(PostingRequest.of(journalCode, EntityPatch.toInstant(dto.paymentDate()),
                verb + " " + paymentNumber + " · " + partner.get("name"), "payment", paymentId, "payment:" + paymentId,
                lines), till != null ? tillRates(till, baseCode, EntityPatch.toInstant(dto.paymentDate()))
                        : fxs == null ? null : List.of(fxs.rate()));
        jdbc.sql("UPDATE \"Payment\" SET \"journalEntryId\" = ?, \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(entry.get("id"), paymentId).update();
        if (till != null) {
            recordTillSide(till, tillPosted, direction, method, paymentId, (String) entry.get("id"), dto, allocations,
                    org, cashAccount);
        }
        if (withholding.signum() > 0 && withholdingCertificates != null) {
            Instant payDate = EntityPatch.toInstant(dto.paymentDate());
            BigDecimal rate = withholdingTaxId == null ? null : jdbc.sql("SELECT rate FROM \"Tax\" WHERE id = ?")
                    .param(withholdingTaxId).query(BigDecimal.class).single();
            BigDecimal base = rate == null || rate.signum() == 0 ? amount
                    : withholding.multiply(BigDecimal.valueOf(100)).divide(rate, 6, RoundingMode.HALF_UP);
            withholdingCertificates.issue(new WithholdingCertificateService.NewCertificate(customerWithholding
                    ? "received" : "issued", dto.partnerId(), null, paymentId, withholdingTaxId, payDate, base, rate,
                    withholding, null, (String) entry.get("id"), blankToNull(dto.withholdingCertificateNumber()),
                    (customerWithholding ? "Receipt " : "Payment ") + paymentNumber),
                    BusinessZone.day(payDate).getYear());
        }

        BigDecimal allocated = Money.ZERO;
        for (AllocationInput alloc : allocations) {
            BigDecimal allocAmount = r6(Money.dec(alloc.amount()));
            if (allocAmount.signum() <= 0) {
                continue;
            }
            if (alloc.invoiceId() != null && !alloc.invoiceId().isEmpty()) {
                jdbc.sql("SELECT id FROM \"Invoice\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(alloc.invoiceId(), org).query().listOfRows();
                Map<String, Object> inv = SqlRows.one(jdbc.sql("SELECT * FROM \"Invoice\" WHERE id = ? AND"
                        + " \"organizationId\" = ?").params(alloc.invoiceId(), org));
                if (inv == null) {
                    throw ApiException.badRequest("Invoice " + alloc.invoiceId() + " not found");
                }
                if (!"inbound".equals(direction) || !dto.partnerId().equals(inv.get("partnerId"))
                        || List.of("refunded", "cancelled").contains(String.valueOf(inv.get("status")))) {
                    throw ApiException.badRequest("Invalid invoice allocation");
                }
                if (allocAmount.compareTo(Money.dec(inv.get("amountResidual"))) > 0) {
                    throw ApiException.badRequest("Allocation exceeds invoice balance");
                }
                jdbc.sql("INSERT INTO \"PaymentAllocation\" (id, \"organizationId\", \"paymentId\", \"invoiceId\", amount,"
                                + " \"createdAt\") VALUES (?, ?, ?, ?, ?, " + NOW + ")")
                        .params(UUID.randomUUID().toString(), org, paymentId, inv.get("id"), allocAmount).update();
                apply("Invoice", "InvoiceStatus", inv, allocAmount);
                CreditBillStatus.follow(jdbc, org, inv.get("id"));
                allocated = allocated.add(allocAmount);
                allocatedEvent(org, paymentId, (String) inv.get("id"), allocAmount);
                continue;
            }
            // Sales readiness R2b (INV-1): lock the document so concurrent receipts cannot both relieve the same residual.
            Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT * FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?"
                    + " FOR UPDATE").params(alloc.documentId(), org));
            if (doc == null) {
                throw ApiException.badRequest("Document " + alloc.documentId() + " not found");
            }
            assertSettleable(doc, direction, counterOverride, dto.partnerId());
            assertNotOnHold(doc, org);
            if (!payCurrency.equals(fxRates.currencyOf(doc))) {
                throw ApiException.badRequest("Document " + doc.get("documentNumber") + " is in "
                        + fxRates.currencyOf(doc) + "; settle it with a " + fxRates.currencyOf(doc) + " payment");
            }
            BigDecimal carryingRate = fxs == null ? null : fxs.carrying().get((String) doc.get("id"));
            BigDecimal allocFx = carryingRate == null ? Money.ZERO : fxAmount(direction, allocAmount, carryingRate,
                    fxs.rate().rate());
            jdbc.sql("INSERT INTO \"PaymentAllocation\" (id, \"organizationId\", \"paymentId\", \"documentId\", amount,"
                            + " \"carryingRate\", \"settlementRate\", \"fxAmount\", \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?,"
                            + " ?, " + NOW + ")")
                    .params(UUID.randomUUID().toString(), org, paymentId, doc.get("id"), allocAmount, carryingRate,
                            fxs == null ? null : fxs.rate().rate(), allocFx).update();
            BigDecimal newResidual = Money.dec(doc.get("amountResidual")).subtract(allocAmount);
            if (newResidual.signum() < 0) {
                throw ApiException.badRequest("Allocation to document " + doc.get("documentNumber") + " exceeds its"
                        + " residual of " + JsNumbers.dec(Money.dec(doc.get("amountResidual")))
                        + ". Overpayments require an advance payment record.");
            }
            apply("Document", "DocumentStatus", doc, allocAmount);
            allocated = allocated.add(allocAmount);
            allocatedEvent(org, paymentId, (String) doc.get("id"), allocAmount);
            if ("inbound".equals(direction) && newResidual.signum() <= 0) {
                Map<String, Object> paid = new HashMap<>();
                paid.put("organizationId", org);
                paid.put("documentId", doc.get("id"));
                paid.put("documentNumber", doc.get("documentNumber"));
                events.publishOnCommit("invoice.paid", paid);
            }
        }
        if (allocated.compareTo(amount) > 0) {
            throw ApiException.badRequest("Allocated amount exceeds the payment amount");
        }
        jdbc.sql("UPDATE \"Payment\" SET \"allocatedAmount\" = ?, \"unallocatedAmount\" = ?, \"updatedAt\" = " + NOW
                + " WHERE id = ?").params(allocated, amount.subtract(allocated), paymentId).update();
        if ("cash".equals(method) && dto.cashSessionId() != null) {
            Map<String, Object> session = SqlRows.one(jdbc.sql("SELECT status::text AS status, \"userId\" FROM"
                    + " \"CashSession\" WHERE id = ? AND \"organizationId\" = ?").params(dto.cashSessionId(), org));
            if (session == null) {
                throw ApiException.badRequest("Cash session not found");
            }
            if (!"open".equals(session.get("status"))) {
                throw ApiException.badRequest("Cash session is not open");
            }
            if (!java.util.Objects.equals(session.get("userId"), userId) && !allowSessionOwnerMismatch) {
                throw ApiException.badRequest("Cash session belongs to a different cashier");
            }
            if (till == null) {
                cashSessions.recordSaleOrRefund(dto.cashSessionId(), paymentId, "inbound".equals(direction) ? "sale"
                        : dto.refundOfId() != null ? "refund" : "supplier_payment", netCash);
            } else {
                // ADR-S106 rule 9: the functional drawer moves by what it really took in or gave out. A tender in the
                // functional currency took in the amount paid plus the value of the change given in other currencies;
                // a tender in another currency took nothing in, so its functional change is a movement of its own.
                BigDecimal baseOut = till.baseLegTotal();
                if ("inbound".equals(direction) && till.tender() == null) {
                    cashSessions.recordSaleOrRefund(dto.cashSessionId(), paymentId, "sale", till.ownCashIn(amount));
                } else if (baseOut.signum() > 0) {
                    cashSessions.recordSaleOrRefund(dto.cashSessionId(), paymentId,
                            "inbound".equals(direction) ? "change" : "refund", baseOut);
                }
            }
        }
        audit.recordInTx(AuditInput.of("Payment", paymentId, "create", null, Obj.of("paymentNumber", paymentNumber,
                "direction", direction, "amount", JsNumbers.dec(amount), "partnerId", dto.partnerId())));
        Map<String, Object> received = new HashMap<>();
        received.put("organizationId", org);
        received.put("paymentId", paymentId);
        received.put("amount", JsNumbers.dec(amount));
        events.publishOnCommit("payment.received", received);
        Map<String, Object> result = findOne(paymentId);
        if (!nested) {
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("id", paymentId);
            outcome.put("paymentNumber", paymentNumber);
            BusinessOutcome.record(jdbc, outcome, true);
        }
        return result;
    }

    /**
     * ADR-S106 rule 7: the journal lines of a till payment with a currency side. Money in another currency comes in at
     * the buy rate; each leg in another currency leaves at the drawer's carrying value, counted after this payment's own
     * inflow, and the difference to the value given is realised exchange gain or loss. A leg in the functional currency
     * is netted on the functional cash line when that is where the money came in, and is its own credit otherwise. What
     * that leg was rounded by has a line of its own, so that the cash line is what the drawer took in or gave out.
     */
    private List<Line> tillLines(TillTenderService.Side till, String direction, String cashAccount,
            String counterAccount, BigDecimal amount, String partnerId, String org, List<TillPosted> posted) {
        List<Line> lines = new ArrayList<>();
        TillTenderService.Tender tender = till.tender();
        boolean inbound = "inbound".equals(direction);
        if (inbound) {
            lines.add(tender != null
                    ? Line.debit(cashAccount, JsNumbers.dec(tender.value()), null).inCurrency(tender.currency(),
                            JsNumbers.dec(tender.amount()))
                    : Line.debit(cashAccount, JsNumbers.dec(till.ownCashIn(amount)), null));
            lines.add(new Line(counterAccount, null, JsNumbers.dec(amount), partnerId, null, null, null, null));
        } else {
            lines.add(new Line(counterAccount, JsNumbers.dec(amount), null, partnerId, null, null, null, null));
        }
        BigDecimal fx = Money.ZERO;
        for (TillTenderService.Leg leg : till.legs()) {
            String label = ("refund".equals(leg.kind()) ? "Refund " : "Change ") + leg.currency() + " "
                    + JsNumbers.dec(leg.amount());
            if (!leg.foreign()) {
                if (!(inbound && tender == null)) {
                    lines.add(Line.credit(leg.accountId(), JsNumbers.dec(leg.amount()), label));
                }
                posted.add(new TillPosted(leg, leg.amount()));
                continue;
            }
            ForeignCash.Balance held = ForeignCash.balance(jdbc, org, leg.accountId(), leg.currency());
            if (inbound && tender != null && leg.accountId().equals(cashAccount)) {
                held = new ForeignCash.Balance(held.foreign().add(tender.amount()), held.base().add(tender.value()));
            }
            if (!com.inventoryerp.kernel.common.KeptPayment.moneyMoved()) {
                ForeignCash.assertFunds(held, leg.amount(), "The " + leg.currency() + " drawer", leg.currency());
            }
            BigDecimal relieved = ForeignCash.relieve(held, leg.amount(), leg.rate());
            lines.add(Line.credit(leg.accountId(), JsNumbers.dec(relieved), label + " @ " + JsNumbers.dec(leg.rate()))
                    .inCurrency(leg.currency(), JsNumbers.dec(leg.amount())));
            fx = fx.add(leg.value().subtract(relieved));
            posted.add(new TillPosted(leg, relieved));
        }
        if (fx.signum() > 0) {
            lines.add(Line.credit(determination.mapped("fx_gain"), JsNumbers.dec(fx), "Realised FX · till"));
        } else if (fx.signum() < 0) {
            lines.add(Line.debit(determination.mapped("fx_loss"), JsNumbers.dec(fx.negate()), "Realised FX · till"));
        }
        if (till.rounding().signum() > 0) {
            lines.add(Line.debit(till.roundingAccountId(), JsNumbers.dec(till.rounding()),
                    TillTenderService.ROUNDING_LINE));
        } else if (till.rounding().signum() < 0) {
            lines.add(Line.credit(till.roundingAccountId(), JsNumbers.dec(till.rounding().negate()),
                    TillTenderService.ROUNDING_LINE));
        }
        return lines;
    }

    /** The rates a till payment used, for the entry's snapshot (context {@code pos}; one row per currency pair). */
    private static List<CurrencyService.Resolution> tillRates(TillTenderService.Side till, String baseCode,
            Instant at) {
        List<CurrencyService.Resolution> rates = new ArrayList<>();
        if (till.tender() != null) {
            rates.add(new CurrencyService.Resolution(till.tender().currency(), baseCode, till.tender().rate(), "table",
                    at, "till_buy", "pos", null, null));
        }
        for (TillTenderService.Leg leg : till.legs()) {
            if (leg.foreign()) {
                rates.add(new CurrencyService.Resolution(leg.currency(), baseCode, leg.rate(), "table", at,
                        leg.rateType(), "pos", null, null));
            }
        }
        return rates;
    }

    /**
     * The records of a till payment's currency side: the tender on the payment, a {@code PosCashOutLine} per leg, the
     * movements of the drawers of other currencies, and what went back in the original's currency on a refund.
     */
    private void recordTillSide(TillTenderService.Side till, List<TillPosted> posted, String direction, String method,
            String paymentId, String entryId, PaymentInput dto, List<AllocationInput> allocations, String org,
            String cashAccount) {
        TillTenderService.Tender tender = till.tender();
        boolean drawer = "cash".equals(method) && dto.cashSessionId() != null;
        String invoiceId = allocations.stream().map(AllocationInput::invoiceId).filter(i -> i != null && !i.isEmpty())
                .findFirst().orElse(null);
        if (invoiceId == null && dto.refundOfId() != null) {
            invoiceId = jdbc.sql("SELECT \"invoiceId\" FROM \"PaymentAllocation\" WHERE \"paymentId\" = ? AND"
                            + " \"invoiceId\" IS NOT NULL LIMIT 1").param(dto.refundOfId()).query(String.class).optional()
                    .orElse(null);
        }
        if (drawer && tender != null && "inbound".equals(direction)) {
            CashCurrencyMovements.record(jdbc, new CashCurrencyMovements.Movement(dto.cashSessionId(), tender.currency(),
                    cashAccount, "sale", tender.amount(), tender.value(), paymentId, entryId, null, null));
        }
        for (TillPosted p : posted) {
            TillTenderService.Leg leg = p.leg();
            jdbc.sql("INSERT INTO \"PosCashOutLine\" (id, \"organizationId\", \"paymentId\", \"invoiceId\","
                            + " \"cashSessionId\", kind, \"accountId\", \"currencyCode\", amount, rate, \"rateId\","
                            + " \"baseAmount\", \"carryingAmount\", \"refundPolicy\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                            + " ?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), org, paymentId, invoiceId, dto.cashSessionId(), leg.kind(),
                            leg.accountId(), leg.currency(), leg.amount(), leg.rate(), leg.rateId(), leg.value(),
                            p.carrying(), leg.refundPolicy())
                    .update();
            if (drawer && leg.foreign()) {
                CashCurrencyMovements.record(jdbc, new CashCurrencyMovements.Movement(dto.cashSessionId(),
                        leg.currency(), leg.accountId(), leg.kind(), leg.amount(), p.carrying(), paymentId, entryId,
                        null, null));
            }
        }
        if ("outbound".equals(direction) && tender != null) {
            jdbc.sql("UPDATE \"Payment\" SET \"tenderRefundedAmount\" = coalesce(\"tenderRefundedAmount\", 0) + ?,"
                            + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?")
                    .params(tender.amount(), dto.refundOfId(), org).update();
        }
    }

    /**
     * Base amounts of a foreign-currency payment (owner decision D-PC2): each allocated document is relieved at its
     * carrying rate, the unallocated remainder (an advance) and the cash at the payment rate; the difference is
     * realised FX (positive = gain).
     */
    private FxSettlement fxSettlement(PaymentInput dto, String direction, String payCurrency, String baseCode,
            BigDecimal amount, List<AllocationInput> allocations, String org) {
        CurrencyService.Resolution rate = currency.resolveStated(payCurrency, baseCode, dto.exchangeRate(),
                EntityPatch.toInstant(dto.paymentDate()), "inbound".equals(direction) ? "payment_in" : "payment_out");
        Map<String, BigDecimal> carrying = new HashMap<>();
        BigDecimal relieved = Money.ZERO;
        BigDecimal allocatedSum = Money.ZERO;
        String counterCurrency = null;
        for (AllocationInput a : allocations) {
            BigDecimal alloc = r6(Money.dec(a.amount()));
            if (alloc.signum() <= 0) {
                continue;
            }
            jdbc.sql("SELECT id FROM \"Document\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(a.documentId(), org).query().listOfRows();
            Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT * FROM \"Document\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(a.documentId(), org));
            if (doc == null) {
                throw ApiException.badRequest("Document " + a.documentId() + " not found");
            }
            if (!payCurrency.equals(fxRates.currencyOf(doc))) {
                throw ApiException.badRequest("Document " + doc.get("documentNumber") + " is in "
                        + fxRates.currencyOf(doc) + "; settle it with a " + fxRates.currencyOf(doc) + " payment");
            }
            BigDecimal docRate = fxRates.documentRate(doc);
            if (counterCurrency == null && doc.get("currencyId") != null) {
                counterCurrency = doc.get("currencyId").toString();
            }
            carrying.put((String) doc.get("id"), docRate);
            relieved = relieved.add(alloc.multiply(docRate));
            allocatedSum = allocatedSum.add(alloc);
        }
        // FX-3: a foreign credit refund relieves the receivable at the credit's carrying rate, not the refund rate
        BigDecimal unallocatedRate = REFUND_CARRYING_RATE.get() != null ? REFUND_CARRYING_RATE.get() : rate.rate();
        BigDecimal advance = amount.subtract(allocatedSum).max(Money.ZERO).multiply(unallocatedRate);
        BigDecimal counterBase = r6(relieved.add(advance));
        BigDecimal cashBase = r6(amount.multiply(rate.rate()));
        BigDecimal fx = "inbound".equals(direction) ? cashBase.subtract(counterBase) : counterBase.subtract(cashBase);
        return new FxSettlement(rate, carrying, counterBase, cashBase, fx,
                counterCurrency != null ? counterCurrency : payCurrency, r6(amount));
    }

    /**
     * FX-2 F: allocate the unallocated remainder of a posted payment (an advance) to open documents of the same partner
     * and currency. The advance was booked at the payment rate and each document sits at its carrying rate: the
     * difference is realised FX, posted as a base-only adjustment of the partner's AR / AP against FX gain / loss
     * (source {@code payment_allocation}, reversed when the payment is voided). A functional-currency advance posts
     * nothing: the AR / AP line already carries the partner.
     */
    @Transactional
    public Map<String, Object> allocateAdvance(String paymentId, List<AllocationInput> allocations) {
        String org = org();
        jdbc.sql("SELECT id FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(paymentId, org)
                .query().listOfRows();
        Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT * FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ?")
                .params(paymentId, org));
        if (p == null) {
            throw ApiException.notFound("Payment not found");
        }
        if (!"posted".equals(String.valueOf(p.get("status"))) || DEPOSIT_METHOD.equals(p.get("paymentMethod"))
                || p.get("refundOfId") != null) {
            throw ApiException.badRequest("Only a posted receipt or supplier payment can be allocated");
        }
        if (allocations == null || allocations.isEmpty()) {
            throw ApiException.badRequest("allocations should not be empty");
        }
        String direction = String.valueOf(p.get("direction"));
        // a customer refund (outbound on the receivable) or supplier refund is not an advance
        if (jdbc.sql("SELECT count(*) FROM \"JournalLine\" l JOIN \"Account\" a ON a.id = l.\"accountId\" JOIN"
                + " \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE l.\"journalEntryId\" = ? AND l.\"partnerId\" = ?"
                + " AND c.key = ?").params(p.get("journalEntryId"), p.get("partnerId"), "inbound".equals(direction)
                        ? "receivable" : "payable").query(Long.class).single() == 0) {
            throw ApiException.badRequest("Only a posted receipt or supplier payment can be allocated");
        }
        String base = fxRates.base();
        String payCurrency = p.get("currencyId") == null ? base : p.get("currencyId").toString().toUpperCase();
        boolean foreign = !payCurrency.equals(base);
        BigDecimal payRate = foreign ? Money.dec(p.get("exchangeRate")) : BigDecimal.ONE;
        BigDecimal open = Money.dec(p.get("unallocatedAmount"));
        BigDecimal total = Money.ZERO;
        BigDecimal fxTotal = Money.ZERO;
        String partnerId = (String) p.get("partnerId");
        String docType = "inbound".equals(direction) ? "sales_invoice" : "vendor_bill";
        for (AllocationInput a : allocations) {
            BigDecimal amt = r6(Money.dec(a.amount()));
            if (amt.signum() <= 0) {
                throw ApiException.badRequest("Allocation amount must be positive");
            }
            jdbc.sql("SELECT id FROM \"Document\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(a.documentId(), org).query().listOfRows();
            Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT * FROM \"Document\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(a.documentId(), org));
            if (doc == null || !docType.equals(String.valueOf(doc.get("documentType")))
                    || !partnerId.equals(doc.get("partnerId")) || !"posted".equals(String.valueOf(doc.get("status")))) {
                throw ApiException.badRequest("Document " + a.documentId() + " is not an open "
                        + ("inbound".equals(direction) ? "invoice" : "bill") + " of this partner");
            }
            if (!payCurrency.equals(fxRates.currencyOf(doc))) {
                throw ApiException.badRequest("Document " + doc.get("documentNumber") + " is in "
                        + fxRates.currencyOf(doc) + "; this payment is in " + payCurrency);
            }
            assertNotOnHold(doc, org);
            if (amt.compareTo(Money.dec(doc.get("amountResidual"))) > 0) {
                throw ApiException.badRequest("Allocation to document " + doc.get("documentNumber") + " exceeds its"
                        + " residual of " + JsNumbers.dec(Money.dec(doc.get("amountResidual"))));
            }
            total = total.add(amt);
            if (total.compareTo(open) > 0) {
                throw ApiException.badRequest("Allocated amount exceeds the payment's unallocated "
                        + JsNumbers.dec(open));
            }
            BigDecimal carrying = foreign ? fxRates.documentRate(doc) : null;
            BigDecimal allocFx = foreign ? fxAmount(direction, amt, carrying, payRate) : Money.ZERO;
            fxTotal = fxTotal.add(allocFx);
            jdbc.sql("INSERT INTO \"PaymentAllocation\" (id, \"organizationId\", \"paymentId\", \"documentId\", amount,"
                            + " \"carryingRate\", \"settlementRate\", \"fxAmount\", \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?,"
                            + " ?, " + NOW + ")")
                    .params(UUID.randomUUID().toString(), org, paymentId, doc.get("id"), amt, carrying,
                            foreign ? payRate : null, allocFx).update();
            apply("Document", "DocumentStatus", doc, amt);
            allocatedEvent(org, paymentId, (String) doc.get("id"), amt);
        }
        if (foreign && fxTotal.signum() != 0) {
            String counter = jdbc.sql("SELECT l.\"accountId\" FROM \"JournalLine\" l JOIN \"Account\" a ON a.id ="
                    + " l.\"accountId\" JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE l.\"journalEntryId\" = ?"
                    + " AND l.\"partnerId\" = ? AND c.key = ? ORDER BY l.\"lineNumber\" LIMIT 1")
                    .params(p.get("journalEntryId"), partnerId, "inbound".equals(direction) ? "receivable" : "payable")
                    .query(String.class).optional()
                    .orElseThrow(() -> ApiException.badRequest("The payment's receivable / payable line was not found"));
            String amount = JsNumbers.dec(fxTotal.abs());
            String label = "Realised FX · advance " + p.get("paymentNumber") + " allocated";
            // A gain is what stays on the receivable or payable as a credit: the advance exceeded the invoices' carrying
            // value, or fell short of the bills'. So a gain always debits that account, and a loss credits it.
            boolean debitCounter = fxTotal.signum() > 0;
            Line counterLine = new Line(counter, debitCounter ? amount : null, debitCounter ? null : amount, partnerId,
                    label, null, null, null).inCurrency(payCurrency, "0");
            Line fxLine = fxTotal.signum() > 0 ? Line.credit(determination.mapped("fx_gain"), amount, label)
                    : Line.debit(determination.mapped("fx_loss"), amount, label);
            posting.post(PostingRequest.of("GEN", Instant.now(), label, "payment_allocation", paymentId,
                    "payment_allocation:" + paymentId + ":" + UUID.randomUUID(), List.of(counterLine, fxLine)));
        }
        BigDecimal allocated = Money.dec(p.get("allocatedAmount")).add(total);
        jdbc.sql("UPDATE \"Payment\" SET \"allocatedAmount\" = ?, \"unallocatedAmount\" = ?, \"updatedAt\" = " + NOW
                + " WHERE id = ?").params(allocated, open.subtract(total), paymentId).update();
        audit.recordInTx(AuditInput.of("Payment", paymentId, "update", null, Obj.of("allocated", JsNumbers.dec(total),
                "fxAmount", JsNumbers.dec(fxTotal))));
        return findOne(paymentId);
    }

    /** Realised FX of one allocation in base currency (positive = gain). */
    private static BigDecimal fxAmount(String direction, BigDecimal alloc, BigDecimal carryingRate,
            BigDecimal settlementRate) {
        BigDecimal diff = alloc.multiply(settlementRate.subtract(carryingRate));
        return r6("inbound".equals(direction) ? diff : diff.negate());
    }

    /** Base-currency lines of a foreign-currency payment, realised FX on the designated FX accounts only. */
    private List<Line> fxLines(FxSettlement fxs, String direction, String counterAccount, String cashAccount,
            String partnerId, String payCurrency, boolean foreignCash, boolean depositApplication) {
        List<Line> lines = new ArrayList<>();
        String label = "Realised FX · " + payCurrency + " @ " + JsNumbers.dec(fxs.rate().rate());
        // the AR / AP line relieves the open items in their own currency (the payment amount), at their carrying base
        String foreign = JsNumbers.dec(fxs.amount());
        if ("inbound".equals(direction)) {
            // a deposit application relieves the customer's deposit liability (ADR-S080): partner and currency kept
            Line cash = new Line(cashAccount, JsNumbers.dec(fxs.cashBase()), null, depositApplication ? partnerId : null,
                    null, null, null, null);
            lines.add(foreignCash || depositApplication ? cash.inCurrency(payCurrency, foreign) : cash);
            lines.add(new Line(counterAccount, null, JsNumbers.dec(fxs.counterBase()), partnerId, null, null, null,
                    null).inCurrency(fxs.counterCurrency(), foreign));
        } else {
            lines.add(new Line(counterAccount, JsNumbers.dec(fxs.counterBase()), null, partnerId, null, null, null,
                    null).inCurrency(fxs.counterCurrency(), foreign));
            Line cash = new Line(cashAccount, null, JsNumbers.dec(fxs.cashBase()), null, null, null, null, null);
            lines.add(foreignCash ? cash.inCurrency(payCurrency, foreign) : cash);
        }
        BigDecimal fx = fxs.fx();
        if (fx.signum() > 0) {
            lines.add(Line.credit(determination.mapped("fx_gain"), JsNumbers.dec(fx), label));
        } else if (fx.signum() < 0) {
            lines.add(Line.debit(determination.mapped("fx_loss"), JsNumbers.dec(fx.negate()), label));
        }
        return lines;
    }

    private String refundCounterAccount(PaymentInput dto, String direction, String counterType, String method,
            BigDecimal amount, String cashAccount, String org) {
        if (!"outbound".equals(direction) || !"receivable".equals(counterType)) {
            throw ApiException.badRequest("Invalid customer refund direction");
        }
        jdbc.sql("SELECT id FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(dto.refundOfId(), org).query().listOfRows();
        Map<String, Object> original = SqlRows.one(jdbc.sql("SELECT * FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ?")
                .params(dto.refundOfId(), org));
        if (original == null || !"inbound".equals(String.valueOf(original.get("direction")))
                || "cancelled".equals(String.valueOf(original.get("status")))
                || !dto.partnerId().equals(original.get("partnerId")) || !method.equals(original.get("paymentMethod"))
                || amount.compareTo(Money.dec(original.get("amount")).subtract(Money.dec(original.get("refundedAmount")))) > 0) {
            throw ApiException.badRequest("Refund does not match the original payment");
        }
        if (!"cash".equals(method) && !java.util.Objects.equals(original.get("accountId"), cashAccount)) {
            throw ApiException.badRequest("Return electronic funds to the original account");
        }
        Map<String, Object> je = SqlRows.one(jdbc.sql("SELECT id, status::text AS status FROM \"JournalEntry\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(original.get("journalEntryId"), org));
        if (je == null || !"posted".equals(je.get("status"))) {
            throw ApiException.badRequest("Reconcile the reversed or missing original payment journal before refunding");
        }
        List<String> ar = jdbc.sql("SELECT \"accountId\" FROM \"JournalLine\" WHERE \"journalEntryId\" = ? AND"
                + " \"partnerId\" = ? AND credit > 0").params(je.get("id"), dto.partnerId()).query(String.class).list();
        if (ar.isEmpty() || new HashSet<>(ar).size() != 1) {
            throw ApiException.badRequest("Original payment receivable posting is ambiguous");
        }
        return ar.getFirst();
    }

    private void storeCredit(PaymentInput dto, String direction, BigDecimal amount, String paymentId, String org,
            String userId) {
        if ("outbound".equals(direction) && dto.refundOfId() == null) {
            throw ApiException.badRequest("Store credit returns must reference the original payment");
        }
        jdbc.sql("SELECT id FROM \"StoreCredit\" WHERE \"partnerId\" = ? AND \"organizationId\" = ? FOR UPDATE")
                .params(dto.partnerId(), org).query().listOfRows();
        Map<String, Object> credit = SqlRows.one(jdbc.sql("SELECT * FROM \"StoreCredit\" WHERE \"partnerId\" = ?"
                + " AND \"organizationId\" = ? LIMIT 1").params(dto.partnerId(), org));
        boolean expired = credit != null && credit.get("expiresAt") != null
                && !((Instant) credit.get("expiresAt")).isAfter(Instant.now());
        if (credit == null || ("inbound".equals(direction) && (!Boolean.TRUE.equals(credit.get("isActive")) || expired))) {
            throw ApiException.badRequest("Customer store credit is unavailable or expired");
        }
        BigDecimal delta = "inbound".equals(direction) ? amount.negate() : amount;
        BigDecimal after = Money.dec(credit.get("balance")).add(delta);
        if (after.signum() < 0) {
            throw ApiException.badRequest("Insufficient customer store credit");
        }
        if ("outbound".equals(direction) && after.signum() > 0 && !Boolean.TRUE.equals(credit.get("isActive"))) {
            // POS W8 (approved deviation): a refund into a credit spent to zero (inactive) leaves it usable again. The
            // spent credit's old expiry does not apply to refunded money (a new credit carries none); an active row's
            // expiry is unchanged.
            jdbc.sql("UPDATE \"StoreCredit\" SET balance = ?, \"isActive\" = true, \"expiresAt\" = NULL,"
                    + " \"updatedAt\" = " + NOW + " WHERE id = ?").params(after, credit.get("id")).update();
        } else {
            jdbc.sql("UPDATE \"StoreCredit\" SET balance = ?, \"updatedAt\" = " + NOW + " WHERE id = ?")
                    .params(after, credit.get("id")).update();
        }
        jdbc.sql("INSERT INTO \"StoreCreditLedger\" (id, \"organizationId\", \"storeCreditId\", delta, \"balanceAfter\","
                        + " reason, \"documentId\", \"createdBy\", \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, " + NOW + ")")
                .params(UUID.randomUUID().toString(), org, credit.get("id"), delta, after,
                        "inbound".equals(direction) ? "sale" : "refund", paymentId, userId)
                .update();
    }

    /**
     * Purchase readiness B1: what a supplier payment may settle without {@code allowOverpayment}, from the finance audit
     * A5 tie-out measure ({@link com.inventoryerp.accounting.application.ApOpenItemsSql}): open bills at their carrying
     * rate less unallocated payments at their payment rate. In the base currency ({@code currency} null): that whole
     * measure, so a foreign bill counts at what AP carries, never its foreign amount unconverted. In a foreign currency:
     * the open bills in it less the unallocated payments in it, further reduced (at {@code rate}, this payment's) by any
     * excess of the supplier's unallocated payments in other currencies over their bills in those currencies. Bills on
     * payment hold are left out.
     */
    BigDecimal supplierOutstanding(String org, String partnerId, String currency, BigDecimal rate) {
        String held = " AND NOT EXISTS (SELECT 1 FROM \"SupplierPaymentSchedule\" s WHERE s.\"organizationId\" ="
                + " b.\"organizationId\" AND s.\"documentId\" = b.id AND s.\"onHold\")";
        String bills = "SELECT b.*, d.\"organizationId\" FROM (" + com.inventoryerp.accounting.application.ApOpenItemsSql
                .OPEN_BILLS + ") b JOIN \"Document\" d ON d.id = b.id";
        // per currency (null = base): open bills and unapplied payments, in that currency and in base
        Map<String, BigDecimal[]> by = new HashMap<>();
        jdbc.sql("SELECT b.currency, COALESCE(SUM(b.residual), 0) AS amt, COALESCE(SUM(b.base), 0) AS base FROM ("
                + bills + ") b WHERE b.\"partnerId\" = ?" + held + " GROUP BY b.currency").params(org, partnerId)
                .query().listOfRows().forEach(r -> {
                    BigDecimal[] v = by.computeIfAbsent(String.valueOf(r.get("currency")), k -> zeros());
                    v[0] = v[0].add(Money.dec(r.get("amt")));
                    v[1] = v[1].add(Money.dec(r.get("base")));
                });
        jdbc.sql("SELECT u.currency, u.open, u.base FROM (" + com.inventoryerp.accounting.application.ApOpenItemsSql
                .UNAPPLIED_SUPPLIER_PAYMENTS + ") u WHERE u.\"partnerId\" = ?").params(org, partnerId)
                .query().listOfRows().forEach(r -> {
                    BigDecimal[] v = by.computeIfAbsent(String.valueOf(r.get("currency")), k -> zeros());
                    v[0] = v[0].subtract(Money.dec(r.get("open")));
                    v[1] = v[1].subtract(Money.dec(r.get("base")));
                });
        if (currency == null) {
            return by.values().stream().map(v -> v[1]).reduce(Money.ZERO, BigDecimal::add);
        }
        BigDecimal own = by.getOrDefault(currency, zeros())[0];
        BigDecimal otherBase = by.entrySet().stream().filter(e -> !e.getKey().equals(currency))
                .map(e -> e.getValue()[1]).reduce(Money.ZERO, BigDecimal::add);
        return otherBase.signum() < 0 && rate.signum() > 0 ? own.add(Money.div(otherBase, rate)) : own;
    }

    private static BigDecimal[] zeros() {
        return new BigDecimal[] {Money.ZERO, Money.ZERO};
    }

    /** Purchase readiness (M): a vendor bill on payment hold takes no allocation until the hold is released. */
    private void assertNotOnHold(Map<String, Object> doc, String org) {
        if (!"vendor_bill".equals(String.valueOf(doc.get("documentType")))) {
            return;
        }
        if (jdbc.sql("SELECT count(*) FROM \"SupplierPaymentSchedule\" WHERE \"organizationId\" = ? AND"
                + " \"documentId\" = ? AND \"onHold\"").params(org, doc.get("id")).query(Long.class).single() > 0) {
            throw ApiException.badRequest("Bill " + doc.get("documentNumber") + " is on payment hold; release the hold"
                    + " in the payment schedule before paying it");
        }
    }

    /**
     * Sales readiness R2b (INV-1): a payment settles only a posted document of its own partner and side. A receipt
     * relieves a customer invoice or debit note, a customer refund a credit note, a supplier payment a vendor bill.
     * Before this a receipt could be allocated to another customer's invoice, a vendor bill, or a draft (which then
     * showed as paid without ever posting revenue).
     */
    private static void assertSettleable(Map<String, Object> doc, String direction, String counterOverride,
            String partnerId) {
        String type = String.valueOf(doc.get("documentType"));
        boolean typeOk = "inbound".equals(direction) ? Set.of("sales_invoice", "debit_note").contains(type)
                : "receivable".equals(counterOverride) ? "credit_note".equals(type) : "vendor_bill".equals(type);
        if (!typeOk || !String.valueOf(doc.get("partnerId")).equals(partnerId)
                || !"posted".equals(String.valueOf(doc.get("status")))) {
            throw ApiException.badRequest("Document " + doc.get("documentNumber") + " is not an open "
                    + ("inbound".equals(direction) ? "invoice" : "receivable".equals(counterOverride) ? "credit note"
                            : "bill") + " of this partner");
        }
    }

    /** Settle an allocation onto an invoice / document. */
    private void apply(String table, String statusType, Map<String, Object> row, BigDecimal amount) {
        BigDecimal newPaid = Money.dec(row.get("amountPaid")).add(amount);
        BigDecimal newResidual = Money.dec(row.get("amountResidual")).subtract(amount);
        String status = newResidual.signum() <= 0 ? "paid" : String.valueOf(row.get("status"));
        jdbc.sql("UPDATE \"" + table + "\" SET \"amountPaid\" = ?, \"amountResidual\" = ?, \"paymentStatus\" ="
                        + " ?::\"PaymentStatus\", status = ?::\"" + statusType + "\", \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(newPaid, newResidual, residualStatus(Money.dec(row.get("totalAmount"))
                        .subtract(Money.dec(row.get("withholdingAmount"))), newResidual), status,
                        row.get("id"))
                .update();
    }

    private void allocatedEvent(String org, String paymentId, String documentId, BigDecimal amount) {
        Map<String, Object> p = new HashMap<>();
        p.put("organizationId", org);
        p.put("paymentId", paymentId);
        p.put("documentId", documentId);
        p.put("amount", JsNumbers.dec(amount));
        events.publishFact("payment.allocated", p); // SF-18
    }

    static String residualStatus(BigDecimal total, BigDecimal residual) {
        if (residual.signum() <= 0) {
            return residual.signum() < 0 ? "overpaid" : "paid";
        }
        return residual.compareTo(total) < 0 ? "partial" : "not_paid";
    }

    // ------------------------------------------------------------------ void

    private com.inventoryerp.accounting.application.DocumentReversalService reversals;

    @org.springframework.beans.factory.annotation.Autowired
    void setReversals(com.inventoryerp.accounting.application.DocumentReversalService reversals) {
        this.reversals = reversals;
    }

    private org.springframework.beans.factory.ObjectProvider<OpeningBalanceEntryService> openingEntries;

    /** ADR-S108: an advance to a supplier from the old books belongs to a line of an opening balance entry. */
    @org.springframework.beans.factory.annotation.Autowired
    void setOpeningEntries(org.springframework.beans.factory.ObjectProvider<OpeningBalanceEntryService> openingEntries) {
        this.openingEntries = openingEntries;
    }

    /**
     * Payment document reversal (void; hardened by the owner decision 2026-11-17): with a reason, behind the
     * {@code payment_void} approval gate and the {@code document_reversal} separation-of-duties pair; refused while the
     * payment is matched to a bank statement line (unmatch it in bank reconciliation first), for a deposit application
     * (reversed from its customer deposit) and for POS tenders (refunded through the POS invoice). Under the payment's
     * row lock the workflow mirrors its journal entry, corrects the drawer, gives every allocation back to its invoice /
     * bill (residual and status restored; the allocations kept in {@code voidedAllocations}), cancels its withholding
     * certificates and stamps voidedAt / voidedById / voidReason; a {@code DocumentReversal} row keeps the entry links.
     * A replay on a voided payment returns it unchanged.
     */
    @Transactional
    public Map<String, Object> voidPayment(String id, String reason, String correctionSessionId) {
        String voidMethod = jdbc.sql("SELECT \"paymentMethod\" FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()).query(String.class).optional().orElse(null);
        if (DEPOSIT_METHOD.equals(voidMethod)) {
            throw ApiException.badRequest("A deposit application is reversed from the customer deposit, not voided"
                    + " (POST /customer-deposits/{depositId}/applications/" + id + "/reverse)");
        }
        Map<String, Object> payment = SqlRows.one(Payment.class, jdbc.sql("SELECT * FROM \"Payment\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(id, org()));
        if (payment == null) {
            throw ApiException.notFound("Payment not found");
        }
        if ("cancelled".equals(String.valueOf(payment.get("status")))) {
            return payment;
        }
        if (reason == null || reason.trim().isEmpty()) {
            throw ApiException.badRequest("A reason is required to void a payment");
        }
        long invoiceAllocs = jdbc.sql("SELECT count(*) FROM \"PaymentAllocation\" WHERE \"paymentId\" = ?"
                + " AND \"invoiceId\" IS NOT NULL").param(id).query(Long.class).single();
        if (payment.get("refundOfId") != null || "store_credit".equals(payment.get("paymentMethod"))
                || "gift_card".equals(payment.get("paymentMethod")) || invoiceAllocs > 0) {
            throw ApiException.badRequest("Use the linked POS invoice refund so tender, receivable and stock disposition"
                    + " remain consistent");
        }
        String number = (String) payment.get("paymentNumber");
        reversals.requireApproval("payment_void", id, "payment " + number, Money.dec(payment.get("amount")));
        reversals.assertSeparated("Payment", id, java.util.Arrays.asList((String) payment.get("createdBy")));
        boolean oldAdvance = OpeningDocument.PAYMENT_METHOD.equals(voidMethod);
        if (oldAdvance) {
            openingEntries.getObject().beforeAdvanceVoided(id);
        }
        jdbc.sql("SELECT id FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org())
                .query().listOfRows();
        // Bank-reconciled cash is not silently un-reconciled: unmatch the statement line first (POST
        // /bank-reconciliation/unmatch/{lineId}), then void.
        List<String> matched = jdbc.sql("SELECT COALESCE(\"externalRef\", description) FROM \"BankStatementLine\" WHERE"
                        + " \"organizationId\" = ? AND status <> 'unmatched' AND (\"matchedPaymentId\" = ? OR"
                        + " \"matchedJournalLineId\" IN (SELECT l.id FROM \"JournalLine\" l WHERE l.\"journalEntryId\" = ?))"
                        + " ORDER BY \"postedAt\"")
                .params(org(), id, payment.get("journalEntryId")).query(String.class).list();
        if (!matched.isEmpty()) {
            throw ApiException.badRequest("Payment " + number + " is matched to bank statement line(s) "
                    + String.join(", ", matched) + "; unmatch it in bank reconciliation before voiding it");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reason", reason.trim());
        payload.put("correctionSessionId", correctionSessionId);
        workflow.transition("payment", id, "void", payload, payment);
        if (oldAdvance) {
            openingEntries.getObject().advanceVoided(id);
        }
        reversals.record(new com.inventoryerp.accounting.application.DocumentReversalService.Recording("payment", id,
                number, (String) payment.get("partnerId"), reason.trim(), "Payment", List.of("payment"), List.of(),
                voidedAllocations(id)));
        // SF-28: the void of a credit-note refund gives the refunded credit back to the note (the reversal entry has put
        // it back on the receivable).
        Map<String, Object> refund = jdbc.sql("SELECT \"creditNoteId\", amount FROM \"CreditNoteRefund\" WHERE \"paymentId\" = ?"
                + " AND \"organizationId\" = ?").params(id, org()).query().listOfRows().stream().findFirst().orElse(null);
        String refundedNote = refund == null ? null : (String) refund.get("creditNoteId");
        if (refundedNote != null) {
            jdbc.sql("UPDATE \"Document\" SET \"amountResidual\" = \"amountResidual\" + ?, \"updatedAt\" = " + NOW
                    + " WHERE id = ? AND \"organizationId\" = ? AND \"documentType\"::text = 'credit_note'")
                    .params(Money.dec(refund.get("amount")), refundedNote, org()).update();
        }
        Map<String, Object> voided = new HashMap<>();
        voided.put("organizationId", org());
        voided.put("paymentId", id);
        voided.put("amount", JsNumbers.dec(Money.dec(payment.get("amount"))));
        // SF-06: the documents the void gave money back to, so their sales are refreshed (the allocations are gone).
        voided.put("documentIds", java.util.stream.Stream.concat(voidedAllocations(id).stream().map(a -> a.get(
                "documentId") != null ? a.get("documentId") : a.get("invoiceId")), java.util.stream.Stream.ofNullable(
                        refundedNote)).filter(java.util.Objects::nonNull).distinct().toList());
        events.publishFact("payment.voided", voided); // SF-18
        return SqlRows.one(Payment.class, jdbc.sql("SELECT * FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ?").params(id, org()));
    }

    /** The allocations the void gave back (its {@code voidedAllocations} snapshot), for the reversal record. */
    private List<Map<String, Object>> voidedAllocations(String id) {
        return jdbc.sql("SELECT a->>'id' AS \"allocationId\", a->>'documentId' AS \"documentId\", a->>'invoiceId' AS"
                        + " \"invoiceId\", a->>'amount' AS amount FROM \"Payment\" p, jsonb_array_elements(CASE WHEN"
                        + " jsonb_typeof(p.\"voidedAllocations\") = 'array' THEN p.\"voidedAllocations\" ELSE '[]'::jsonb END)"
                        + " a WHERE p.id = ?").param(id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("kind", "payment_allocation");
                    m.put("allocationId", rs.getString("allocationId"));
                    m.put("documentId", rs.getString("documentId"));
                    m.put("invoiceId", rs.getString("invoiceId"));
                    m.put("amount", rs.getString("amount"));
                    return m;
                }).list();
    }
}
