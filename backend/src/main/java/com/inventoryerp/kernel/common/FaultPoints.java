package com.inventoryerp.kernel.common;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Test-only fault injection at named points of multi-commit business flows (release checklist "offline partial-save
 * recovery", {@code SyncPartialCommitIT}). A point fails only for an operation key it was armed for, so a test can make
 * one offline {@code sale.checkout} fail after its first commits without touching any other request.
 *
 * <p>Why it is safe in production:
 * <ul>
 *   <li>Nothing is armed by default. A disarmed point is one read of a volatile flag and does nothing.</li>
 *   <li>{@link #arm} refuses to run unless JUnit Jupiter is on the classpath. JUnit is a test-only dependency, so it is
 *   absent from the boot jar and from {@code bootRun}; production code cannot arm a point even by mistake.</li>
 *   <li>{@code ArchitectureTests} forbids any production class from calling {@link #arm}.</li>
 *   <li>There is no property, profile, header or route that arms a point.</li>
 * </ul>
 */
public final class FaultPoints {

    /** The named fault points. */
    public enum Point {
        /** {@code PosService.checkout}: the invoice (and its GL / stock job) committed, the payment has not run. */
        POS_CHECKOUT_AFTER_INVOICE
    }

    /** The failure an armed point throws. */
    public static final class InjectedFault extends RuntimeException {
        InjectedFault(Point point, String key) {
            super("Injected test fault at " + point + " for operation " + key);
        }
    }

    private static final Map<Point, Set<String>> ARMED = new EnumMap<>(Point.class);
    private static volatile boolean anyArmed;

    private FaultPoints() {}

    /** Called by production code at {@code point}; throws only when a test armed it for {@code key}. */
    public static void reached(Point point, String key) {
        if (!anyArmed || key == null) {
            return;
        }
        boolean hit;
        synchronized (ARMED) {
            Set<String> keys = ARMED.get(point);
            hit = keys != null && keys.contains(key);
        }
        if (hit) {
            throw new InjectedFault(point, key);
        }
    }

    /** Test code only: make {@code point} fail for the operation {@code key} until disarmed. */
    public static void arm(Point point, String key) {
        try {
            Class.forName("org.junit.jupiter.api.Test", false, FaultPoints.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Fault points can only be armed from tests");
        }
        synchronized (ARMED) {
            ARMED.computeIfAbsent(point, p -> new HashSet<>()).add(key);
            anyArmed = true;
        }
    }

    /** Disarm every point. */
    public static void disarmAll() {
        synchronized (ARMED) {
            ARMED.clear();
            anyArmed = false;
        }
    }
}
