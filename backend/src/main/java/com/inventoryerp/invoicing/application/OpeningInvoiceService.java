package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.DocumentReversalService;
import com.inventoryerp.accounting.application.DocumentReversalService.Recording;
import com.inventoryerp.invoicing.application.DocumentBuilderService.HeaderInput;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.kernel.workflow.WorkflowService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * ADR-S108: the receivable of a balance a customer brings from the old books, one old invoice or an old total. It is an
 * open item like any invoice, so statements, ageing and payments work on it. But it is no sale:
 * <ul>
 * <li>its number is that of its opening balance entry ({@code OB-2026-00007-1}), never a legal invoice number;
 * <li>its other side is Opening Balance Equity, and its line names no account, so a credit note made from it later is
 * an ordinary one of its own day;
 * <li>none of the facts of a new invoice are published: no message to the customer, no bill in a sister company,
 * nothing for the tax authority.
 * </ul>
 * Posted and reversed only by {@link OpeningBalanceEntryService}, which decides who may, in its transaction. The
 * invoice workflow has a transition of its own for each ({@link #POST}, {@link #CANCEL}).
 */
@Service
class OpeningInvoiceService {

    /** Workflow actions of an opening document; no permission of their own, and no other document has them. */
    static final String POST = "post_opening";

    static final String CANCEL = "cancel_opening";

    /**
     * One old balance to post.
     *
     * @param number its number in the opening balance entry {@code batchId}
     * @param amount in {@code currencyCode} (null = the company's currency), worth {@code exchangeRate} each
     * @param at the posting time of the entry; the customer's tie-out reads the document date, so both are the same
     * @param dueDate as in the old books; null = never overdue
     * @param reference the old invoice number, or null for an old total
     */
    record OldBalance(String batchId, String number, String partnerId, BigDecimal amount, String currencyCode,
            BigDecimal exchangeRate, Instant at, LocalDate dueDate, String reference, String notes, String branchId) {}

    private final JdbcClient jdbc;
    private final DocumentBuilderService builder;
    private final InvoiceService invoices;
    private final WorkflowService workflow;
    private final DocumentReversalService reversals;

    OpeningInvoiceService(JdbcClient jdbc, DocumentBuilderService builder, InvoiceService invoices,
            WorkflowService workflow, DocumentReversalService reversals) {
        this.jdbc = jdbc;
        this.builder = builder;
        this.invoices = invoices;
        this.workflow = workflow;
        this.reversals = reversals;
    }

    /** What the journal says about an old balance. */
    static String text(String number, String reference) {
        return "Opening balance " + number + (reference == null || reference.isBlank() ? "" : " (" + reference + ")");
    }

    /** Create and post it; returns the document's id and {@code journalEntryId}. */
    Map<String, Object> post(OldBalance b) {
        String org = TenantContext.organizationId();
        Map<String, Object> draft = builder.createDocument("sales_invoice", new SourceRef.OpeningBalance(b.batchId()),
                new HeaderInput(b.partnerId(), JsonConfig.toJsIso(b.at()), b.dueDate() == null ? null
                        : b.dueDate().toString(), null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, b.currencyCode(), b.currencyCode() == null ? null : b.exchangeRate(),
                        b.reference(), b.notes(), null, OpeningBalanceService.SOURCE, b.branchId()),
                List.of(LineInput.of(null, null, b.reference() == null ? "Balance from the previous system"
                        : "Invoice " + b.reference() + " from the previous system", BigDecimal.ONE, b.amount(),
                        BigDecimal.ZERO, null, null)));
        String id = (String) draft.get("id");
        jdbc.sql("UPDATE \"Document\" SET \"documentNumber\" = ?, \"sourceId\" = ? WHERE id = ? AND \"organizationId\""
                + " = ?").params(b.number(), b.batchId(), id, org).update();
        workflow.transition("invoice", id, POST, Obj.of("openingBalanceId", b.batchId()), builder.document(id));
        return Obj.of("id", id, "journalEntryId", jdbc.sql("SELECT \"journalEntryId\" FROM \"Document\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(id, org).query(String.class).single());
    }

    /** Reverse it: refused while a payment, an advance, a debit note or a credit note is settled against it. */
    void cancel(String id, String reason) {
        String org = TenantContext.organizationId();
        // Lock before reading what is settled against it: a payment and a credit note lock the invoice too.
        jdbc.sql("SELECT id FROM \"Document\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org)
                .query().listOfRows();
        Map<String, Object> doc = builder.document(id, "sales_invoice");
        String number = (String) doc.get("documentNumber");
        invoices.assertNothingSettled(id, number);
        workflow.transition("invoice", id, CANCEL, Obj.of("reason", reason), doc);
        reversals.record(new Recording("sales_invoice", id, number, (String) doc.get("partnerId"), reason, "Document",
                List.of("invoice"), List.of(), List.of()));
    }
}
