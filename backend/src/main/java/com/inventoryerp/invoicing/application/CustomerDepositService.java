package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.invoicing.application.PaymentService.AllocationInput;
import com.inventoryerp.invoicing.application.PaymentService.PaymentInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.workflow.WorkflowService;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer deposits / advances (ADR-S011 S6, sales-postings.md P2, P3, P9, P10). A deposit is a liability to the
 * customer until it is applied to an invoice or refunded:
 * <ul>
 *   <li>receipt without invoice — Dr tender / Cr Customer Deposits (P2);</li>
 *   <li>down-payment invoice posted (lines on the deposit account) — Dr AR / Cr Customer Deposits (+ VAT) (P3); the
 *       deposit is registered when the invoice posts;</li>
 *   <li>application to an invoice — a deposit-backed receipt allocated to it: Dr Customer Deposits / Cr AR (P9);</li>
 *   <li>refund — Dr Customer Deposits / Cr tender (P10);</li>
 *   <li>paid before the cut-off date, brought from the old books — Dr Opening Balance Equity / Cr Customer Deposits
 *       (ADR-S108).</li>
 * </ul>
 * The deposit subledger (amount − applied − refunded of open deposits) equals the deposit account balance.
 */
@Service
public class CustomerDepositService {

    static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final PaymentService payments;
    private final AccountResolverService accounts;
    private final AccountDeterminationService determination;
    private final SequenceService sequence;
    private final AuditService audit;
    private final WorkflowService workflow;
    private final ObjectProvider<DepositReceiptBranding> branding;
    private final CurrencyService currency;
    private final DocumentFxRates fxRates;
    private final DepositApprovalGate approvals;
    private final OpeningEntries openings;

    public CustomerDepositService(JdbcClient jdbc, PostingService posting, PaymentService payments,
            AccountResolverService accounts, AccountDeterminationService determination, SequenceService sequence,
            AuditService audit, WorkflowService workflow, ObjectProvider<DepositReceiptBranding> branding,
            CurrencyService currency, DocumentFxRates fxRates, DepositApprovalGate approvals, OpeningEntries openings) {
        this.approvals = approvals;
        this.openings = openings;
        this.currency = currency;
        this.fxRates = fxRates;
        this.workflow = workflow;
        this.branding = branding;
        this.jdbc = jdbc;
        this.posting = posting;
        this.payments = payments;
        this.accounts = accounts;
        this.determination = determination;
        this.sequence = sequence;
        this.audit = audit;
    }

    /**
     * Receipt input. {@code currencyCode} null / blank = the functional currency; a foreign deposit (ADR-S080) is
     * received into an account held in that currency, at {@code exchangeRate} (functional per unit) or the rate table.
     */
    public record DepositInput(String partnerId, String salesOrderId, BigDecimal amount, String paymentMethod,
            String accountId, String receivedDate, String reference, String notes, String currencyCode,
            BigDecimal exchangeRate, String kind) {

        /** A functional-currency receipt. */
        public DepositInput(String partnerId, String salesOrderId, BigDecimal amount, String paymentMethod,
                String accountId, String receivedDate, String reference, String notes) {
            this(partnerId, salesOrderId, amount, paymentMethod, accountId, receivedDate, reference, notes, null, null,
                    null);
        }

        /** A receipt in {@code currencyCode}; an advance (FX-2 D default). */
        public DepositInput(String partnerId, String salesOrderId, BigDecimal amount, String paymentMethod,
                String accountId, String receivedDate, String reference, String notes, String currencyCode,
                BigDecimal exchangeRate) {
            this(partnerId, salesOrderId, amount, paymentMethod, accountId, receivedDate, reference, notes, currencyCode,
                    exchangeRate, null);
        }
    }

    /** FX-2 D: deposit kinds. An advance is a contract liability (IFRIC 22); a refundable deposit is monetary. */
    public static final List<String> KINDS = List.of("advance", "refundable");

    /** The deposit's currency (functional when not stated). */
    private String currencyOf(Map<String, Object> d) {
        Object c = d.get("currencyCode");
        return c == null || c.toString().isBlank() ? fxRates.base() : c.toString().trim().toUpperCase();
    }

