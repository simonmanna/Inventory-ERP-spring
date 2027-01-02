package com.inventoryerp.sync.application;

import java.util.HashSet;
import java.util.Set;

/**
 * ADR-S119: which relayed operations have to wait, going through them in the order they were accepted. An operation waits
 * behind an earlier one that is to be sent again when both are of the same device or the same shift, or when it names the
 * earlier one (or something that one creates). What waits makes the ones behind it wait in turn.
 */
final class SyncOrder {

    private final Set<String> devices = new HashSet<>();
    private final Set<String> ids = new HashSet<>();

    /** The operation is not sent now: the ones that come after it and belong to it wait too. */
    void hold(String device, String opId, Object clientId, String session) {
        if (device != null) {
            devices.add(device);
        }
        for (Object id : new Object[] {opId, clientId, session}) {
            if (id instanceof String s && !s.isEmpty()) {
                ids.add(s);
            }
        }
    }

    boolean isEmpty() {
        return devices.isEmpty() && ids.isEmpty();
    }

    /** Whether an operation of {@code device} that names {@code refs} (shift, superseded operation, documents) waits. */
    boolean mustWait(String device, Iterable<?> refs) {
        if (device != null && devices.contains(device)) {
            return true;
        }
        for (Object r : refs) {
            if (r instanceof String s && ids.contains(s)) {
                return true;
            }
        }
        return false;
    }
}
