package com.inventoryerp.invoicing.application;

/**
 * Phase A A4 (plan §5, defence in depth): a module that allocates delivered goods to invoices rechecks a document
 * issued by a delivery ({@code data.stockIssuedBy}) just before it posts, and throws an {@code ApiException} when the
 * document would invoice more than is invoiceable. Invoicing calls every guard and depends on none of them.
 */
public interface InvoicePostGuard {

    /**
     * Lock order (IPR LK-3, ADR-S094 C2b): called in the transaction that posts or cancels an invoice or posts a credit
     * note, after its approval gate and before a row is locked or a number is taken. A module that writes against its
     * own record at the end of it (a fiscal document of the sale) locks that record here, so every command takes the
     * source before the document, its number and the ledger.
     */
    default void lockSource(String documentId) {}

    /** Called inside the posting transaction, before the workflow transition. */
    void beforePost(String documentId);

    /**
     * ADR-S094 C1b: called inside the posting transaction right after the workflow transition (the document is posted
     * and journalled), for the same documents as {@link #beforePost}: a module books what the post settles, such as the
     * deposits its deductions consume. Throwing rolls the post back.
     */
    default void afterPost(String documentId) {}

    /**
     * ADR-S094 C2b: called inside the cancelling transaction of a posted invoice, right after the workflow reversed its
     * journal entry: a module reverses what it booked for the post (a revenue deferral). Throwing rolls the cancel back.
     */
    default void afterCancel(String documentId) {}

    /**
     * ADR-S108: called inside the cancelling transaction of a posted invoice before anything is locked. A module that
     * always locks a row of its own before its invoices does so here too; otherwise a cancel and that module could each
     * hold what the other needs. Throwing refuses the cancel.
     */
    default void beforeCancelLocks(String documentId) {}

    /**
     * Called inside the cancelling transaction of a posted invoice, once its row is locked and before anything is
     * reversed: a module refuses the cancel while something still depends on the posted invoice. Throwing rolls back.
     */
    default void beforeCancel(String documentId) {}

    /**
     * ADR-S094 C4b: called inside the posting transaction of a credit note, after its journal entry, settlement and
     * restock: a module queues what the credit settles outside (the fiscal credit note of a sale invoice). Called for
     * every posted credit note. Throwing rolls the post back.
     */
    default void afterCreditNotePost(String creditNoteId) {}
}
