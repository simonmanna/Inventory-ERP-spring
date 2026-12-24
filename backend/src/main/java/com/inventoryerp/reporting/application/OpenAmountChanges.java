package com.inventoryerp.reporting.application;

/**
 * What changed the open amount of documents and till invoices after a day (2026-12-23). An open amount at a past day is
 * the stored one plus everything that lowered it on or after {@code :end} (the first moment after the day), so whatever
 * happened up to the day is right without being listed here, and the list of a closed month stays what the books of
 * that month say.
 *
 * <p>Dates follow the ledger: a payment counts from its payment date, a credit note applied to an invoice from the
 * later of the two documents' dates, and a void or reversal from the date its reversing entry is posted at (the
 * original's own date while that period is open, else the day it was made). Named parameters: {@code :org},
 * {@code :end}.
 */
final class OpenAmountChanges {

    private OpenAmountChanges() {}

    /** The entry whose id is {@code column} was reversed on or after {@code :end}. */
    private static String reversedLater(String column) {
        return """
                EXISTS (SELECT 1 FROM "JournalEntry" je JOIN "JournalEntry" jr ON jr.id = je."reversedEntryId"
                    WHERE je.id = %s AND je."organizationId" = :org AND jr."postingDate" >= :end)""".formatted(column);
    }

    /** The rows of a JSON list column, none when it holds no list. */
    private static String rows(String column) {
        return "jsonb_array_elements(CASE WHEN jsonb_typeof(" + column + ") = 'array' THEN " + column
                + " ELSE '[]'::jsonb END)";
    }

    /** Payment {@code p} was voided after the day, so it was still in force on it. */
    static final String VOIDED_LATER = "(p.\"voidedAt\" IS NOT NULL AND CASE WHEN p.\"journalEntryId\" IS NULL THEN"
            + " p.\"voidedAt\" >= :end ELSE " + reversedLater("p.\"journalEntryId\"") + " END)";

    /** Document {@code d} was posted and not yet cancelled on the day. */
    static final String DOCUMENT_IN_FORCE = "(d.status::text IN ('posted', 'paid') OR d.status::text = 'cancelled' AND "
            + reversedLater("d.\"journalEntryId\"") + ")";

    /** What payments voided later had settled, kept in the payment when the void gave it back: {@code a}. */
    private static final String GIVEN_BACK_LATER = """
            SELECT %s AS a FROM "Payment" p
                WHERE p."organizationId" = :org AND p."paymentDate" < :end AND %s"""
            .formatted(rows("p.\"voidedAllocations\""), VOIDED_LATER);

    /** Payments made later, and payments voided later (they had still settled the document on the day). */
    private static final String PAYMENTS = """
            SELECT a."%1$s" AS id, a.amount FROM "PaymentAllocation" a JOIN "Payment" p ON p.id = a."paymentId"
                WHERE a."organizationId" = :org AND a."%1$s" IS NOT NULL AND p."paymentDate" >= :end
            UNION ALL
            SELECT v.a->>'%1$s', -(v.a->>'amount')::numeric FROM (%2$s) v WHERE v.a->>'%1$s' IS NOT NULL""";

    /** Credit applied: it counts from the later of the two documents' dates, on the invoice and on the credit note. */
    private static final String CREDIT_NOTES = """
            SELECT a."documentId", a.amount FROM "CreditAllocation" a JOIN "Document" n ON n.id = a."creditDocumentId"
                WHERE a."organizationId" = :org AND n."issueDate" >= :end
            UNION ALL
            SELECT a."creditDocumentId", a.amount FROM "CreditAllocation" a JOIN "Document" i ON i.id = a."documentId"
                WHERE a."organizationId" = :org AND i."issueDate" >= :end""";

    /** A credit note reversed later: on the day it had still settled its invoices, and the invoices had used it. */
    private static final String REVERSED_CREDIT_NOTES = """
            SELECT x.id, -(u.a->>'amount')::numeric FROM "DocumentReversal" r
                JOIN "Document" n ON n.id = r."documentId" CROSS JOIN LATERAL %s AS u(a)
                JOIN "Document" i ON i.id = u.a->>'documentId' CROSS JOIN LATERAL (VALUES (n.id), (i.id)) AS x(id)
                WHERE r."organizationId" = :org AND r."documentType" = 'credit_note'
                    AND u.a->>'kind' = 'credit_allocation' AND n."issueDate" < :end AND i."issueDate" < :end
                    AND %s""".formatted(rows("r.unwound"), reversedLater("n.\"journalEntryId\""));

    /** Credit paid out in money. */
    private static final String CREDIT_REFUNDS = """
            SELECT f."creditNoteId", CASE WHEN p."voidedAt" IS NULL THEN f.amount ELSE -f.amount END
                FROM "CreditNoteRefund" f JOIN "Payment" p ON p.id = f."paymentId"
                WHERE f."organizationId" = :org AND (p."voidedAt" IS NULL AND p."paymentDate" >= :end
                    OR p."paymentDate" < :end AND %s)""".formatted(VOIDED_LATER);

