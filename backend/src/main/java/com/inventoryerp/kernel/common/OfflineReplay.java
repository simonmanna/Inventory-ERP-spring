package com.inventoryerp.kernel.common;

import java.util.Set;
import java.util.function.Supplier;

/**
 * Phase I2 (owner decision 1, ADR-S072): marks work replaying a sale an offline device already completed (the
 * {@code sale.checkout} sync op). Such a sale is kept even when a unit of one of its lines cannot be converted to the
 * product's stock unit: the line keeps its unit without a factor and its stock posting is held (retried, then
 * quarantined for an operator) instead of the sale being refused. Online checkouts never run inside this scope.
 */
public final class OfflineReplay {

    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<Set<String>> HINTS = new ThreadLocal<>();

    /** The device priced the sale with the service charge and collected it (A1, owner decision D2). */
    public static final String SERVICE_CHARGE_APPLIED = "serviceChargeApplied";
    /** The device already printed the kitchen ticket for every line (A1: no second ticket at sync). */
    public static final String KITCHEN_FIRED = "kitchenFired";

    private OfflineReplay() {}

    /** True while replaying an offline sale on this thread. */
    public static boolean active() {
        return Boolean.TRUE.equals(ACTIVE.get());
    }

    /** True while replaying an offline sale whose device declared {@code hint} (see the constants). */
    public static boolean hint(String hint) {
        Set<String> h = HINTS.get();
        return active() && h != null && h.contains(hint);
    }

    /** Run {@code body} as the replay of an offline sale. */
    public static <T> T run(Supplier<T> body) {
        return run(Set.of(), body);
    }

    /** Run {@code body} as the replay of an offline sale whose device declared {@code hints}. */
    public static <T> T run(Set<String> hints, Supplier<T> body) {
        Boolean previous = ACTIVE.get();
        Set<String> previousHints = HINTS.get();
        ACTIVE.set(Boolean.TRUE);
        HINTS.set(hints == null ? Set.of() : Set.copyOf(hints));
        try {
            return body.get();
        } finally {
            if (previous == null) {
                ACTIVE.remove();
            } else {
                ACTIVE.set(previous);
            }
            if (previousHints == null) {
                HINTS.remove();
            } else {
                HINTS.set(previousHints);
            }
        }
    }
}
