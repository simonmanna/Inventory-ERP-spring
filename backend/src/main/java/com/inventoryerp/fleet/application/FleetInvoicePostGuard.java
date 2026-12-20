package com.inventoryerp.fleet.application;

import com.inventoryerp.invoicing.application.InvoicePostGuard;
import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Phase A A4: a Fleet goods invoice may not post while it invoices more than its delivery orders accepted. An invoice
 * whose goods are still on an open delivery order may not be cancelled: the cancel returns the stock the invoice issued,
 * and the trips would then leave without any stock issue.
 */
@Component
class FleetInvoicePostGuard implements InvoicePostGuard {

    private final DeliveryInvoicing ledger;

    FleetInvoicePostGuard(DeliveryInvoicing ledger) {
        this.ledger = ledger;
    }

    @Override
    public void beforePost(String documentId) {
        List<String> problems = ledger.postProblems(documentId);
        if (!problems.isEmpty()) {
            throw ApiException.conflict(problems.getFirst() + "; cancel this draft and invoice the delivery order again");
        }
    }

    @Override
    public void beforeCancel(String documentId) {
        String open = ledger.openInvoicedDelivery(documentId);
        if (open != null) {
            throw ApiException.conflict("Delivery order " + open + " still carries the goods of this invoice; finish or"
                    + " cancel it first");
        }
    }
}
