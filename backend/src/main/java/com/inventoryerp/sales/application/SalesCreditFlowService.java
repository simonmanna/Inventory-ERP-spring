package com.inventoryerp.sales.application;

import com.inventoryerp.invoicing.application.SourceRef;
import static com.inventoryerp.sales.application.SalesDb.NOW;
import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.accounting.application.ControlAccountGuards;
import com.inventoryerp.invoicing.application.CreditNoteService;
import com.inventoryerp.invoicing.application.CreditNoteService.CreditNoteInput;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.InvoiceDeliveryService;
import com.inventoryerp.invoicing.application.PaymentService;
import com.inventoryerp.invoicing.application.PaymentService.PaymentInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Credit as its own flow (SG-7): a credit note with or without a return, allocating open credit to invoices, refunding
 * it, and writing a receivable off. All of it goes through {@link CreditNoteService} and {@link PaymentService}.
 */
@Service
public class SalesCreditFlowService {

    static final Set<String> TYPES = Set.of("return", "price_adjustment", "goodwill", "billing_error", "write_off");

    /**
     * ADR-S094 §7.3: a credit note's kind ({@code quantity}: reduces the credited quantity of sale lines, with a return
     * or a write-off; {@code value}: amount only). Parameters: kind, document id, organization id.
     */
    static final String MARK_KIND = "UPDATE \"Document\" SET data = COALESCE(data, '{}'::jsonb) || jsonb_build_object("
            + "'creditKind', ?::text) WHERE id = ? AND \"organizationId\" = ?";

    private final SalesDb db;
    private final CreditNoteService creditNotes;
    private final PaymentService payments;
    private final InvoiceDeliveryService delivery;
    private final SalesSettingsService settings;
    private final AuditService audit;

    public SalesCreditFlowService(SalesDb db, CreditNoteService creditNotes, PaymentService payments,
            InvoiceDeliveryService delivery, SalesSettingsService settings, AuditService audit) {
        this.db = db;
        this.creditNotes = creditNotes;
        this.payments = payments;
        this.delivery = delivery;
        this.settings = settings;
        this.audit = audit;
    }

    private SalesOutcomeService outcome;
    private SalesBillingService billing;
    private ApprovalsService approvals;
    private SegregationOfDutiesService sod;
    private TransactionTemplate newTx;

    /** Approval type of paying a credit note's credit back to the customer (SF-21; inactive until configured). */
    public static final String REFUND_APPROVAL = "sales_credit_refund";

