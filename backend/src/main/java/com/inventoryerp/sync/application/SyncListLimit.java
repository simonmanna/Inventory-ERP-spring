package com.inventoryerp.sync.application;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * How many rows of a list that is sent whole one pull answer carries (ADR-S119). A pull says which lists it cut
 * ({@code incomplete}); a snapshot is paged, so nothing is cut there.
 */
final class SyncListLimit {

    /** The lists cut so far in the running pull; unset outside a pull. */
    private static final ThreadLocal<Map<String, Object>> CUT = new ThreadLocal<>();

    private SyncListLimit() {}

    /** Runs a pull; {@code cut} gets the scopes that did not fit, with the number of rows sent. */
    static <T> T pulling(Map<String, Object> cut, Supplier<T> body) {
        CUT.set(cut);
        try {
            return body.get();
        } finally {
            CUT.remove();
        }
    }

    /** SQL: one row more than {@code max}, to see whether there are more; nothing in a snapshot. */
    static String sql(int max) {
        return CUT.get() == null ? "" : " LIMIT " + (max + 1);
    }

    /** The rows to send of {@code scope}, read with {@link #sql}. */
    static List<Map<String, Object>> fit(String scope, int max, List<Map<String, Object>> rows) {
        Map<String, Object> cut = CUT.get();
        if (cut == null || rows.size() <= max) {
            return rows;
        }
        Map<String, Object> sent = new LinkedHashMap<>();
        sent.put("sent", max);
        cut.put(scope, sent);
        return rows.subList(0, max);
    }
}
