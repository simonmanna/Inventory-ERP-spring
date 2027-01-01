package com.inventoryerp.kernel.common;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Phase I2 (owner decision 1, ADR-S072): marks work replaying a sale an offline device already completed (the
 * {@code sale.checkout} sync op). Such a sale is kept even when a unit of one of its lines cannot be converted to the
 * product's stock unit: the line keeps its unit without a factor and its stock posting is held (retried, then
 * quarantined for an operator) instead of the sale being refused. Online checkouts never run inside this scope.
 */
public final class OfflineReplay {

    /** What the device said about the work: {@code hints} it declared, facts it {@code stated} by name. */
    private record Scope(Set<String> hints, Map<String, Object> stated) {}

    private static final ThreadLocal<Scope> SCOPE = new ThreadLocal<>();

    /** The device priced the sale with the service charge and collected it (A1, owner decision D2). */
    public static final String SERVICE_CHARGE_APPLIED = "serviceChargeApplied";
    /** The device already printed the kitchen ticket for every line (A1: no second ticket at sync). */
    public static final String KITCHEN_FIRED = "kitchenFired";
    /**
     * How the device rounded cash when it took or gave the money ({@code increment}, {@code mode}, {@code appliesTo}):
     * the company may round otherwise by the time the op arrives (ADR-S106 rule 12).
     */
    public static final String CASH_ROUNDING = "cashRounding";
    /**
     * What the device expected at the close of a shift by its own records: {@code cash}, {@code currencies} by code and
     * {@code accounts} by id. Who approved a difference there approved the difference from these figures.
     */
    public static final String TILL_EXPECTED = "tillExpected";
    /**
     * What a manager approved at the till with their PIN while it had no connection: {@code approvedById},
     * {@code kinds}, {@code reason}, {@code approvedAt}. The till's word: nobody but the till saw the PIN (ADR-S113).
     */
    public static final String TILL_APPROVAL = "tillApproval";
    /**
     * The device and the operation the work came with ({@code deviceId}, {@code opId}): what the server knows of them
     * itself, never what the device wrote into the work.
     */
    public static final String SENT_BY = "sentBy";
    /**
     * The open shift a supervisor chose for a sale whose own shift was closed before the sale arrived. Set by the server
     * for that one run, never read from what the device wrote.
     */
    public static final String SUPERVISED_SHIFT = "supervisedShift";

    private OfflineReplay() {}

    /** True while replaying an offline sale on this thread. */
    public static boolean active() {
        return SCOPE.get() != null;
    }

    /** True while replaying an offline sale whose device declared {@code hint} (see the constants). */
    public static boolean hint(String hint) {
        Scope s = SCOPE.get();
        return s != null && s.hints().contains(hint);
    }

    /** What the device of the sale being replayed stated as {@code name} (see the constants), or {@code null}. */
    public static Object stated(String name) {
        Scope s = SCOPE.get();
        return s == null ? null : s.stated().get(name);
    }

    /** True while running a sale in the shift {@code cashSessionId} that a supervisor chose for it. */
    public static boolean supervisedShift(Object cashSessionId) {
        return cashSessionId != null && cashSessionId.equals(stated(SUPERVISED_SHIFT));
    }

    /** Run {@code body} as the replay of an offline sale. */
    public static <T> T run(Supplier<T> body) {
        return run(Set.of(), Map.of(), body);
    }

    /** Run {@code body} as the replay of an offline sale whose device declared {@code hints} and gave {@code stated}. */
    public static <T> T run(Set<String> hints, Map<String, Object> stated, Supplier<T> body) {
        Scope previous = SCOPE.get();
        SCOPE.set(new Scope(Set.copyOf(hints), Map.copyOf(stated)));
        try {
            return body.get();
        } finally {
            if (previous == null) {
                SCOPE.remove();
            } else {
                SCOPE.set(previous);
            }
        }
    }
}
