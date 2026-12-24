package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.DocumentReversalService;
import com.inventoryerp.accounting.application.DocumentReversalService.Recording;
import com.inventoryerp.invoicing.application.DocumentBuilderService.HeaderInput;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.OpeningInvoiceService.OldBalance;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.kernel.workflow.WorkflowService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * ADR-S108: what is still owed to a supplier from the old books, one old bill or an old total. The mirror image of
 * {@link OpeningInvoiceService}: an open item like any bill, so payments, ageing and statements work on it, but no
 * purchase. Its number is that of its opening balance entry, its other side is Opening Balance Equity, and nothing a
 * new bill does happens: no match with a receipt, no approval of its own, no tax, no invoice in a sister company.
 *
 * <p>Posted and reversed only by {@link OpeningBalanceEntryService}, in its transaction, or cancelled on its own like
 * any bill ({@link VendorBillService#cancel(String, String)}).
 */
@Service
class OpeningBillService {

    private final JdbcClient jdbc;
    private final DocumentBuilderService builder;
    private final VendorBillService bills;
    private final WorkflowService workflow;
    private final DocumentReversalService reversals;

    OpeningBillService(JdbcClient jdbc, DocumentBuilderService builder, VendorBillService bills,
            WorkflowService workflow, DocumentReversalService reversals) {
        this.jdbc = jdbc;
        this.builder = builder;
        this.bills = bills;
        this.workflow = workflow;
        this.reversals = reversals;
    }

    /** Create and post it; returns the document's id and {@code journalEntryId}. */
    Map<String, Object> post(OldBalance b) {
        String org = TenantContext.organizationId();
        Map<String, Object> draft = builder.createDocument("vendor_bill", new SourceRef.OpeningBalance(b.batchId()),
                new HeaderInput(b.partnerId(), JsonConfig.toJsIso(b.at()), b.dueDate() == null ? null
                        : b.dueDate().toString(), null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, b.currencyCode(), b.currencyCode() == null ? null : b.exchangeRate(),
                        b.reference(), b.notes(), null, OpeningBalanceService.SOURCE, b.branchId()),
                List.of(LineInput.of(null, null, b.reference() == null ? "Balance from the previous system"
                        : "Bill " + b.reference() + " from the previous system", BigDecimal.ONE, b.amount(),
                        BigDecimal.ZERO, null, null)));
        String id = (String) draft.get("id");
        jdbc.sql("UPDATE \"Document\" SET \"documentNumber\" = ?, \"sourceId\" = ? WHERE id = ? AND \"organizationId\""
                + " = ?").params(b.number(), b.batchId(), id, org).update();
        workflow.transition("vendor_bill", id, OpeningInvoiceService.POST, Obj.of("openingBalanceId", b.batchId()),
                builder.document(id));
        return Obj.of("id", id, "journalEntryId", jdbc.sql("SELECT \"journalEntryId\" FROM \"Document\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(id, org).query(String.class).single());
    }

    /** Reverse it: refused while a payment, a debit note, a claim or a write-off is settled against it. */
    void cancel(String id, String reason) {
        String org = TenantContext.organizationId();
        // Lock before reading what is settled against it: a payment locks the bill too.
        jdbc.sql("SELECT id FROM \"Document\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(id, org)
                .query().listOfRows();
        Map<String, Object> doc = builder.document(id, "vendor_bill");
        String number = (String) doc.get("documentNumber");
        bills.assertNothingSettled(id, number);
        workflow.transition("vendor_bill", id, OpeningInvoiceService.CANCEL, Obj.of("reason", reason), doc);
        reversals.record(new Recording("vendor_bill", id, number, (String) doc.get("partnerId"), reason, "Document",
                List.of("vendor_bill"), List.of(), List.of()));
    }
}
