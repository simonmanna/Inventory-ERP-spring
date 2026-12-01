package com.inventoryerp.pos.application;

import java.util.Map;

/**
 * R-series (docs/spec/pos-retail.md "EFRIS"): the fiscal outbox as POS sees it. Implemented by the sales module's
 * fiscal service (sales already depends on POS, so POS names the port and sales fills it).
 */
public interface PosFiscalPort {

    /**
     * Queue {@code operation} ({@code issue}, or {@code credit_note} with {@code originalInvoiceId} in the payload) for a
     * POS invoice in the current transaction; null when the organisation has no fiscal provider.
     */
    Map<String, Object> requestForPosInvoice(String invoiceId, String operation, Map<String, Object> payload,
            String reason);

    /** The invoice's latest fiscal issue ({@code status, fdn, verificationCode, qrCode}), or null. */
    Map<String, Object> posFiscal(String invoiceId);

    /** Every fiscal operation of the invoice, oldest first. */
    java.util.List<Map<String, Object>> posOperations(String invoiceId);

    /** Send open operations again; queue a failed issue / credit note once more. */
    java.util.List<Map<String, Object>> posRetry(String invoiceId);

    /** Reconcile an operation whose outcome is unknown ({@code resolution}: issued | not_received). */
    Map<String, Object> posResolve(String invoiceId, String fiscalId, Map<String, Object> in);

    /** The organisation's POS fiscal operations: {@code open} (default), {@code failed} or {@code all}. */
    java.util.List<Map<String, Object>> posQueue(String status);
}
