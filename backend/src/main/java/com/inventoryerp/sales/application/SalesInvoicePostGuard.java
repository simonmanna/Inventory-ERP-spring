package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;

import com.inventoryerp.invoicing.application.InvoicePostGuard;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Phase A A4: a sales-order invoice may not post while an order line it carries is invoiced (drafts included) beyond
 * what the line may be invoiced for — e.g. a claim raised after the draft lowered the accepted quantity.
 *
 * <p>Sales readiness R1 (B1): the guard is the final boundary for every generated invoice. A sales-order invoice's lines
 * must equal the order lines they are linked to; a branch cash sale's invoice lines must equal the sale's frozen lines.
 */
@Component
class SalesInvoicePostGuard implements InvoicePostGuard {

    private final SalesBillingService billing;
    private final SalesDb db;
    private final SaleDocumentFiscalService documentFiscal;

    SalesInvoicePostGuard(SalesBillingService billing, SalesDb db, SaleDocumentFiscalService documentFiscal) {
        this.billing = billing;
        this.db = db;
        this.documentFiscal = documentFiscal;
    }

    @Override
    public void lockSource(String documentId) {
        billing.lockSaleOf(documentId);
    }

    @Override
    public void beforePost(String documentId) {
        List<String> problems = new ArrayList<>(billing.postProblems(documentId));
        if (!problems.isEmpty()) {
            throw ApiException.conflict(problems.getFirst() + "; cancel this draft and invoice the order again");
        }
    }

    /**
     * ADR-S094 C1b: register a down payment's deposit, or consume the deposits a final invoice deducts. C4b: queue the
     * fiscal registration of an order-type Sale's invoice.
     */
    @Override
    public void afterPost(String documentId) {
        billing.afterPost(documentId);
        documentFiscal.invoicePosted(documentId);
    }

    /**
     * ADR-S094 C4b: a registered invoice is credited, not cancelled (checked first). C2b: the revenue a cancelled
     * invoice deferred is dropped with its journal entry.
     */
    @Override
    public void afterCancel(String documentId) {
        documentFiscal.invoiceCancelled(documentId);
        billing.afterCancel(documentId);
    }

    /** ADR-S094 C4b: queue the fiscal credit note of a credit note on a registered sale invoice. */
    @Override
    public void afterCreditNotePost(String creditNoteId) {
        documentFiscal.creditNotePosted(creditNoteId);
    }
}
