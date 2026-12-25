package com.inventoryerp.shared.persistence;

/**
 * SQL for documents that only carry a balance taken over from other books: an old customer invoice or supplier bill
 * entered through Opening Balances (ADR-S108). Such a document is open money like any other, but this company never
 * sold, bought or taxed anything with it. So every figure of sales, purchases or tax leaves it out, and every figure of
 * open amounts keeps it. A credit note, payment or write-off on it is an event of its own day and stays counted.
 */
public final class OpeningDocument {

    private OpeningDocument() {}

    /** {@code "Document"."sourceType"} of these documents. */
    public static final String SOURCE = "opening_balance";

    /**
     * {@code "Payment"."paymentMethod"} of an advance to a supplier that was paid before this system. It is open money
     * like any advance, but nothing was paid with it here: what says how much was paid leaves it out ({@link #paid}).
     */
    public static final String PAYMENT_METHOD = "opening_balance";

    /** Payment {@code p} is money that came in or went out here, not an advance taken over from other books. */
    public static String paid(String p) {
        return p + ".\"paymentMethod\" IS DISTINCT FROM '" + PAYMENT_METHOD + "'";
    }

    /**
     * Supplier bill {@code d} is one of them that came through an opening balance entry. It carries the day it was
     * entered as its date, so that date says nothing about the bill. A bill from the older Opening Balances page has no
     * {@code "sourceKind"} and carries the date typed there. True or false, never null.
     */
    public static String enteredBill(String d) {
        return d + ".\"sourceKind\" IS NOT DISTINCT FROM '" + SOURCE + "'";
    }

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

    /**
     * Document {@code d} is an old debt that waits: it was entered for a move from other books that is not finished yet.
     * The customer owes it and it can be overdue. But nobody is reminded of it, charged a fee for it or refused credit
     * over it before the balances have been compared with the old books. True or false, never null. A balance from the
     * older Opening Balances page never waits.
     */
    public static String waits(String d) {
        return "(" + is(d) + " AND " + waitsById(d + ".id") + ")";
    }

    /** {@link #waits} for a query that knows only the id of the document, such as one that reads it from a view. */
    public static String waitsById(String id) {
        return "EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" ol JOIN \"OpeningBalanceBatch\" ob ON"
                + " ob.id = ol.\"batchId\" JOIN \"OpeningBalanceMigration\" om ON om.id = ob.\"migrationId\" WHERE"
                + " ol.\"documentId\" = " + id
                // a finished move that is opened again starts a new round: what was in collection stays in collection
                + " AND om.status = 'open' AND om.round = ob.round)";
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
