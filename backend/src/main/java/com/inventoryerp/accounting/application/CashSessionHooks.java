package com.inventoryerp.accounting.application;

/**
 * Hooks the POS module registers into the cash-session service without a module cycle (Nest
 * {@code registerStockPostingDrainer} and the lazily imported {@code PosReportsService.zReport}).
 */
public interface CashSessionHooks {

    /** Post this shift's queued stock deductions now (best-effort). */
    default void drainStockPostings(String cashSessionId) {}

    /**
     * POS readiness W2 (2026-12-14): whether this organisation's tills close blind (the POS {@code blindClose}
     * capability). A cashier then never gets the cash an open drawer should hold from the server.
     */
    default boolean blindClose() {
        return false;
    }

    /**
     * Till rehearsal (2026-12-22): whether the organisation's tills are a counter shop's, each selling for itself. A shift
     * then answers for its own parked sales, not for those of the whole branch.
     */
    default boolean counterShop(String organizationId) {
        return false;
    }

    /** Generate (and persist) the Z-report snapshot of a closed session; {@code false} when unavailable. */
    default boolean generateZReport(String cashSessionId) {
        return false;
    }
}
