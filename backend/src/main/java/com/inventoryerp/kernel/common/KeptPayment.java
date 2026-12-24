package com.inventoryerp.kernel.common;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * ADR-S106 rule 12: a payment that the web till kept on the device because it got no answer, and that is sent again now
 * ({@value #RECORDED_AT_HEADER}). The cashier has given the change and the customer has left, so what the till showed
 * holds: its rates, and what its drawers gave. The sale itself is checked like that of any other request; only an op of
 * a registered device ({@link OfflineReplay}) is not.
 */
public final class KeptPayment {

    /** When the till recorded the payment, an ISO-8601 instant. Sent with every attempt after the first. */
    public static final String RECORDED_AT_HEADER = "X-Offline-Recorded-At";

    private KeptPayment() {}

    /** Whether the money of the current work changed hands before the request that books it. */
    public static boolean moneyMoved() {
        return OfflineReplay.active() || RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes r
                && r.getRequest().getHeader(RECORDED_AT_HEADER) != null;
    }
}
