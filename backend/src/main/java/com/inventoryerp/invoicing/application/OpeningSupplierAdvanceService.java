package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.DocumentReversalService;
import com.inventoryerp.accounting.application.DocumentReversalService.Recording;
import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.invoicing.application.OpeningInvoiceService.OldBalance;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.workflow.WorkflowService;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * ADR-S108: money a supplier got in advance before this system. It becomes what any advance to a supplier is here, a
 * payment with nothing allocated yet, so it is used on a later bill in the ordinary way
 * ({@link PaymentService#allocateAdvance}). But no money leaves now: its other side is Opening Balance Equity, and its
 * method ({@link OpeningDocument#PAYMENT_METHOD}) keeps it out of everything that says what was paid.
 *
 * <p>Posted and reversed only by {@link OpeningBalanceEntryService}, in its transaction, or voided on its own like any
 * payment ({@link PaymentService#voidPayment}), which also gives back what it was used on.
 */
@Service
class OpeningSupplierAdvanceService {

    private final JdbcClient jdbc;
    private final OpeningEntries openings;
    private final AccountDeterminationService determination;
    private final WorkflowService workflow;
    private final DocumentReversalService reversals;
    private final AuditService audit;

    OpeningSupplierAdvanceService(JdbcClient jdbc, OpeningEntries openings, AccountDeterminationService determination,
            WorkflowService workflow, DocumentReversalService reversals, AuditService audit) {
        this.jdbc = jdbc;
        this.openings = openings;
        this.determination = determination;
        this.workflow = workflow;
        this.reversals = reversals;
        this.audit = audit;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * Dr payable of the supplier / Cr Opening Balance Equity, with an open payment. Returns the payment's id and
     * {@code journalEntryId}.
     */
    Map<String, Object> post(OpeningEntries.Target target, OldBalance b) {
        boolean foreign = b.currencyCode() != null;
        BigDecimal rate = foreign ? b.exchangeRate() : BigDecimal.ONE;
        BigDecimal base = b.amount().multiply(rate).setScale(6, RoundingMode.HALF_UP);
        String id = UUID.randomUUID().toString();
        String text = OpeningInvoiceService.text(b.number(), b.reference());
        String payable = determination.payableAccount(jdbc.sql("SELECT \"payableAccountId\" FROM \"Partner\" WHERE id"
                        + " = ? AND \"organizationId\" = ?").params(b.partnerId(), org())
                .query((rs, n) -> java.util.Optional.ofNullable(rs.getString(1))).single().orElse(null));
        Line advance = new Line(payable, base, null, b.partnerId(), text, null, null, null);
        Line equity = new Line(target.equityAccountId(), null, base, b.partnerId(), text, null, null, null);
        String fx = JsNumbers.dec(b.amount());
        Map<String, Object> entry = openings.post(target, PostingRequest.of(target.journalCode(), b.at(), text,
                "payment", id, "payment:" + id, foreign ? List.of(advance.inCurrency(b.currencyCode(), fx),
                        equity.inCurrency(b.currencyCode(), fx)) : List.of(advance, equity)));
        jdbc.sql("INSERT INTO \"Payment\" (id, \"organizationId\", \"paymentNumber\", direction, \"partnerId\","
                        + " \"paymentDate\", \"paymentMethod\", \"accountId\", \"currencyId\", \"exchangeRate\","
                        + " \"rateSource\", amount, \"allocatedAmount\", \"unallocatedAmount\", reference, status,"
                        + " \"branchId\", \"journalEntryId\", \"createdBy\", \"createdAt\", \"updatedAt\") VALUES (?,"
                        + " ?, ?, 'outbound', ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 'posted', ?, ?, ?, now(), now())")
                .params(id, org(), b.number(), b.partnerId(), SqlRows.ts(b.at()), OpeningDocument.PAYMENT_METHOD,
                        target.equityAccountId(), b.currencyCode(), rate, foreign ? "document" : null, b.amount(),
                        b.amount(), b.reference(), b.branchId(), entry.get("id"), TenantContext.userId()).update();
        audit.recordInTx(AuditInput.of("Payment", id, "create", null, Obj.of("paymentNumber", b.number(), "direction",
                "outbound", "amount", JsNumbers.dec(b.amount()), "partnerId", b.partnerId(), "source",
                OpeningDocument.SOURCE)));
        return Obj.of("id", id, "journalEntryId", entry.get("id"));
    }

    /** Undo {@link #post} with the reversal of its opening balance entry, while nothing of the advance is used. */
    void cancel(String id, String reason) {
        // Lock before reading what it was used on: using it on a bill locks the payment too.
        Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT * FROM \"Payment\" WHERE id = ? AND \"organizationId\" ="
                + " ? FOR UPDATE").params(id, org()));
        String number = (String) p.get("paymentNumber");
        if (SqlRows.dec(p, "allocatedAmount").signum() > 0) {
            List<String> bills = jdbc.sql("SELECT d.\"documentNumber\" FROM \"PaymentAllocation\" a JOIN \"Document\" d"
                    + " ON d.id = a.\"documentId\" WHERE a.\"paymentId\" = ? AND a.\"organizationId\" = ? ORDER BY"
                    + " a.\"createdAt\", d.\"documentNumber\"").params(id, org()).query(String.class).list();
            throw ApiException.badRequest("Advance " + number + " cannot be reversed: "
                    + OpeningBalanceChecks.readable(SqlRows.dec(p, "allocatedAmount")) + " of it was used on "
                    + String.join(", ", bills.stream().distinct().toList()) + ". Void it on its payment page: that"
                    + " opens the bill again.");
        }
        workflow.transition("payment", id, OpeningInvoiceService.CANCEL, Obj.of("reason", reason), p);
        reversals.record(new Recording("payment", id, number, (String) p.get("partnerId"), reason, "Payment",
                List.of("payment"), List.of(), List.of()));
    }
}