    /** Supplier bills written off (their entry carries the amount in the bill's currency on the supplier's line). */
    private static final String BILL_WRITE_OFFS = """
            SELECT e."sourceId", CASE WHEN e.status::text = 'posted' THEN l.debit ELSE -l.debit END
                FROM "JournalEntry" e JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."partnerId" IS NOT NULL
                WHERE e."organizationId" = :org AND e."sourceType" = 'vendor_bill_writeoff'
                    AND e."postingType" = 'write_off' AND (e.status::text = 'posted' AND e."postingDate" >= :end
                        OR e.status::text = 'reversed' AND e."postingDate" < :end AND %s)"""
            .formatted(reversedLater("e.id"));

    /** Debit notes that raised (+) or lowered (−) the document they refer to. */
    private static final String DEBIT_NOTES = """
            SELECT n."documentId", CASE WHEN n.status = 'posted' THEN -n."documentAdjustment"
                    ELSE n."documentAdjustment" END
                FROM "DebitNote" n WHERE n."organizationId" = :org AND n."documentId" IS NOT NULL
                    AND n."documentAdjustment" IS NOT NULL AND (n.status = 'posted' AND n."issueDate" >= :end
                        OR n.status = 'reversed' AND n."issueDate" < :end AND EXISTS (SELECT 1 FROM "JournalEntry" e
                            WHERE e."organizationId" = :org AND e."sourceType" = 'debit_note' AND e."sourceId" = n.id
                                AND %s))""".formatted(reversedLater("e.id"));

    /** Supplier claims settled later; what one took off its bill is not stored: at most what nothing else explains. */
    private static final String SUPPLIER_CLAIMS = """
            SELECT b.id, least(s.amount, greatest(b."totalAmount" - b."withholdingAmount" - b."amountPaid"
                    - b."amountResidual" + coalesce((SELECT sum(n."documentAdjustment") FROM "DebitNote" n
                        WHERE n."organizationId" = :org AND n."documentId" = b.id AND n.status = 'posted'), 0), 0))
                FROM (SELECT k."vendorBillId" AS id, sum(coalesce(k."settledAmount", 0) + coalesce(k."settledTax", 0))
                        AS amount FROM "SupplierClaim" k WHERE k."organizationId" = :org AND k.status = 'settled'
                            AND k."vendorBillId" IS NOT NULL AND k."settledAt" >= :end GROUP BY 1) s
                JOIN "Document" b ON b.id = s.id AND b.status::text IN ('posted', 'paid')""";

    /** Goods of a till sale on credit brought back: the part of the refund that was not paid out. */
    private static final String TILL_REFUNDS = """
            SELECT f."invoiceId", f.amount - coalesce((SELECT sum((s->>'amount')::numeric) FROM %s s), 0)
                FROM "PosRefund" f LEFT JOIN "JournalEntry" e ON e.id = f."journalEntryId"
                WHERE f."organizationId" = :org AND coalesce(e."postingDate", f."createdAt") >= :end"""
            .formatted(rows("f.payments"));

    private static final String TILL_WRITE_OFFS = """
            SELECT e."sourceId", l.credit FROM "JournalEntry" e JOIN "JournalLine" l ON l."journalEntryId" = e.id
                WHERE e."organizationId" = :org AND e."sourceType" = 'pos_invoice_writeoff'
                    AND e.status::text = 'posted' AND e."postingDate" >= :end""";

    /** {@code id}, {@code amount}: add it to a {@code "Document"}'s stored open amount. */
    static final String OF_DOCUMENTS = total(PAYMENTS.formatted("documentId", GIVEN_BACK_LATER), CREDIT_NOTES,
            REVERSED_CREDIT_NOTES, CREDIT_REFUNDS, BILL_WRITE_OFFS, DEBIT_NOTES, SUPPLIER_CLAIMS);

    /** {@code id}, {@code amount}: add it to a till {@code "Invoice"}'s stored open amount. */
    static final String OF_TILL_INVOICES = total(PAYMENTS.formatted("invoiceId", GIVEN_BACK_LATER), TILL_REFUNDS,
            TILL_WRITE_OFFS);

    private static String total(String... changes) {
        return "SELECT c.id, sum(c.amount) AS amount FROM (" + String.join("\nUNION ALL\n", changes)
                + ") c GROUP BY c.id";
    }

    /** What payment {@code p} had settled on the day: the documents and till invoices dated up to it. */
    static final String APPLIED = """
            coalesce((SELECT sum(a.amount) FROM "PaymentAllocation" a LEFT JOIN "Document" d ON d.id = a."documentId"
                    LEFT JOIN "Invoice" i ON i.id = a."invoiceId"
                    WHERE a."paymentId" = p.id AND coalesce(d."issueDate", i."issueDate", p."paymentDate") < :end), 0)
                + CASE WHEN p."voidedAt" IS NULL THEN 0 ELSE coalesce((SELECT sum((a->>'amount')::numeric) FROM %s a
                    LEFT JOIN "Document" d ON d.id = a->>'documentId' LEFT JOIN "Invoice" i ON i.id = a->>'invoiceId'
                    WHERE coalesce(d."issueDate", i."issueDate", p."paymentDate") < :end), 0) END"""
            .formatted(rows("p.\"voidedAllocations\""));
}