    private static BigDecimal r6(BigDecimal v) {
        return v.setScale(6, RoundingMode.HALF_UP);
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /** The customer-deposit liability account (created on first use, mapping {@code customer_deposit}). */
    public String depositAccount() {
        return accounts.ensureByCode("2350", "Customer Deposits", "current_liability", "customer_deposit");
    }

    /** ADR-S108: the account {@link #depositAccount} will use, or null as long as the company has none. */
    String depositAccountIfAny() {
        return accounts.existingByCode("2350", "Customer Deposits", "current_liability", "customer_deposit");
    }

    /** FX-2 D: the refundable-deposit liability account (created on first use, mapping customer_refundable_deposit). */
    public String refundableAccount() {
        return accounts.ensureByCode("2176", "Refundable Customer Deposits", "current_liability",
                "customer_refundable_deposit");
    }

    /** FX-2 D: the liability account a deposit of {@code kind} sits on (unclassified = the advance account). */
    private String liabilityAccount(Object kind) {
        return "refundable".equals(kind) ? refundableAccount() : depositAccount();
    }

    // ------------------------------------------------------------------ receipt / down payment

    /** Resolved per call, so the guards (in modules that use this service) form no bean cycle. */
    private ObjectProvider<DepositReceiptGuard> receiptGuards;

    @org.springframework.beans.factory.annotation.Autowired
    void setReceiptGuards(ObjectProvider<DepositReceiptGuard> receiptGuards) {
        this.receiptGuards = receiptGuards;
    }

    /** ADR-S094 §4.4: modules that derive state from a deposit's balance (resolved per call: no bean cycle). */
    private ObjectProvider<DepositChangeListener> changeListeners;

    @org.springframework.beans.factory.annotation.Autowired
    void setChangeListeners(ObjectProvider<DepositChangeListener> changeListeners) {
        this.changeListeners = changeListeners;
    }

    /** Tell the listeners, inside this transaction, that a sales order's deposit balance changed. */
    private void changed(String depositId) {
        if (changeListeners == null) {
            return;
        }
        String order = jdbc.sql("SELECT \"salesOrderId\" FROM \"CustomerDeposit\" WHERE id = ? AND \"organizationId\" = ?")
                .params(depositId, org()).query(String.class).optional().orElse(null);
        if (order != null) {
            changeListeners.orderedStream().forEach(l -> l.depositChanged(order));
        }
    }

    /**
     * R6 Q1: whether a plain advance may be taken against {@code salesOrderId} (no-op without an order). Called by the
     * deposit routes and the mobile-money initiation, before any money is collected.
     */
    public void assertAdvanceAllowed(String salesOrderId) {
        if (salesOrderId != null && !salesOrderId.isBlank() && receiptGuards != null) {
            receiptGuards.orderedStream().forEach(g -> g.beforeAdvance(salesOrderId));
        }
    }

    /** Deposit received (P2): Dr tender / Cr Customer Deposits. */
    @Transactional
    public Map<String, Object> receive(DepositInput in) {
        String org = org();
        if (in.partnerId() == null || jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?")
                .params(in.partnerId(), org).query(Long.class).single() == 0) {
            throw ApiException.badRequest("Partner not found");
        }
        BigDecimal amount = in.amount() == null ? BigDecimal.ZERO : in.amount().setScale(6, RoundingMode.HALF_UP);
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Deposit amount must be positive");
        }
        String method = in.paymentMethod() == null ? "bank" : in.paymentMethod();
        if ("store_credit".equals(method) || PaymentService.DEPOSIT_METHOD.equals(method)) {
            throw ApiException.badRequest("Unsupported payment method");
        }
        // FX-2 D: every new deposit has a kind; a sales-order deposit or a receipt without one is an advance.
        String kind = in.kind() == null || in.kind().isBlank() ? "advance" : in.kind().trim().toLowerCase();
        if (!KINDS.contains(kind)) {
            throw ApiException.badRequest("kind must be one of the following values: advance, refundable");
        }
        if ("refundable".equals(kind) && in.salesOrderId() != null) {
            throw ApiException.badRequest("A sales-order deposit is an advance, not a refundable deposit");
        }
        String base = fxRates.base();
        String cur = in.currencyCode() == null || in.currencyCode().isBlank() ? base
                : in.currencyCode().trim().toUpperCase();
        boolean foreign = !cur.equals(base);
        PaymentService.notInFuture(jdbc, in.receivedDate(), "A deposit"); // SF-31
        LocalDate date = in.receivedDate() == null ? BusinessZone.today() : BusinessZone.date(in.receivedDate());
        TenderAccount.Resolved tender = TenderAccount.resolve(jdbc, determination, org, method, in.accountId(), null,
                foreign ? cur : null);
        BigDecimal rate = BigDecimal.ONE;
        String rateSource = null;
        if (foreign) {
            // ADR-S080: foreign money is received into an account held in that currency, never booked as functional
            ForeignCash.Denomination held = ForeignCash.of(jdbc, org, tender.accountId());
            if (held == null || !held.currency().equals(cur)) {
                throw ApiException.badRequest("A " + cur + " deposit must be received into a bank, cash or mobile-money"
                        + " account held in " + cur);
            }
            ForeignCash.assertDecimals(jdbc, cur, amount);
            CurrencyService.Resolution r = currency.resolveStated(cur, base, in.exchangeRate(), date.atStartOfDay()
                    .toInstant(ZoneOffset.UTC), "deposit");
            rate = r.rate();
            rateSource = r.source();
        }
        BigDecimal baseAmount = foreign ? r6(amount.multiply(rate)) : amount;
        String id = UUID.randomUUID().toString();
        String number = sequence.next("customer_deposit:" + date.getYear(), "DEP-" + date.getYear() + "-", 5);
        String depositAccount = liabilityAccount(kind);
        Line cash = Line.debit(tender.accountId(), baseAmount, "Deposit " + number);
        Line liability = new Line(depositAccount, null, baseAmount, in.partnerId(), "Deposit " + number, null, null, null);
        String fx = JsNumbers.dec(amount);
        Map<String, Object> entry = posting.post(PostingRequest.of(tender.journalCode(), date.atStartOfDay()
                .toInstant(ZoneOffset.UTC), "Customer deposit " + number, "customer_deposit", id, "customer_deposit:" + id,
                foreign ? List.of(cash.inCurrency(cur, fx), liability.inCurrency(cur, fx)) : List.of(cash, liability)));
        jdbc.sql("INSERT INTO \"CustomerDeposit\" (id, \"organizationId\", number, \"partnerId\", \"salesOrderId\", source,"
                + " \"paymentMethod\", \"accountId\", amount, \"receivedDate\", \"journalEntryId\", reference, notes,"
                + " \"createdById\", \"currencyCode\", \"exchangeRate\", \"rateSource\", kind) VALUES (?, ?, ?, ?, ?,"
                + " 'receipt', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, org, number, in.partnerId(), in.salesOrderId(), method, tender.accountId(), amount,
                        java.sql.Date.valueOf(date), entry.get("id"), in.reference(), in.notes(), TenantContext.userId(),
                        foreign ? cur : null, rate, rateSource, kind)
                .update();
        audit.recordWithCommand(AuditInput.of("CustomerDeposit", id, "create", null, Obj.of("number", number, "amount", amount,
                "currencyCode", cur, "exchangeRate", rate, "salesOrderId", in.salesOrderId(), "kind", kind)));
        changed(id);
        return get(id);
    }

