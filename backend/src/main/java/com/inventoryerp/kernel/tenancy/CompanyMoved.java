package com.inventoryerp.kernel.tenancy;

/**
 * ADR-S120: a company that works on its own server now. The database refuses every connection bound to it (SQLSTATE
 * {@link #STATE}, V887.18), so no route, timer or listener of this server can change its rows.
 */
public final class CompanyMoved {

    public static final String STATE = "AX001";

    public static final String MESSAGE = "This company works on its own server now. Please use its new address.";

    private CompanyMoved() {}

    /** Whether the database refused the work for this reason. */
    public static boolean is(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.sql.SQLException sql && STATE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
