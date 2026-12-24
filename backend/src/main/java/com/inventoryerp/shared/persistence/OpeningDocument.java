package com.inventoryerp.shared.persistence;

/**
 * SQL for documents that only carry a balance taken over from other books: an old customer invoice or supplier bill
 * entered through Opening Balances (ADR-S108). Such a document is open money like any other, but this company never
 * sold, bought or taxed anything with it. So every figure of sales, purchases or tax leaves it out, and every figure of
 * open amounts keeps it. A credit note, payment or write-off on it is an event of its own day and stays counted.
 */
public final class OpeningDocument {

    private OpeningDocument() {}

    /** {@code "Document"."sourceType"} of these documents. The {@code "sourceKind"} of a supplier bill is empty. */
    public static final String SOURCE = "opening_balance";

    /** Document {@code d} is not one of them. */
    public static String not(String d) {
        return d + ".\"sourceType\" IS DISTINCT FROM '" + SOURCE + "'";
    }

    /** Document {@code d} is one of them: true or false, never null. */
    public static String is(String d) {
        return d + ".\"sourceType\" IS NOT DISTINCT FROM '" + SOURCE + "'";
    }

    /**
     * When document {@code d} is due. Without a due date an ordinary document is due on its own date. An old balance
     * has only the day it was entered, so it is due on no known day (null) and is never overdue.
     */
    public static String due(String d) {
        return "COALESCE(" + d + ".\"dueDate\", CASE WHEN " + not(d) + " THEN " + d + ".\"issueDate\" END)";
    }

    /** The number of the old invoice or bill where it is known, null for an ordinary document. */
    public static String oldNumber(String d) {
        // the older Opening Balances page writes its own text here when no number was entered
        return "CASE WHEN " + is(d) + " AND " + d + ".reference NOT LIKE 'Opening balance%' THEN " + d
                + ".reference END";
    }

    /** The date of the old invoice or bill where it is known, null for an ordinary document. */
    public static String oldDate(String d) {
        return "CASE WHEN " + is(d)
                + " THEN (SELECT ol.\"oldDate\" FROM \"OpeningBalanceLine\" ol WHERE ol.\"documentId\" = " + d
                + ".id) END";
    }
}