    /**
     * A posted down-payment invoice (P3): register the deposit for the net amount posted to the deposit account.
     * Idempotent per invoice; ignored for other invoices.
     */
    @Transactional
    public Map<String, Object> registerDownPayment(String documentId) {
        String org = org();
        Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT id, \"documentNumber\", \"partnerId\", status::text AS status,"
                + " \"issueDate\", data->>'downPaymentFor' AS \"orderId\", \"currencyId\", \"exchangeRate\","
                + " \"journalEntryId\" FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?").params(documentId, org));
        if (doc == null || doc.get("orderId") == null || !List.of("posted", "paid").contains(doc.get("status"))) {
            return null;
        }
        Map<String, Object> existing = SqlRows.one(jdbc.sql("SELECT id FROM \"CustomerDeposit\" WHERE \"documentId\" = ?")
                .param(documentId));
        if (existing != null) {
            return get((String) existing.get("id"));
        }
        BigDecimal net = jdbc.sql("SELECT COALESCE(sum(subtotal), 0) FROM \"DocumentLine\" WHERE \"documentId\" = ? AND"
                + " \"accountId\" = ?").params(documentId, depositAccount()).query(BigDecimal.class).single();
        if (net.signum() <= 0) {
            return null;
        }
        LocalDate date = doc.get("issueDate") instanceof Instant i ? BusinessZone.day(i) : BusinessZone.today();
        // ADR-S080: a foreign down-payment invoice holds the deposit in its currency at the invoice's carrying rate
        String cur = fxRates.currencyOf(doc);
        boolean foreign = !cur.equals(fxRates.base());
        BigDecimal rate = foreign ? fxRates.documentRate(doc) : BigDecimal.ONE;
        String id = UUID.randomUUID().toString();
        String number = sequence.next("customer_deposit:" + date.getYear(), "DEP-" + date.getYear() + "-", 5);
        jdbc.sql("INSERT INTO \"CustomerDeposit\" (id, \"organizationId\", number, \"partnerId\", \"salesOrderId\", source,"
                + " \"documentId\", amount, \"receivedDate\", reference, \"createdById\", \"currencyCode\", \"exchangeRate\","
                + " \"rateSource\", kind) VALUES (?, ?, ?, ?, ?, 'down_payment_invoice', ?, ?, ?, ?, ?, ?, ?, ?, 'advance')")
                .params(id, org, number, doc.get("partnerId"), doc.get("orderId"), documentId, net,
                        java.sql.Date.valueOf(date), doc.get("documentNumber"), TenantContext.userId(), foreign ? cur : null,
                        rate, foreign ? "document" : null).update();
        audit.recordWithCommand(AuditInput.of("CustomerDeposit", id, "create", null, Obj.of("number", number, "downPaymentInvoice",
                doc.get("documentNumber"))));
        return get(id);
    }

    // ------------------------------------------------------------------ advances from the old books (ADR-S108)

    /**
     * An advance a customer paid before the cut-off date.
     *
     * @param number its number in the opening balance entry
     * @param amount what becomes the deposit, in {@code currencyCode} (null = the company's currency); VAT that was
     *     declared already is not part of it
     * @param at the posting time of the entry
     */
    record OldAdvance(OpeningEntries.Target target, String number, String partnerId, BigDecimal amount,
            String currencyCode, BigDecimal exchangeRate, Instant at, String reference, String notes,
            String branchId) {}

    /**
     * Dr Opening Balance Equity / Cr Customer Deposits. No money moves: it came in before this system. From then on it
     * is a deposit like any other. Called with the posting of its opening balance entry; returns the deposit's id and
     * {@code journalEntryId}.
     */
    Map<String, Object> openFromOldBooks(OldAdvance in) {
        String base = fxRates.base();
        String cur = in.currencyCode() == null ? base : in.currencyCode();
        boolean foreign = !cur.equals(base);
        BigDecimal rate = foreign ? in.exchangeRate() : BigDecimal.ONE;
        BigDecimal baseAmount = r6(in.amount().multiply(rate));
        String id = UUID.randomUUID().toString();
        String text = OpeningInvoiceService.text(in.number(), in.reference());
        Line equity = new Line(in.target().equityAccountId(), baseAmount, null, in.partnerId(), text, null, null, null);
        Line liability = new Line(depositAccount(), null, baseAmount, in.partnerId(), text, null, null, null);
        String fx = JsNumbers.dec(in.amount());
        Map<String, Object> entry = openings.post(in.target(), PostingRequest.of(in.target().journalCode(), in.at(),
                text, "customer_deposit", id, "customer_deposit:" + id, foreign ? List.of(equity.inCurrency(cur, fx),
                        liability.inCurrency(cur, fx)) : List.of(equity, liability)));
        jdbc.sql("INSERT INTO \"CustomerDeposit\" (id, \"organizationId\", number, \"partnerId\", source, amount,"
                + " \"receivedDate\", \"journalEntryId\", reference, notes, \"createdById\", \"branchId\","
                + " \"currencyCode\", \"exchangeRate\", \"rateSource\", kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                + " ?, ?, ?, ?, 'advance')")
                .params(id, org(), in.number(), in.partnerId(), OpeningBalanceService.SOURCE, in.amount(),
                        java.sql.Date.valueOf(BusinessZone.day(in.at())), entry.get("id"), in.reference(), in.notes(),
                        TenantContext.userId(), in.branchId(), foreign ? cur : null, rate, foreign ? "document" : null)
                .update();
        audit.recordInTx(AuditInput.of("CustomerDeposit", id, "create", null, Obj.of("number", in.number(), "amount",
                in.amount(), "currencyCode", cur, "exchangeRate", rate, "source", OpeningBalanceService.SOURCE)));
        return Obj.of("id", id, "journalEntryId", entry.get("id"));
    }

    /**
     * Undo {@link #openFromOldBooks} with the reversal of its opening balance entry, while the advance is untouched.
     */
    void reverseFromOldBooks(String depositId, String reason) {
        Map<String, Object> d = lock(depositId);
        String number = (String) d.get("number");
        BigDecimal used = SqlRows.dec(d, "appliedAmount").add(SqlRows.dec(d, "refundedAmount"));
        if (used.signum() > 0) {
            throw ApiException.badRequest("Advance " + number + " cannot be reversed: " + JsNumbers.dec(used)
                    + " of it was already used or refunded. Take that back first.");
        }
        if (!"open".equals(d.get("status"))) {
            throw ApiException.badRequest("Advance " + number + " is " + d.get("status"));
        }
        if ("refundable".equals(d.get("kind"))) {
            throw ApiException.badRequest("Advance " + number + " was classified as a refundable deposit since;"
                    + " classify it as an advance again before reversing it");
        }
        posting.reverse((String) d.get("journalEntryId"), null, "Reversal of opening balance " + number + ": "
                + reason);
        jdbc.sql("UPDATE \"CustomerDeposit\" SET status = 'void', notes = ?, \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(reason, depositId).update();
        audit.recordInTx(AuditInput.of("CustomerDeposit", depositId, "cancel", null, Obj.of("reason", reason)));
    }

    /**
     * An advance from the old books is used once it is known where its VAT stands. One whose VAT was declared already
     * is deducted on the final invoice with that VAT: using it like a payment would charge the VAT a second time.
     */
    private void assertVatSettled(Map<String, Object> d) {
        if (!OpeningBalanceService.SOURCE.equals(d.get("source"))) {
            return;
        }
        String vat = jdbc.sql("SELECT \"vatStatus\" FROM \"OpeningBalanceLine\" WHERE \"depositId\" = ? AND"
                + " \"organizationId\" = ?").params(d.get("id"), org()).query(String.class).optional().orElse(null);
        if ("unknown".equals(vat)) {
            throw ApiException.badRequest("Advance " + d.get("number") + " cannot be used yet: it is not known whether"
                    + " its VAT was already declared. Someone who approves opening balances has to decide that first.");
        }
        if ("declared".equals(vat)) {
            throw ApiException.badRequest("The VAT on advance " + d.get("number") + " was already declared: it is"
                    + " deducted on the final invoice together with its VAT, not used like a payment");
        }
    }

    // ------------------------------------------------------------------ application / refund

    /** Apply part of a deposit to a posted invoice of the same customer (P9). */
    @Transactional
    public Map<String, Object> apply(String depositId, String documentId, BigDecimal amountIn) {
        return apply(depositId, documentId, amountIn, null, null);
    }

    /**
     * {@link #apply(String, String, BigDecimal)} with the application payment's reference and branch set by the caller
     * (a branch cash sale carries its tender, reference and payer onto the invoice); null keeps the defaults
     * ({@code Deposit <number>}, no branch).
     */
    @Transactional
    public Map<String, Object> apply(String depositId, String documentId, BigDecimal amountIn, String reference,
            String branchId) {
        Map<String, Object> d = lock(depositId);
        if (!"open".equals(d.get("status"))) {
            throw ApiException.badRequest("Deposit " + d.get("number") + " is " + d.get("status"));
        }
        if ("refundable".equals(d.get("kind"))) {
            throw ApiException.badRequest("Deposit " + d.get("number") + " is a refundable deposit; classify it as an"
                    + " advance before applying it to an invoice");
        }
        if (isTaxedDownPayment(d)) {
            // ADR-S094 C1b (D-VAT-1): applying it would leave the advance's VAT charged twice.
            throw ApiException.badRequest("Deposit " + d.get("number") + " is a down payment invoiced with VAT; it is"
                    + " deducted on the final invoice of its sales order, not applied");
        }
        assertVatSettled(d);
        Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT id, \"partnerId\", \"amountResidual\", status::text AS status,"
                + " data->>'downPaymentFor' AS dp, \"currencyId\", \"documentNumber\" FROM \"Document\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"documentType\" = 'sales_invoice'").params(documentId, org()));
        if (doc == null) {
            throw ApiException.notFound("Invoice not found");
        }
        if (!d.get("partnerId").equals(doc.get("partnerId"))) {
            throw ApiException.badRequest("The deposit and the invoice belong to different customers");
        }
        if (!List.of("posted").contains(doc.get("status"))) {
            throw ApiException.badRequest("Only a posted, unpaid invoice can receive a deposit");
        }
        if (doc.get("dp") != null && "down_payment_invoice".equals(d.get("source"))) {
            throw ApiException.badRequest("A down-payment deposit cannot settle a down-payment invoice");
        }
        String cur = currencyOf(d);
        if (!cur.equals(fxRates.currencyOf(doc))) {
            // ADR-S080: no silent conversion; a deposit settles invoices in its own currency only
            throw ApiException.badRequest("Deposit " + d.get("number") + " is in " + cur + "; it can only settle "
                    + cur + " invoices (" + doc.get("documentNumber") + " is in " + fxRates.currencyOf(doc) + ")");
        }
        boolean foreign = !cur.equals(fxRates.base());
        BigDecimal available = available(d);
        BigDecimal residual = SqlRows.dec(doc, "amountResidual");
        BigDecimal amount = amountIn == null ? available.min(residual) : amountIn.setScale(6, RoundingMode.HALF_UP);
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("Nothing to apply");
        }
        if (amount.compareTo(available) > 0) {
            throw ApiException.badRequest("Deposit " + d.get("number") + " has only " + JsNumbers.dec(available)
                    + " available");
        }
        if (amount.compareTo(residual) > 0) {
            throw ApiException.badRequest("The invoice has only " + JsNumbers.dec(residual) + " left to pay");
        }
        // a foreign deposit is relieved at its own rate (non-monetary, IFRIC 22); the gap to the invoice rate is
        // realised FX, computed by the payment's FX settlement exactly as for a foreign receipt
        Map<String, Object> pay = payments.createDepositApplication(new PaymentInput((String) d.get("partnerId"),
                BusinessZone.today().toString(), amount, PaymentService.DEPOSIT_METHOD, depositAccount(),
                reference == null ? "Deposit " + d.get("number") : reference, branchId,
                List.of(new AllocationInput(documentId, null, amount)), null, false, null,
                null, foreign ? cur : null, foreign ? SqlRows.dec(d, "exchangeRate") : null, null, null));
        jdbc.sql("INSERT INTO \"DepositApplication\" (id, \"organizationId\", \"depositId\", \"documentId\", \"paymentId\","
                + " amount, kind, \"createdById\") VALUES (?, ?, ?, ?, ?, ?, 'application', ?)").params(UUID.randomUUID()
                        .toString(), org(), depositId, documentId, pay.get("id"), amount, TenantContext.userId()).update();
        settle(depositId, amount, BigDecimal.ZERO);
        audit.recordWithCommand(AuditInput.of("CustomerDeposit", depositId, "update", null, Obj.of("applied", amount, "documentId",
                documentId)));
        changed(depositId);
        return get(depositId);
    }

    /** Refund (part of) an unapplied deposit (P10): Dr Customer Deposits / Cr tender. */
    @Transactional
    public Map<String, Object> refund(String depositId, BigDecimal amountIn, String method, String accountId,
            String reason) {
        Map<String, Object> d = lock(depositId);
        return refundInternal(d, amountIn, method, accountId, reason);
    }

    private Map<String, Object> refundInternal(Map<String, Object> d, BigDecimal amountIn, String method,
            String accountId, String reason) {
        String depositId = (String) d.get("id");
        if (!"open".equals(d.get("status"))) {
            throw ApiException.badRequest("Deposit " + d.get("number") + " is " + d.get("status"));
        }
        if (isTaxedDownPayment(d)) {
            // ADR-S094 C1b (AD-15): the VAT charged on the advance must be reversed too.
            throw ApiException.badRequest("Deposit " + d.get("number") + " is a down payment invoiced with VAT; refund it"
                    + " with a credit note on its down-payment invoice " + d.get("reference"));
        }
        assertVatSettled(d);
        BigDecimal available = available(d);
        if ("down_payment_invoice".equals(d.get("source")) && d.get("documentId") != null) {
            // SF-11: the deposit of a down-payment invoice exists from posting, but only what the customer paid on
            // that invoice can be refunded in money.
            BigDecimal collected = jdbc.sql("SELECT \"totalAmount\" - \"amountResidual\" FROM \"Document\" WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(d.get("documentId"), org()).query(BigDecimal.class).optional()
                    .orElse(BigDecimal.ZERO);
            BigDecimal paidIn = collected.subtract(SqlRows.dec(d, "appliedAmount")).subtract(SqlRows.dec(d,
                    "refundedAmount")).max(BigDecimal.ZERO);
            if (paidIn.compareTo(available) < 0) {
                if (paidIn.signum() <= 0) {
                    throw ApiException.badRequest("Deposit " + d.get("number") + " comes from down-payment invoice "
                            + d.get("reference") + ", which the customer has not paid; nothing can be refunded");
                }
                available = paidIn;
            }
        }
        BigDecimal amount = amountIn == null ? available : amountIn.setScale(6, RoundingMode.HALF_UP);
        if (amount.signum() <= 0 || amount.compareTo(available) > 0) {
            throw ApiException.badRequest("Refund must be between 0 and the available " + JsNumbers.dec(available));
        }
        String m = method == null ? "bank" : method;
        if ("store_credit".equals(m) || PaymentService.DEPOSIT_METHOD.equals(m)) {
            throw ApiException.badRequest("Unsupported payment method");
        }
        String cur = currencyOf(d);
        boolean foreign = !cur.equals(fxRates.base());
        TenderAccount.Resolved tender = TenderAccount.resolve(jdbc, determination, org(), m, accountId, null,
                foreign ? cur : null);
        // Owner request 2026-11-29: the deposit_refund approval gate (inactive without a workflow), once the refund is
        // known to be valid, so an invalid refund never opens a request.
        String approvalId = approvals.requireRefundApproval(depositId, (String) d.get("number"),
                (String) d.get("partnerId"), r6(amount.multiply(SqlRows.dec(d, "exchangeRate"))), m);
        String key = "customer_deposit_refund:" + depositId + ":" + UUID.randomUUID();
        String label = "Refund " + d.get("number");
        List<Line> lines;
        if (!foreign) {
            lines = List.of(new Line(liabilityAccount(d.get("kind")), amount, null, (String) d.get("partnerId"), label,
                    null, null, null), Line.credit(tender.accountId(), amount, label));
        } else {
            lines = foreignRefundLines(d, cur, amount, tender.accountId(), exchangeRate.get(), label);
        }
        Map<String, Object> entry = posting.post(PostingRequest.of(tender.journalCode(), Instant.now(), "Deposit refund "
                + d.get("number"), "customer_deposit", depositId, key, lines));
        jdbc.sql("INSERT INTO \"DepositApplication\" (id, \"organizationId\", \"depositId\", \"documentId\", \"paymentId\","
                + " amount, kind, \"createdById\") VALUES (?, ?, ?, ?, ?, ?, 'refund', ?)").params(UUID.randomUUID()
                        .toString(), org(), depositId, depositId, entry.get("id"), amount, TenantContext.userId()).update();
        approvals.consume(approvalId, "customer_deposit_refund:" + entry.get("id"));
        settle(depositId, BigDecimal.ZERO, amount);
        audit.recordWithCommand(AuditInput.of("CustomerDeposit", depositId, "update", null, Obj.of("refunded", amount, "reason",
                reason)));
        changed(depositId);
        return get(depositId);
    }

    /** Spot rate stated on a foreign refund (only used beyond the account's balance; else the rate table). */
    private static final ThreadLocal<BigDecimal> exchangeRate = new ThreadLocal<>();

    /**
     * Refund of a foreign deposit (ADR-S080): the liability is relieved at the deposit's own rate, the money leaves the
     * account held in that currency at its carrying value (R-8 relief, funds checked in the currency), and the
     * difference is realised FX.
     */
    private List<Line> foreignRefundLines(Map<String, Object> d, String cur, BigDecimal amount, String cashAccount,
            BigDecimal statedRate, String label) {
        String org = org();
        ForeignCash.Denomination held = ForeignCash.of(jdbc, org, cashAccount);
        if (held == null || !held.currency().equals(cur)) {
            throw ApiException.badRequest("A " + cur + " deposit is refunded from a bank, cash or mobile-money account"
                    + " held in " + cur);
        }
        com.inventoryerp.accounting.application.TreasuryGuards.lockAccounts(jdbc, org, List.of(cashAccount));
        ForeignCash.Balance bal = ForeignCash.balance(jdbc, org, cashAccount, cur);
        ForeignCash.assertFunds(bal, amount, held.name(), cur);
        BigDecimal spot = currency.resolveStated(cur, fxRates.base(), statedRate, Instant.now(), "deposit").rate();
        BigDecimal cashBase = ForeignCash.relieve(bal, amount, spot);
        BigDecimal depositBase = available(d).compareTo(amount) == 0 ? remainingBase(d) : r6(amount.multiply(SqlRows.dec(d,
                "exchangeRate")));
        String fx = JsNumbers.dec(amount);
        List<Line> lines = new ArrayList<>();
        lines.add(new Line(liabilityAccount(d.get("kind")), depositBase, null, (String) d.get("partnerId"), label, null,
                null, null).inCurrency(cur, fx));
        lines.add(Line.credit(cashAccount, cashBase, label).inCurrency(cur, fx));
        BigDecimal diff = depositBase.subtract(cashBase);
        String fxLabel = "Realised FX · " + cur + " deposit " + d.get("number");
        if (diff.signum() > 0) {
            lines.add(Line.credit(determination.mapped("fx_gain"), diff, fxLabel));
        } else if (diff.signum() < 0) {
            lines.add(Line.debit(determination.mapped("fx_loss"), diff.negate(), fxLabel));
        }
        return lines;
    }

    /** Functional value still on the liability for this deposit (exact on the last relief, no rounding residue). */
    private BigDecimal remainingBase(Map<String, Object> d) {
        BigDecimal rate = SqlRows.dec(d, "exchangeRate");
        BigDecimal used = SqlRows.dec(d, "appliedAmount").add(SqlRows.dec(d, "refundedAmount"));
        return r6(SqlRows.dec(d, "amount").multiply(rate)).subtract(r6(used.multiply(rate)));
    }

    /** Refund with a stated spot rate for a foreign deposit (see {@link #refund}). */
    @Transactional
    public Map<String, Object> refund(String depositId, BigDecimal amountIn, String method, String accountId,
            String reason, BigDecimal statedRate) {
        exchangeRate.set(statedRate);
        try {
            return refund(depositId, amountIn, method, accountId, reason);
        } finally {
            exchangeRate.remove();
        }
    }

    /** Void an untouched receipt deposit (reverses its journal entry). */
    @Transactional
    public Map<String, Object> voidDeposit(String depositId, String reason) {
        Map<String, Object> d = lock(depositId);
        if (OpeningBalanceService.SOURCE.equals(d.get("source"))) {
            throw ApiException.badRequest("Advance " + d.get("number") + " comes from the old books: reverse it in its"
                    + " opening balance entry");
        }
        if (!"open".equals(d.get("status")) || SqlRows.dec(d, "appliedAmount").signum() > 0
                || SqlRows.dec(d, "refundedAmount").signum() > 0 || !"receipt".equals(d.get("source"))) {
            throw ApiException.badRequest("Only an unused deposit receipt can be voided");
        }
        approvals.requireVoidApproval(depositId, (String) d.get("number"), r6(SqlRows.dec(d, "amount").multiply(SqlRows
                .dec(d, "exchangeRate"))), (String) d.get("createdById"));
        posting.reverse((String) d.get("journalEntryId"), Instant.now(), "Void deposit " + d.get("number") + (reason == null
                ? "" : ": " + reason));
        jdbc.sql("UPDATE \"CustomerDeposit\" SET status = 'void', notes = ?, \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(reason, depositId).update();
        audit.recordWithCommand(AuditInput.of("CustomerDeposit", depositId, "cancel", null, Obj.of("reason", reason)));
        changed(depositId);
        return get(depositId);
    }

    /**
     * Reverse one application of a deposit to an invoice (document reversals, owner decision 2026-11-17: a payment
     * that is a deposit application cannot be voided directly, and only a cash sale could unapply one). With a reason,
     * under the deposit's row lock, in one transaction: the application's payment is voided through the payment workflow
     * (its journal entry mirrored — Dr AR / Cr customer deposits — and the invoice's residual and status restored), the
     * application is stamped {@code reversedAt} (kept, never deleted) and the amount returns to the deposit, which
     * re-opens. A replay of a reversed application returns the deposit unchanged. Cash-sale deposits stay with their
     * cash sale.
     */
    @Transactional
    public Map<String, Object> reverseApplication(String depositId, String paymentId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("A reason is required to reverse a deposit application");
        }
        Map<String, Object> d = lock(depositId);
        Map<String, Object> a = SqlRows.one(jdbc.sql("SELECT * FROM \"DepositApplication\" WHERE \"organizationId\" = ? AND"
                + " \"depositId\" = ? AND \"paymentId\" = ? AND kind = 'application'").params(org(), depositId, paymentId));
        if (a == null) {
            throw ApiException.notFound("Deposit application not found");
        }
        if (a.get("reversedAt") != null) {
            return get(depositId);
        }
        workflow.transition("payment", paymentId, "void", Map.of("reason", "Deposit application reversed: "
                + reason.strip()), null);
        BigDecimal amount = SqlRows.dec(a, "amount");
        jdbc.sql("UPDATE \"DepositApplication\" SET \"reversedAt\" = " + NOW + " WHERE id = ?").param(a.get("id"))
                .update();
        jdbc.sql("UPDATE \"CustomerDeposit\" SET \"appliedAmount\" = \"appliedAmount\" - ?, status = 'open',"
                + " \"updatedAt\" = " + NOW + " WHERE id = ?").params(amount, depositId).update();
        audit.recordInTx(AuditInput.of("CustomerDeposit", depositId, "update", null, Obj.of("unapplied", amount,
                "documentId", a.get("documentId"), "paymentId", paymentId, "reason", reason.strip())));
        changed(depositId);
        return get(depositId);
    }

    /**
     * ADR-S094 C1b (D-VAT-1): a deposit registered from a down-payment invoice whose deposit line carries a tax
     * ({@code depositTaxPoint = receipt}). It is never applied or refunded like a plain advance: a final invoice deducts
     * it ({@code deduction}) or a credit note on its own invoice reduces it ({@code credit_note}), each with its VAT.
     */
    public boolean isTaxedDownPayment(Map<String, Object> d) {
        return "down_payment_invoice".equals(d.get("source")) && d.get("documentId") != null
                && jdbc.sql("SELECT count(*) FROM \"DocumentLine\" WHERE \"documentId\" = ? AND \"accountId\" = ? AND"
                        + " \"taxId\" IS NOT NULL").params(d.get("documentId"), depositAccount()).query(Long.class).single() > 0;
    }

    /**
     * ADR-S094 C1b: book the part of a down payment's deposit that a posted document consumed without a payment — the
     * deduction on a final invoice ({@code kind = deduction}, AD-14) or a credit note on the down-payment invoice itself
     * ({@code credit_note}, AD-15). The deposit is registered first when the down-payment invoice's event has not done
     * it yet. Refused beyond what is still open on the deposit; a repeat for the same document changes nothing.
     */
    @Transactional
    public void consume(String downPaymentDocumentId, String documentId, BigDecimal net, String kind) {
        if (net == null || net.signum() <= 0) {
            return;
        }
        Map<String, Object> registered = registerDownPayment(downPaymentDocumentId);
        if (registered == null) {
            throw ApiException.badRequest("The down-payment invoice has no posted deposit to consume");
        }
        Map<String, Object> d = lock((String) registered.get("id"));
        String depositId = (String) d.get("id");
        if (SqlRows.one(jdbc.sql("SELECT id FROM \"DepositApplication\" WHERE \"depositId\" = ? AND \"documentId\" = ? AND"
                + " kind = ? AND \"reversedAt\" IS NULL").params(depositId, documentId, kind)) != null) {
            return;
        }
        BigDecimal amount = net.setScale(6, RoundingMode.HALF_UP);
        BigDecimal available = "open".equals(d.get("status")) ? available(d) : BigDecimal.ZERO;
        if (amount.compareTo(available) > 0) {
            throw ApiException.badRequest("Down-payment invoice " + d.get("reference") + " has only "
                    + JsNumbers.dec(available) + " of its deposit left; the rest was already deducted, credited or"
                    + " applied");
        }
        jdbc.sql("INSERT INTO \"DepositApplication\" (id, \"organizationId\", \"depositId\", \"documentId\", amount, kind,"
                + " \"createdById\") VALUES (?, ?, ?, ?, ?, ?, ?)").params(UUID.randomUUID().toString(), org(), depositId,
                        documentId, amount, kind, TenantContext.userId()).update();
        settle(depositId, amount, BigDecimal.ZERO);
        audit.recordInTx(AuditInput.of("CustomerDeposit", depositId, "update", null, Obj.of(kind, amount, "documentId",
                documentId)));
    }

    /**
     * ADR-S094 C1b: a cancelled final invoice or a reversed credit note gives back what it consumed of down-payment
     * deposits ({@link #consume}); the rows are stamped {@code reversedAt}, never deleted.
     */
    @Transactional
    public void releaseConsumption(String documentId) {
        for (Map<String, Object> a : SqlRows.list(jdbc.sql("SELECT id, \"depositId\", amount, kind FROM \"DepositApplication\""
                + " WHERE \"organizationId\" = ? AND \"documentId\" = ? AND kind IN ('deduction', 'credit_note') AND"
                + " \"reversedAt\" IS NULL ORDER BY \"depositId\"").params(org(), documentId))) {
            String depositId = (String) a.get("depositId");
            lock(depositId);
            BigDecimal amount = SqlRows.dec(a, "amount");
            jdbc.sql("UPDATE \"DepositApplication\" SET \"reversedAt\" = " + NOW + " WHERE id = ?").param(a.get("id"))
                    .update();
            jdbc.sql("UPDATE \"CustomerDeposit\" SET \"appliedAmount\" = \"appliedAmount\" - ?, status = 'open',"
                    + " \"updatedAt\" = " + NOW + " WHERE id = ?").params(amount, depositId).update();
            audit.recordInTx(AuditInput.of("CustomerDeposit", depositId, "update", null, Obj.of("released", amount,
                    "kind", a.get("kind"), "documentId", documentId)));
        }
    }

    private void settle(String depositId, BigDecimal applied, BigDecimal refunded) {
        jdbc.sql("UPDATE \"CustomerDeposit\" SET \"appliedAmount\" = \"appliedAmount\" + ?, \"refundedAmount\" ="
                + " \"refundedAmount\" + ?, status = CASE WHEN amount - \"appliedAmount\" - ? - \"refundedAmount\" - ? <= 0"
                + " THEN 'closed' ELSE status END, \"updatedAt\" = " + NOW + " WHERE id = ?").params(applied, refunded,
                        applied, refunded, depositId).update();
    }

    private static BigDecimal available(Map<String, Object> d) {
        return SqlRows.dec(d, "amount").subtract(SqlRows.dec(d, "appliedAmount")).subtract(SqlRows.dec(d,
                "refundedAmount"));
    }

    // ------------------------------------------------------------------ queries

    /**
     * FX-2 D: open-or-closed deposits not yet classified, oldest first, for one-by-one review (no blanket
     * classification). Each row carries its source, order, currency and open amount.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> classificationReview() {
        return SqlRows.list(jdbc.sql("SELECT d.id, d.number, d.\"partnerId\", p.name AS \"partnerName\", d.source,"
                + " d.\"salesOrderId\", d.status, coalesce(d.\"currencyCode\", o.\"currencyCode\") AS currency,"
                + " d.amount, d.amount - d.\"appliedAmount\" - d.\"refundedAmount\" AS available, d.\"receivedDate\""
                + " FROM \"CustomerDeposit\" d JOIN \"Organization\" o ON o.id = d.\"organizationId\" LEFT JOIN"
                + " \"Partner\" p ON p.id = d.\"partnerId\" WHERE d.\"organizationId\" = ? AND d.kind IS NULL"
                + " ORDER BY d.\"receivedDate\", d.number").param(org()));
    }

    /**
     * FX-2 D: classify a deposit as {@code advance} or {@code refundable} (audited, with a reason). When the open part
     * moves between the advance account and the refundable account it is transferred at its carrying value through
     * the posting engine (source {@code deposit_classification}): no FX. A closed deposit is classified for reporting
     * only. Reclassifying is the only way back.
     */
    @Transactional
    public Map<String, Object> classify(String depositId, String kind, String reason) {
        if (kind == null || !KINDS.contains(kind)) {
            throw ApiException.badRequest("kind must be one of the following values: advance, refundable");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("A reason is required to classify a deposit");
        }
        Map<String, Object> d = lock(depositId);
        Object current = d.get("kind");
        if (kind.equals(current)) {
            throw ApiException.badRequest("Deposit " + d.get("number") + " is already classified as " + kind);
        }
        String from = liabilityAccount(current);
        String to = liabilityAccount(kind);
        BigDecimal available = available(d);
        String entryId = null;
        if ("open".equals(d.get("status")) && available.signum() > 0 && !from.equals(to)) {
            String cur = currencyOf(d);
            boolean foreign = !cur.equals(fxRates.base());
            BigDecimal carrying = foreign ? remainingBase(d) : available;
            String label = "Deposit " + d.get("number") + " classified " + kind;
            Line out = new Line(from, carrying, null, (String) d.get("partnerId"), label, null, null, null);
            Line in = new Line(to, null, carrying, (String) d.get("partnerId"), label, null, null, null);
            String fx = JsNumbers.dec(available);
            Map<String, Object> entry = posting.post(PostingRequest.of("GEN", Instant.now(), label,
                    "deposit_classification", depositId, "deposit_classification:" + depositId + ":" + UUID.randomUUID(),
                    foreign ? List.of(out.inCurrency(cur, fx), in.inCurrency(cur, fx)) : List.of(out, in)));
            entryId = (String) entry.get("id");
        }
        jdbc.sql("UPDATE \"CustomerDeposit\" SET kind = ?, \"classifiedAt\" = now(), \"classifiedById\" = ?,"
                + " \"classificationReason\" = ?, \"updatedAt\" = now() WHERE id = ?")
                .params(kind, TenantContext.userId(), reason.trim(), depositId).update();
        audit.recordWithCommand(AuditInput.of("CustomerDeposit", depositId, "update", Obj.of("kind", current), Obj.of("kind", kind,
                "reason", reason.trim(), "transferEntryId", entryId)));
        return get(depositId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> d = SqlRows.one(jdbc.sql("SELECT d.*, p.name AS \"partnerName\", d.amount - d.\"appliedAmount\""
                + " - d.\"refundedAmount\" AS available, round((d.amount - d.\"appliedAmount\" - d.\"refundedAmount\") *"
                + " d.\"exchangeRate\", 6) AS \"availableBase\", round(d.amount * d.\"exchangeRate\", 6)"
                + " AS \"baseAmount\", coalesce(d.\"currencyCode\", o.\"currencyCode\") AS currency FROM"
                + " \"Organization\" o, \"CustomerDeposit\" d LEFT JOIN \"Partner\" p ON p.id ="
                + " d.\"partnerId\" WHERE d.id = ? AND d.\"organizationId\" = ? AND o.id = d.\"organizationId\"").params(id,
                        org()));
        if (d == null) {
            throw ApiException.notFound("Deposit not found");
        }
        d.put("applications", SqlRows.list(jdbc.sql("SELECT a.*, doc.\"documentNumber\" FROM \"DepositApplication\" a LEFT"
                + " JOIN \"Document\" doc ON doc.id = a.\"documentId\" WHERE a.\"depositId\" = ? ORDER BY a.\"createdAt\"")
                .param(id)));
        return d;
    }

    /** Every deposit matching the filters, oldest first (internal callers: an order's open deposits). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String partnerId, String salesOrderId, String status) {
        List<Object> params = new ArrayList<>(List.of(org()));
        String where = depositWhere(partnerId, salesOrderId, status, params);
        return SqlRows.list(jdbc.sql(DEPOSIT_SELECT + where + " ORDER BY d.\"receivedDate\", d.\"createdAt\"").params(params));
    }

    /** Largest page {@code GET /customer-deposits} returns. */
    public static final int MAX_PAGE = 1000;

    /** Default page of {@code GET /customer-deposits} without {@code limit}. */
    public static final int DEFAULT_PAGE = 500;

    /** One page of the deposit list, newest first (by order: oldest first), plus the total for {@code X-Total-Count}. */
    public record Page(List<Map<String, Object>> rows, long total) {}

    /**
     * The deposit list screen: server-paged, because every cash-sale payment adds a deposit row. Filtered by order it
     * keeps the oldest-first order the order screens use.
     */
    @Transactional(readOnly = true)
    public Page page(String partnerId, String salesOrderId, String status, Integer limit, Integer offset) {
        int size = limit == null ? DEFAULT_PAGE : Math.min(MAX_PAGE, Math.max(1, limit));
        int skip = offset == null ? 0 : Math.max(0, offset);
        List<Object> params = new ArrayList<>(List.of(org()));
        String where = depositWhere(partnerId, salesOrderId, status, params);
        String order = salesOrderId != null ? " ORDER BY d.\"receivedDate\", d.\"createdAt\""
                : " ORDER BY d.\"receivedDate\" DESC, d.\"createdAt\" DESC";
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql(DEPOSIT_SELECT + where + order + " LIMIT " + size
                + " OFFSET " + skip).params(params));
        Long total = jdbc.sql("SELECT count(*) FROM \"Organization\" o, \"CustomerDeposit\" d" + where).params(params)
                .query(Long.class).single();
        return new Page(rows, total == null ? 0 : total);
    }

    private static final String DEPOSIT_SELECT = "SELECT d.*, p.name AS \"partnerName\", d.amount - d.\"appliedAmount\" -"
            + " d.\"refundedAmount\" AS available, round((d.amount - d.\"appliedAmount\" - d.\"refundedAmount\") *"
            + " d.\"exchangeRate\", 6) AS \"availableBase\", round(d.amount * d.\"exchangeRate\", 6)"
            + " AS \"baseAmount\", coalesce(d.\"currencyCode\", o.\"currencyCode\") AS currency FROM"
            + " \"Organization\" o, \"CustomerDeposit\" d LEFT JOIN \"Partner\" p ON p.id = d.\"partnerId\"";

    private String depositWhere(String partnerId, String salesOrderId, String status, List<Object> params) {
        StringBuilder where = new StringBuilder(" WHERE d.\"organizationId\" = ? AND o.id = d.\"organizationId\"");
        if (partnerId != null) {
            where.append(" AND d.\"partnerId\" = ?");
            params.add(partnerId);
        }
        if (salesOrderId != null) {
            where.append(" AND d.\"salesOrderId\" = ?");
            params.add(salesOrderId);
        }
        if (status != null) {
            where.append(" AND d.status = ?");
            params.add(status);
        }
        return where.toString();
    }

    /** A rendered deposit receipt. */
    public record ReceiptPdf(String fileName, byte[] content) {}

    /** Printable receipt of a deposit (any source), headed as set in Sales settings → Deposit receipt. */
    @Transactional(readOnly = true)
    public ReceiptPdf receiptPdf(String id) {
        Map<String, Object> d = get(id);
        return new ReceiptPdf("deposit-" + d.get("number") + ".pdf", CustomerDepositReceiptPdf.render(receipt(d,
                branding(null))));
    }

    /**
     * Preview of an unsaved receipt layout (Sales settings): the latest deposit of the organization printed with it, or
     * a sample receipt when there is none. Nothing is saved.
     */
    @Transactional(readOnly = true)
    public byte[] previewPdf(Object unsavedLayout) {
        DepositReceiptBranding.Branding b = branding(unsavedLayout == null ? Map.of() : unsavedLayout);
        Map<String, Object> latest = SqlRows.one(jdbc.sql("SELECT id FROM \"CustomerDeposit\" WHERE \"organizationId\" = ?"
                + " ORDER BY \"createdAt\" DESC LIMIT 1").param(org()));
        if (latest != null) {
            return CustomerDepositReceiptPdf.render(receipt(get((String) latest.get("id")), b));
        }
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?")
                .param(org()));
        String currency = o == null || o.get("currencyCode") == null ? "" : str(o.get("currencyCode"));
        return CustomerDepositReceiptPdf.render(new CustomerDepositReceiptPdf.Receipt(b, "DEP-0000-00000",
                BusinessZone.today().toString(), "open", "Sample Customer Ltd", "CUST-000", null, "SO-0000-00000",
                "Advance / deposit", "Bank transfer", "TRX-0000", null, currency, new BigDecimal("1000000"),
                new BigDecimal("400000"), BigDecimal.ZERO, new BigDecimal("600000"), null, List.of(
                        new CustomerDepositReceiptPdf.HistoryRow(BusinessZone.today().toString(), "Applied to invoice"
                                + " INV-0000-000000", new BigDecimal("400000"), false)), null));
    }

    private DepositReceiptBranding.Branding branding(Object unsavedLayout) {
        DepositReceiptBranding provider = branding.getIfAvailable();
        if (provider != null) {
            return provider.branding(unsavedLayout);
        }
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT name, \"receiptHeader\" FROM \"Organization\" WHERE id = ?")
                .param(org()));
        CustomerDepositReceiptPdf.Header h = header(o);
        return new DepositReceiptBranding.Branding("DEPOSIT RECEIPT", h.businessName(), h.lines(), null,
                DEFAULT_FOOTER, true);
    }

    /** Receipt footer when no layout sets one. */
    public static final String DEFAULT_FOOTER = "This receipt confirms an advance payment held on the customer's"
            + " account. It is not a tax invoice. The amount will be set against future invoices or refunded.";

    private CustomerDepositReceiptPdf.Receipt receipt(Map<String, Object> d, DepositReceiptBranding.Branding b) {
        String org = org();
        Map<String, Object> partner = SqlRows.one(jdbc.sql("SELECT name, code, \"taxNumber\" FROM \"Partner\" WHERE id = ? AND"
                + " \"organizationId\" = ?").params(d.get("partnerId"), org));
        String order = d.get("salesOrderId") == null ? null : jdbc.sql("SELECT number FROM \"SalesOrder\" WHERE id = ? AND"
                + " \"organizationId\" = ?").params(d.get("salesOrderId"), org).query(String.class).optional().orElse(null);
        String receivedBy = d.get("createdById") == null ? null : jdbc.sql("SELECT trim(\"firstName\" || ' ' ||"
                + " coalesce(\"lastName\", '')) FROM \"User\" WHERE id = ?").param(d.get("createdById")).query(String.class)
                .optional().orElse(null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> apps = (List<Map<String, Object>>) d.get("applications");
        List<CustomerDepositReceiptPdf.HistoryRow> history = apps.stream().map(a -> new CustomerDepositReceiptPdf.HistoryRow(
                day(a.get("createdAt")), switch (String.valueOf(a.get("kind"))) {
                    case "refund" -> "Refund";
                    case "deduction" -> "Deducted on invoice " + (a.get("documentNumber") == null ? ""
                            : a.get("documentNumber"));
                    case "credit_note" -> "Credited by " + (a.get("documentNumber") == null ? "" : a.get("documentNumber"));
                    default -> "Applied to invoice " + (a.get("documentNumber") == null ? "" : a.get("documentNumber"));
                }, SqlRows.dec(a, "amount"),
                a.get("reversedAt") != null)).toList();
        String source = switch (String.valueOf(d.get("source"))) {
            case "down_payment_invoice" -> "Down payment (invoice " + (d.get("reference") == null ? "" : d.get("reference"))
                    + ")";
            default -> "Advance / deposit";
        };
        String cur = currencyOf(d);
        String exchangeNote = null;
        if (!cur.equals(fxRates.base())) {
            java.text.DecimalFormat f = new java.text.DecimalFormat("#,##0.##", java.text.DecimalFormatSymbols.getInstance(
                    java.util.Locale.US));
            exchangeNote = "1 " + cur + " = " + f.format(SqlRows.dec(d, "exchangeRate")) + " " + fxRates.base() + " ("
                    + fxRates.base() + " " + f.format(SqlRows.dec(d, "baseAmount")) + ")";
        }
        return new CustomerDepositReceiptPdf.Receipt(b, str(d.get("number")), day(d.get("receivedDate")),
                str(d.get("status")), partner == null ? "" : str(partner.get("name")), partner == null ? null
                        : (String) partner.get("code"), partner == null ? null : (String) partner.get("taxNumber"), order,
                source, methodLabel((String) d.get("paymentMethod")), "down_payment_invoice".equals(d.get("source"))
                        ? null : (String) d.get("reference"), (String) d.get("notes"), cur, SqlRows.dec(d, "amount"),
                SqlRows.dec(d,
                                        "appliedAmount"), SqlRows.dec(d, "refundedAmount"), SqlRows.dec(d, "available"),
                receivedBy, history, exchangeNote);
    }

    private static CustomerDepositReceiptPdf.Header header(Map<String, Object> o) {
        String name = o == null ? "ERP" : str(o.get("name"));
        List<String> lines = new ArrayList<>();
        if (o != null && o.get("receiptHeader") instanceof tools.jackson.databind.JsonNode n) {
            if (n.hasNonNull("businessName") && !n.get("businessName").asString().isBlank()) {
                name = n.get("businessName").asString();
            }
            for (String k : List.of("addressLine1", "addressLine2", "phone")) {
                if (n.hasNonNull(k) && !n.get(k).asString().isBlank()) {
                    lines.add(n.get(k).asString());
                }
            }
            if (n.hasNonNull("taxId") && !n.get("taxId").asString().isBlank()) {
                lines.add("TIN: " + n.get("taxId").asString());
            }
        }
        return new CustomerDepositReceiptPdf.Header(name, lines);
    }

    private static String methodLabel(String m) {
        if (m == null) {
            return null;
        }
        return switch (m) {
            case "bank" -> "Bank transfer";
            case "cash" -> "Cash";
            case "cheque" -> "Cheque";
            case "mobile_money" -> "Mobile money";
            default -> m.replace('_', ' ');
        };
    }

    private static String day(Object v) {
        if (v == null) {
            return "";
        }
        if (v instanceof Instant i) {
            return BusinessZone.day(i).toString();
        }
        if (v instanceof java.sql.Timestamp t) {
            return BusinessZone.day(t.toLocalDateTime().toInstant(ZoneOffset.UTC)).toString();
        }
        String s = v.toString();
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    private static String str(Object v) {
        return v == null ? "" : v.toString();
    }

    /** Unapplied deposit balance of a customer (credit exposure bucket D). */
    @Transactional(readOnly = true)
    public BigDecimal openBalance(String partnerId) {
        // functional value at each deposit's own rate (ADR-S080)
        return jdbc.sql("SELECT COALESCE(sum((amount - \"appliedAmount\" - \"refundedAmount\") * \"exchangeRate\"), 0) FROM"
                + " \"CustomerDeposit\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND status = 'open'").params(org(),
                        partnerId)
                .query(BigDecimal.class).single();
    }

    private Map<String, Object> lock(String id) {
        Map<String, Object> d = SqlRows.one(jdbc.sql("SELECT * FROM \"CustomerDeposit\" WHERE id = ? AND \"organizationId\" ="
                + " ? FOR UPDATE").params(id, org()));
        if (d == null) {
            throw ApiException.notFound("Deposit not found");
        }
        return d;
    }
}