    /** SF-21 / SF-22: the approval engine, separation of duties and a new transaction for refused requests. */
    @org.springframework.beans.factory.annotation.Autowired
    void setControls(ApprovalsService approvals, SegregationOfDutiesService sod, PlatformTransactionManager txm) {
        this.approvals = approvals;
        this.sod = sod;
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** ADR-S094 §7.3: a credit posted from a sales command refreshes the sale it touches, in the same transaction. */
    @org.springframework.beans.factory.annotation.Autowired
    void setOutcome(SalesOutcomeService outcome, @org.springframework.context.annotation.Lazy SalesBillingService billing) {
        this.outcome = outcome;
        this.billing = billing;
    }

    private void refreshSales(String documentId) {
        outcome.ordersOf(documentId).forEach(billing::recomputeInvoiced);
    }

    /** Credit notes, newest first. {@code open=true} keeps those with credit left. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(Map<String, String> q) {
        List<Object> params = new ArrayList<>(List.of(org()));
        String where = " WHERE d.\"organizationId\" = ? AND d.\"documentType\"::text = 'credit_note'";
        if (!blank(q.get("partnerId"))) {
            where += " AND d.\"partnerId\" = ?";
            params.add(q.get("partnerId"));
        }
        if ("true".equals(q.get("open"))) {
            where += " AND d.status::text = 'posted' AND d.\"amountResidual\" > 0";
        }
        return db.rows("SELECT d.id, d.\"documentNumber\", d.status::text AS status, d.\"issueDate\", d.\"totalAmount\", d.\"amountResidual\","
                + " d.\"partnerId\", p.name AS \"partnerName\", d.data->>'creditType' AS \"creditType\", d.reference FROM \"Document\" d LEFT JOIN"
                + " \"Partner\" p ON p.id = d.\"partnerId\"" + where + " ORDER BY d.\"createdAt\" DESC LIMIT 300", params);
    }

    /** A posted credit note without a return: {@code partnerId, invoiceId?, type, reason, lines[]}. Stock does not move. */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> create(Map<String, Object> in) {
        String partner = str(in.get("partnerId"));
        if (blank(partner) || !db.exists("Partner", partner)) {
            throw ApiException.notFound("Partner not found");
        }
        String type = blank(str(in.get("type"))) ? "price_adjustment" : str(in.get("type"));
        if (!TYPES.contains(type) || "write_off".equals(type)) {
            throw ApiException.badRequest("type must be one of: billing_error, goodwill, price_adjustment, return");
        }
        String reason = str(in.get("reason"));
        if (blank(reason)) {
            throw ApiException.badRequest("reason should not be empty");
        }
        List<Map<String, Object>> raw = in.get("lines") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
        if (raw.isEmpty()) {
            throw ApiException.badRequest("Add at least one line");
        }
        String invoiceId = str(in.get("invoiceId"));
        if ("return".equals(type) && !blank(invoiceId) && db.count("SELECT count(*) FROM \"SalesInvoiceLink\" WHERE"
                + " \"documentId\" = ? AND \"organizationId\" = ? AND kind = 'regular'", List.of(invoiceId, org())) > 0) {
            // ADR-S094 §7.3: returned goods of a sale come back through a sales return, so stock and quantities follow
            throw ApiException.badRequest("Goods returned on a sales order are credited through a sales return, so the"
                    + " stock and the order quantities follow");
        }
        String account = "return".equals(type) ? str(settings.settings().get("salesReturnsAccountId")) : null;
        List<LineInput> lines = new ArrayList<>();
        for (Map<String, Object> r : raw) {
            lines.add(new LineInput(blank(str(r.get("productId"))) ? null : str(r.get("productId")), null, null, null,
                    blank(str(r.get("accountId"))) ? account : str(r.get("accountId")), blank(str(r.get("description"))) ? reason
                            : str(r.get("description")), r.get("quantity") == null ? BigDecimal.ONE : dec(r.get("quantity")),
                    dec(r.get("unitPrice")), dec(r.get("discountPercent")), null, null, null, "manual", blank(str(r.get("taxId"))) ? null
                            : str(r.get("taxId")), null, Boolean.TRUE.equals(r.get("taxInclusive"))));
        }
        return post(partner, str(in.get("invoiceId")), type, reason, lines);
    }

    private Map<String, Object> post(String partner, String invoiceId, String type, String reason, List<LineInput> lines) {
        Map<String, Object> cn = creditNotes.create(new CreditNoteInput(partner, LocalDate.now(BusinessZone.get()).toString(), null, null, reason,
                blank(invoiceId) ? null : invoiceId, lines), new SourceRef.CreditFor(blank(invoiceId) ? null : invoiceId, "sales"));
        String id = str(cn.get("id"));
        markType(id, type);
        audit.recordWithCommand(AuditInput.of("Document", id, "create", null, Obj.of("creditType", type, "reason", reason)));
        // SF-21 / SF-22: when a credit_note approval workflow covers this credit (type, amount), it is kept as a draft
        // with its approval request, both committed; it is posted once approved (postDraft).
        Map<String, Object> draft = creditNotes.findOne(id);
        Map<String, Object> snapshot = Obj.of("amount", JsNumbers.js(functional(draft)), "partnerId", partner,
                "creditType", type, "document", "credit note " + draft.get("documentNumber"));
        if (approvals != null && approvals.wouldRequireApproval("credit_note", snapshot)) {
            Map<String, Object> gate = approvals.checkOrRequestApproval("credit_note", id, snapshot);
            draft.put("needsApproval", true);
            draft.put("approvalRequestId", gate == null ? null : gate.get("requestId"));
            return draft;
        }
        creditNotes.post(id, "none");
        refreshSales(id);
        return creditNotes.findOne(id);
    }

    private static BigDecimal functional(Map<String, Object> doc) {
        BigDecimal rate = doc.get("exchangeRate") == null ? BigDecimal.ONE : dec(doc.get("exchangeRate"));
        return dec(doc.get("totalAmount")).multiply(rate.signum() > 0 ? rate : BigDecimal.ONE);
    }

    /**
     * SF-22: post a sales credit kept as a draft for approval (refused with the request id while it is pending). Posts
     * without restocking, as the credit was raised: goods come back through a sales return.
     */
    @Transactional
    public Map<String, Object> postDraft(String id) {
        Map<String, Object> cn = db.row("SELECT status::text AS status, data->>'creditType' AS \"creditType\" FROM"
                + " \"Document\" WHERE id = ? AND \"organizationId\" = ? AND \"documentType\"::text = 'credit_note' FOR"
                + " UPDATE", id, org());
        if (cn == null || blank(str(cn.get("creditType")))) {
            throw ApiException.notFound("Credit note not found");
        }
        if (!"draft".equals(cn.get("status"))) {
            throw ApiException.badRequest("Only a draft credit note can be posted");
        }
        creditNotes.post(id, "none");
        audit.recordWithCommand(AuditInput.of("Document", id, "approve", null, Obj.of("posted", true)));
        refreshSales(id);
        return creditNotes.findOne(id);
    }

    /** The credit type, and the §7.3 kind it implies: a return credits quantity, the other types value. */
    void markType(String id, String type) {
        db.update("UPDATE \"Document\" SET data = COALESCE(data, '{}'::jsonb) || jsonb_build_object('creditType', ?::text),"
                + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?", type, id, org());
        db.update(MARK_KIND, "return".equals(type) ? "quantity" : "value", id, org());
    }

    @Transactional
    public Map<String, Object> allocate(String id, String invoiceId, BigDecimal amount) {
        Map<String, Object> out = creditNotes.allocate(id, invoiceId, amount);
        refreshSales(id);
        refreshSales(invoiceId);
        return out;
    }

    /** Pay the credit left on a posted credit note back to the customer. */
    @Transactional
    public Map<String, Object> refund(String id, Map<String, Object> in) {
        Map<String, Object> cn = creditNotes.findOne(id);
        // SF-21: whoever raised the credit does not also pay it out (when the sales_return pair is on), and a refund
        // workflow, when configured, approves each refund once.
        Map<String, Object> maker = db.row("SELECT \"createdBy\", \"postedBy\" FROM \"Document\" WHERE id = ? AND"
                + " \"organizationId\" = ?", id, org());
        if (sod != null && maker != null) {
            sod.assertSeparated(SegregationOfDutiesService.SALES_RETURN, "Document", id,
                    java.util.Arrays.asList(str(maker.get("createdBy")), str(maker.get("postedBy"))));
        }
        String approvalId = refundApproval(id, cn, dec(cn.get("amountResidual")), str(in.get("paymentMethod")));
        BigDecimal open = creditNotes.takeOpenCredit(id).setScale(2, RoundingMode.HALF_UP);
        if (open.signum() <= 0) {
            throw ApiException.badRequest("This credit note has no credit left to refund");
        }
        if (approvalId != null) {
            approvals.consumeApproval(approvalId, "credit-refund:" + id);
        }
        Map<String, Object> p = payOut(id, str(cn.get("partnerId")), open, str(in.get("paymentMethod")),
                str(in.get("accountId")), decimal(in.get("exchangeRate")), "Refund of credit note " + cn.get("documentNumber"));
        audit.recordWithCommand(AuditInput.of("Document", id, "update", null, Obj.of("refund", JsNumbers.js(open), "paymentId", p.get("id"))));
        refreshSales(id);
        return Obj.of("creditNoteId", id, "refunded", JsNumbers.js(open), "paymentId", p.get("id"));
    }

    /** The approved refund request to consume, null when no workflow applies; 403 with the request id while pending. */
    private String refundApproval(String id, Map<String, Object> cn, BigDecimal amount, String method) {
        if (approvals == null) {
            return null;
        }
        BigDecimal rate = cn.get("exchangeRate") == null ? BigDecimal.ONE : dec(cn.get("exchangeRate"));
        Map<String, Object> snapshot = Obj.of("amount", JsNumbers.js(amount.multiply(rate.signum() > 0 ? rate
                : BigDecimal.ONE)), "partnerId", cn.get("partnerId"), "paymentMethod", blank(method) ? "bank" : method,
                "document", "credit note " + cn.get("documentNumber"));
        Map<String, Object> gate = newTx.execute(s -> approvals.checkOrRequestApproval(REFUND_APPROVAL, id, snapshot));
        if (gate == null) {
            return null;
        }
        if (Boolean.TRUE.equals(gate.get("needsApproval"))) {
            throw ApiException.forbidden("Credit refund requires approval. Request ID: " + gate.get("requestId")
                    + ". Please have an authorized person approve it via the approvals endpoint.");
        }
        return str(gate.get("requestId"));
    }

    /**
     * Pay {@code amount} of a credit note's taken credit back to the customer. FX-3: a foreign credit is refunded in its
     * own currency (stated {@code exchangeRate}, else the table), relieving the receivable at the credit's carrying rate
     * with realised FX; a functional credit is refunded as before.
     */
    public Map<String, Object> payOut(String creditNoteId, String partnerId, BigDecimal amount, String method,
            String accountId, BigDecimal exchangeRate, String reference) {
        String m = blank(method) ? "bank" : method;
        CreditNoteService.ForeignCredit fc = creditNotes.foreignCredit(creditNoteId);
        Map<String, Object> p = fc == null
                ? payments.createCustomerRefund(new PaymentInput(partnerId, LocalDate.now(BusinessZone.get()).toString(),
                        amount, m, accountId, reference, null, List.of(), null, true, null, null), true, true)
                : payments.createForeignCreditRefund(new PaymentInput(partnerId, LocalDate.now(BusinessZone.get())
                        .toString(), amount, m, accountId, reference, null, List.of(), null, true, null, null,
                        fc.currency(), exchangeRate), fc.carryingRate());
        // SF-28: a void of this refund gives the credit back to the note.
        db.update("INSERT INTO \"CreditNoteRefund\" (\"paymentId\", \"organizationId\", \"creditNoteId\", amount) VALUES (?,"
                + " ?, ?, ?)", p.get("id"), org(), creditNoteId, amount);
        return p;
    }

    private static BigDecimal decimal(Object v) {
        return v == null || v.toString().isBlank() ? null : new BigDecimal(v.toString());
    }

    /**
     * Write off an invoice's open balance, whole or part: a credit note against it, debiting the bad debt account. Tax is not
     * reversed: recovering output tax on bad debts follows local tax law and is a separate entry.
     */
    @Transactional
    public Map<String, Object> writeOff(String invoiceId, Map<String, Object> in) {
        Map<String, Object> inv = db.row("SELECT id, \"partnerId\", \"documentNumber\", \"amountResidual\", status::text AS status FROM"
                + " \"Document\" WHERE id = ? AND \"organizationId\" = ? AND \"documentType\"::text = 'sales_invoice' FOR UPDATE", invoiceId, org());
        if (inv == null) {
            throw ApiException.notFound("Invoice not found");
        }
        if (!"posted".equals(inv.get("status"))) {
            throw ApiException.badRequest("Only a posted invoice can be written off");
        }
        String reason = str(in.get("reason"));
        if (blank(reason)) {
            throw ApiException.badRequest("reason should not be empty");
        }
        BigDecimal open = dec(inv.get("amountResidual"));
        BigDecimal amount = in.get("amount") == null ? open : dec(in.get("amount"));
        if (amount.signum() <= 0 || amount.compareTo(open) > 0) {
            throw ApiException.badRequest("Amount must be between 0 and the open balance of " + open.stripTrailingZeros().toPlainString());
        }
        String account = !blank(str(in.get("accountId"))) ? str(in.get("accountId")) : str(settings.settings().get("badDebtAccountId"));
        if (blank(account)) {
            throw ApiException.badRequest("Set the bad debt account in Sales Settings first");
        }
        // Control-account policy (V518, "close now"): the write-off is a customer sub-ledger adjustment (a credit note
        // against the invoice: Cr AR for the customer, lowering the invoice residual); its other side is the bad debt
        // expense (or an allowance for doubtful debts), never a designated AR / AP control account (Dr AR / Cr AR, or
        // AR moved onto AP), and an existing, postable, active account.
        ControlAccountGuards.assertWriteOffAccount(db.jdbc(), org(), "Write-off account", account, true);
        LineInput line = new LineInput(null, null, null, null, account, "Write-off of " + inv.get("documentNumber") + ": " + reason,
                BigDecimal.ONE, amount, BigDecimal.ZERO, null, null, null, "manual", null, null, false);
        return post(str(inv.get("partnerId")), invoiceId, "write_off", reason, List.of(line));
    }

    @Transactional(readOnly = true)
    public byte[] pdf(String id) {
        return delivery.pdf(id).content();
    }
}
