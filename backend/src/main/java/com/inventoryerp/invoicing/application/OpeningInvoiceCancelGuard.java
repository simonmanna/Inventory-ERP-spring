package com.inventoryerp.invoicing.application;

import org.springframework.stereotype.Component;

/**
 * ADR-S108: an old invoice can also be cancelled on its own, like any invoice. Then its line of the opening balance
 * entry is reversed too, so the old number can be entered again. Not after the migration is finished.
 */
@Component
class OpeningInvoiceCancelGuard implements InvoicePostGuard {

    private final OpeningBalanceEntryService entries;

    OpeningInvoiceCancelGuard(OpeningBalanceEntryService entries) {
        this.entries = entries;
    }

    @Override
    public void beforePost(String documentId) {
        // An opening invoice is posted with its entry and never comes here.
    }

    @Override
    public void beforeCancelLocks(String documentId) {
        entries.beforeInvoiceCancelled(documentId);
    }

    @Override
    public void afterCancel(String documentId) {
        entries.invoiceCancelled(documentId);
    }
}
