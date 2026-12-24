package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Scope;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.persistence.OpeningDocument;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;

/**
 * The bills of the report center (ADR-S094 §9.4): one row per sales invoice, credit note, till sale, till refund and till
 * return without a receipt ({@code saleId} null), with its customer, branch, salesperson, team, channel and payment mode
 * as {@link SalesReportFacts} reads them, its amounts in the functional currency at the rate its journal entry carries,
 * and the balance open on it. The invoice, collection and tax reports all read this one view, so what they show as owed is
 * what the receivable account holds.
 *
 * <p>The total of an invoice is {@code "amountPaid"} (received, less what was paid back when it was credited) + credits +
 * {@code "writtenOff"} (a bad debt, not a return) + {@code "amountResidual"}. A credit note that only wrote off a balance is
 * a {@code "badDebt"}.
 *
 * <p>A bill without a due date is due on its own date, as in Accounting's aging.
 *
 * <p>A balance taken over from other books ({@link OpeningDocument}) is an invoice with {@code "oldBalance"}: it is
 * owed, and was never billed by this company. It keeps the number and date of the old invoice where they are known
 * ({@code "oldNumber"}, {@code "billedOn"}, which for every other bill is its own date), and without a due date it is
 * never overdue.
 */
final class SalesBills {

    static final String INVOICE = "sales_invoice";
    static final String CREDIT_NOTE = "credit_note";

    /** Billed and not cancelled. */
    static final String LIVE = " AND b.live";

    /**
     * Billed by this company: not a balance taken over from other books. For what was invoiced, never for what is owed.
     */
    static final String OWN = " AND NOT b.\"oldBalance\"";

    /**
     * Lines of the bills: {@code bill} is the bill's id, {@code item} its key as in the sales fact. A refunded line is
     * looked for in its sale: row-level security keeps the index of its own id from a value taken out of JSON.
     */
    static final String LINES = """
            (SELECT dl."documentId" AS bill, COALESCE(dl."productId", dl."menuItemId", 'charge:other') AS item,
                    dl."productId", dl."menuItemId", dl."accountId", dl."taxId", dl.subtotal, dl."taxAmount"
               FROM "DocumentLine" dl
             UNION ALL
             SELECT i."invoiceId", COALESCE(i."productId", i."menuItemId", 'charge:' || COALESCE(i."lineKind", 'other')),
                    i."productId", i."menuItemId", i."accountId", i."taxId", i.subtotal, i."taxAmount"
               FROM "InvoiceItem" i
             UNION ALL
             SELECT r.id, COALESCE(i."productId", i."menuItemId", 'charge:' || COALESCE(i."lineKind", 'other')),
                    i."productId", i."menuItemId", i."accountId", i."taxId", COALESCE((e ->> 'subtotal')::numeric, 0),
                    COALESCE((e ->> 'taxAmount')::numeric, 0)
               FROM "PosRefund" r CROSS JOIN LATERAL jsonb_array_elements(r.items::jsonb) e
               JOIN "InvoiceItem" i ON i."invoiceId" = r."invoiceId" AND i.id = e ->> 'lineId'
             UNION ALL
             SELECT n.id, COALESCE(n."productId", 'charge:other'), n."productId", NULL, NULL, pr."taxId", n.net, n.tax
               FROM {noReceipt} n LEFT JOIN "Product" pr ON pr.id = n."productId")""".replace("{noReceipt}",
            SalesReportFacts.NO_RECEIPT);

    /**
     * What line {@code l} sold, for its {@link #LINE_CATEGORY}. Joined, because looking each line up on its own took a
     * category filter nine times as long.
     */
    static final String TO_CATEGORY = " LEFT JOIN \"Product\" lp ON lp.id = l.\"productId\" LEFT JOIN \"MenuItem\" lm ON lm.id ="
            + " l.\"menuItemId\"";

    /** Category of a line: its product's, else its menu item's. */
    static final String LINE_CATEGORY = "COALESCE(lp.\"categoryId\", lm.\"categoryId\")";

    /** What the shared filter means on a bill {@code b}; a product or category picks the bills that hold it. */
    static final Scope SCOPE = new Scope("b.at").by(SalesReportKit.BRANCH, "b.\"branchId\"")
            .by(SalesReportKit.SALESPERSON, "b.\"salespersonId\"").by(SalesReportKit.TEAM, "b.\"teamId\"")
            .by(SalesReportKit.CUSTOMER, "b.\"partnerId\"")
            .by(SalesReportKit.CUSTOMER_CATEGORY, "b.\"customerCategoryId\"")
            .by(SalesReportKit.PRODUCT, "EXISTS (SELECT 1 FROM " + LINES + " l WHERE l.bill = b.id AND {l.item})")
            .by(SalesReportKit.CATEGORY, "EXISTS (SELECT 1 FROM " + LINES + " l" + TO_CATEGORY + " WHERE l.bill = b.id AND {"
                    + LINE_CATEGORY + "})")
            .by(SalesReportKit.CHANNEL, "b.channel").by(SalesReportKit.PAYMENT_MODE, "b.\"paymentMode\"")
            .by(SalesReportKit.STATUS, "b.\"paymentStatus\"")
            .search("b.text", SalesReportFacts.personName("b.\"salespersonId\""));

    /**
     * The four kinds of bill. {@code type} stays the enum: compared as text Postgres expects ten invoices where there are
     * thousands, and joins them one by one. The columns have the same types in each part, literals included, so that it
     * leaves out what a query has no use for.
     */
    private static final String VIEW = """
            (SELECT d.id, d.id AS "saleId", 'document' AS source, d."documentNumber" AS number,
                    d."documentType" AS type, d."issueDate" AS at, company_day(d."issueDate") AS date,
                    company_day({docDue}) AS "dueDate", d.status::text AS status, {docLive} AS live,
                    d."paymentStatus"::text AS "paymentStatus",
                    COALESCE(d."paymentMode", rd."paymentMode")::text AS "paymentMode", d."partnerId", p.name AS customer,
                    p."categoryId" AS "customerCategoryId",
                    COALESCE(d."branchId", rd."branchId", so."branchId", rso."branchId") AS "branchId",
                    COALESCE(d."salespersonId", so."ownerId", rd."salespersonId", rso."ownerId", p."salespersonId")
                         AS "salespersonId",
                    COALESCE(so."teamId", rso."teamId", p."salesTeamId") AS "teamId",
                    COALESCE(so.id, rso.id) AS "orderId", {channel} AS channel, fx.rate,
                    round(d.subtotal * fx.rate, 6) AS subtotal, round(d."taxAmount" * fx.rate, 6) AS "taxAmount",
                    round(d."totalAmount" * fx.rate, 6) AS "totalAmount",
                    round((d."amountPaid" - COALESCE(back.amount, 0)) * fx.rate, 6) AS "amountPaid",
                    round(COALESCE(lost.amount, 0) * fx.rate, 6) AS "writtenOff",
                    round({docOpen} * fx.rate, 6) AS "amountResidual",
                    COALESCE(d.data ->> 'creditType' = 'write_off', false) AS "badDebt",
                    company_day(d."cancelledAt") AS "cancelledOn", d.notes, rd."documentNumber" AS against,
                    {docOld} AS "oldBalance", {docOldNumber} AS "oldNumber",
                    CASE WHEN {docOld} THEN {docOldDate} ELSE company_day(d."issueDate") END AS "billedOn",
                    concat_ws(' ', d."documentNumber", d.reference, COALESCE(so.number, rso.number), rd."documentNumber",
                              p.name, p.code) AS text
               FROM "Document" d
               LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
              CROSS JOIN LATERAL (SELECT {docRate} AS rate) fx
               LEFT JOIN "Partner" p ON p.id = d."partnerId"
               LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
               LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
               LEFT JOIN (SELECT cn."reversedDocumentId" AS id, sum(cr.amount) AS amount
                            FROM "CreditNoteRefund" cr JOIN "Document" cn ON cn.id = cr."creditNoteId"
                            JOIN "Payment" rp ON rp.id = cr."paymentId"
                           WHERE cr."organizationId" = ? AND {refundStands}
                           GROUP BY 1) back ON back.id = d.id
               LEFT JOIN (SELECT ca."documentId" AS id, sum(ca.amount) AS amount
                            FROM "CreditAllocation" ca JOIN "Document" cn ON cn.id = ca."creditDocumentId"
                           WHERE ca."organizationId" = ? AND cn.data ->> 'creditType' = 'write_off'
                             AND cn.status IN ('posted', 'paid')
                           GROUP BY 1) lost ON lost.id = d.id
              WHERE d."organizationId" = ? AND d."documentType" IN ('sales_invoice', 'credit_note')
             UNION ALL
             SELECT v.id, v.id, 'pos', v."invoiceNumber", 'sales_invoice'::"DocumentType", v."issueDate", company_day(v."issueDate"),
                    company_day(COALESCE(v."dueDate", v."issueDate")), v.status::text,
                    v.status IN ('posted', 'paid', 'refunded'), v."paymentStatus"::text, v."paymentMode"::text,
                    v."partnerId", p.name, p."categoryId", {posBranch}, {posSeller}, p."salesTeamId", NULL, 'pos', fx.rate,
                    round(v.subtotal * fx.rate, 6), round(v."taxAmount" * fx.rate, 6),
                    round(v."totalAmount" * fx.rate, 6), round((v."amountPaid" - COALESCE(rb.back, 0)) * fx.rate, 6),
                    round(GREATEST(v."totalAmount" - v."amountPaid" - COALESCE(rb.amount - rb.back, 0) - v."amountResidual",
                          0) * fx.rate, 6), round({posOpen} * fx.rate, 6), false, NULL::date, v.notes, NULL,
                    false, NULL::text, company_day(v."issueDate"),
                    concat_ws(' ', v."invoiceNumber", v.reference, p.name, p.code)
               FROM "Invoice" v
              CROSS JOIN LATERAL (SELECT {posRate} AS rate) fx
               LEFT JOIN "Partner" p ON p.id = v."partnerId"
               LEFT JOIN (SELECT br."invoiceId" AS id, sum(br.amount) AS amount,
                                 sum(COALESCE((SELECT sum((y ->> 'amount')::numeric)
                                                 FROM jsonb_array_elements(br.payments) y), 0)) AS back
                            FROM "PosRefund" br WHERE br."organizationId" = ? GROUP BY 1) rb ON rb.id = v.id
              WHERE v."organizationId" = ?
             UNION ALL
             SELECT r.id, v.id, 'pos', v."invoiceNumber", 'credit_note'::"DocumentType", r."createdAt",
                    company_day(r."createdAt"), NULL::date, 'posted', true, NULL, v."paymentMode"::text, v."partnerId", p.name, p."categoryId",
                    {posBranch}, {posSeller}, p."salesTeamId", NULL, 'pos', fx.rate, round(rq.sub * fx.rate, 6),
                    round(rq.tax * fx.rate, 6), round(r.amount * fx.rate, 6), round(r.amount * fx.rate, 6), 0::numeric,
                    0::numeric, false,
                    NULL::date, r.reason, v."invoiceNumber", false, NULL::text, company_day(r."createdAt"),
                    concat_ws(' ', v."invoiceNumber", v.reference, p.name, p.code)
               FROM "PosRefund" r JOIN "Invoice" v ON v.id = r."invoiceId"
              CROSS JOIN LATERAL (SELECT {refundRate} AS rate) fx
              CROSS JOIN LATERAL (SELECT COALESCE(sum((e ->> 'subtotal')::numeric), 0) AS sub,
                                         COALESCE(sum((e ->> 'taxAmount')::numeric), 0) AS tax
                                    FROM jsonb_array_elements(r.items::jsonb) e) rq
               LEFT JOIN "Partner" p ON p.id = v."partnerId"
              WHERE r."organizationId" = ?
             UNION ALL
             SELECT n.id, NULL, 'pos', n.number, 'credit_note'::"DocumentType", n."createdAt", company_day(n."createdAt"),
                    NULL::date, 'posted', true, NULL, CASE n."refundTo" WHEN 'cash' THEN 'cash' END, n."partnerId", p.name, p."categoryId",
                    cs."branchId", p."salespersonId", p."salesTeamId", NULL, 'pos', 1::numeric, n.subtotal,
                    n."taxAmount", n.amount, n.amount, 0::numeric, 0::numeric, false, NULL::date, n.reason, NULL,
                    false, NULL::text, company_day(n."createdAt"), concat_ws(' ', n.number, p.name, p.code)
               FROM "PosNoReceiptReturn" n
               LEFT JOIN "CashSession" cs ON cs.id = n."cashSessionId"
               LEFT JOIN "Partner" p ON p.id = n."partnerId"
              WHERE n."organizationId" = ?)""".replace("{channel}", SalesReportFacts.channelSql("d", "rd"))
            .replace("{docRate}", SalesReportFacts.docRate("d")).replace("{posRate}", SalesReportFacts.posRate("v"))
            .replace("{docDue}", OpeningDocument.due("d")).replace("{docOld}", OpeningDocument.is("d"))
            .replace("{docOldNumber}", OpeningDocument.oldNumber("d"))
            .replace("{docOldDate}", OpeningDocument.oldDate("d"))
            .replace("{refundRate}", SalesReportFacts.refundRate("r", "v"))
            .replace("{refundStands}", SalesBillingReports.STANDS.formatted("rp"))
            .replace("{posBranch}", SalesReportFacts.POS_BRANCH).replace("{posSeller}", SalesReportFacts.POS_SELLER);

    /** Receipts {@code a} that settled bill {@code %1$s} by day {@code %2$s}; one voided since counts as never made. */
    private static final String SETTLED = """
            COALESCE((SELECT sum(a.amount%3$s) FROM "PaymentAllocation" a JOIN "Payment" pm ON pm.id = a."paymentId"
                       WHERE a.%1$s AND {stands} AND company_day(pm."paymentDate") <= %2$s), 0)"""
            .replace("{stands}", SalesBillingReports.STANDS.formatted("pm"));

    /** What a customer got back of a receipt re-opens the invoice it had paid. */
    private static final String REFUNDED = " - CASE WHEN EXISTS (SELECT 1 FROM \"Payment\" rf WHERE rf.\"refundOfId\" ="
            + " a.\"paymentId\" AND company_day(rf.\"paymentDate\") <= %1$s) THEN COALESCE(a.\"refundedAmount\", 0) ELSE 0 END";

    /**
     * What was still owed on till sale {@code v} at the end of day {@code %2$s}, with {@code %1$s} received on it: a refund
     * first lowers what is owed and pays out only the rest ({@code payments}), and a write-off closes what is left.
     */
    private static final String POS_OPEN = """
            CASE WHEN EXISTS (SELECT 1 FROM "JournalEntry" w
                               WHERE w."organizationId" = v."organizationId" AND w."sourceType" = 'pos_invoice_writeoff'
                                 AND w."sourceId" = v.id AND w."reversedEntryId" IS NULL AND w."reversalOfId" IS NULL
                                 AND company_day(w."postingDate") <= %2$s) THEN 0
                 ELSE v."totalAmount" - %1$s
                      - COALESCE((SELECT sum(br.amount - COALESCE((SELECT sum((y ->> 'amount')::numeric)
                                                                     FROM jsonb_array_elements(br.payments) y), 0))
                                    FROM "PosRefund" br
                                   WHERE br."invoiceId" = v.id AND br."organizationId" = v."organizationId"
                                     AND company_day(br."createdAt") <= %2$s), 0) END""";

    private SalesBills() {}

    /**
     * All bills of the organization ({@link #params}), as {@code (…)}. With a {@code day}, the invoices that were live then
     * and their balance at the end of it: the total less the receipts, credits, till refunds and write-offs up to that day.
     * A deposit used is one of the receipts, and a down payment that was deducted is in the total already. A credit note
     * that was applied when it was posted counts from its own date, as in the ledger.
     */
    static String view(LocalDate day) {
        if (day == null) {
            return VIEW.replace("{docLive}", "d.status IN ('posted', 'paid')").replace("{docOpen}", "d.\"amountResidual\"")
                    .replace("{posOpen}", "v.\"amountResidual\"");
        }
        String on = "DATE '" + day + "'";
        return VIEW.replace("{docLive}", "(d.status IN ('posted', 'paid') OR d.status = 'cancelled' AND"
                        + " company_day(d.\"cancelledAt\") > " + on + ")")
                .replace("{docOpen}", "CASE WHEN d.\"documentType\" = 'sales_invoice' THEN d.\"totalAmount\" - "
                        + SETTLED.formatted("\"documentId\" = d.id", on, REFUNDED.formatted(on))
                        + " - COALESCE((SELECT sum(ca.amount) FROM \"CreditAllocation\" ca JOIN \"Document\" cn ON cn.id ="
                        + " ca.\"creditDocumentId\" WHERE ca.\"documentId\" = d.id AND company_day(CASE WHEN"
                        + " ca.\"createdAt\" <= COALESCE(cn.\"postedAt\", cn.\"createdAt\") + interval '1 minute' THEN"
                        + " cn.\"issueDate\" ELSE ca.\"createdAt\" END) <= " + on + "), 0) ELSE d.\"amountResidual\" END")
                .replace("{posOpen}", POS_OPEN.formatted(SETTLED.formatted("\"invoiceId\" = v.id", on, ""), on));
    }

    /** The parameters of {@link #view}, the organization for each part of it, and those that follow it. */
    static Object[] params(Object... more) {
        Object[] all = new Object[7 + more.length];
        Arrays.fill(all, 0, 7, org());
        System.arraycopy(more, 0, all, 7, more.length);
        return all;
    }

    /** The bills {@code b} of {@code type} on {@code day} (null: now) with the names of their salesperson and branch. */
    private static Sql bills(String type, LocalDate day) {
        return new Sql("SELECT b.*, " + SalesReportFacts.personName("b.\"salespersonId\"") + " AS salesperson, (SELECT br.name"
                + " FROM \"Branch\" br WHERE br.id = b.\"branchId\") AS branch FROM " + view(day) + " b WHERE b.type ="
                + " CAST(? AS \"DocumentType\")", params(type));
    }

    /** The bills of {@code type} in the period of {@code f}, as {@code scope} dates them. */
    static Sql of(Filter f, String type, String where, Scope scope) {
        Sql s = bills(type, null);
        SalesReportKit.apply(s, f, scope, true);
        return s.add(where);
    }

    static Sql of(Filter f, String type, String where) {
        return of(f, type, where, SCOPE);
    }

    /** The bills of {@code type} with a balance on {@code day} (null: now), whatever their date. */
    static Sql open(Filter f, String type, LocalDate day, String where) {
        LocalDate past = day != null && day.isBefore(BusinessZone.today()) ? day : null;
        Sql s = bills(type, past);
        SalesReportKit.apply(s, f, SCOPE, false);
        s.add(LIVE + " AND b.\"amountResidual\" >= 0.005");
        if (past != null) {
            s.add(" AND b.date <= ?", past);
        }
        return s.add(where);
    }

    /**
     * What is owed on invoices now ({@code outstanding, overdue, overdueCount, overdueCustomers}), over the filters a bill
     * knows.
     */
    static Map<String, Object> receivable(SalesDb db, Filter f) {
        return new SalesReportKit.Listing(db, open(f.within(SCOPE), INVOICE, null, "")).totals(
                "outstanding|COALESCE(sum(x.\"amountResidual\"), 0)",
                "overdue|COALESCE(sum(x.\"amountResidual\") FILTER (WHERE x.\"dueDate\" < company_today()), 0)",
                "overdueCount|count(*) FILTER (WHERE x.\"dueDate\" < company_today())",
                "overdueCustomers|count(DISTINCT x.\"partnerId\") FILTER (WHERE x.\"dueDate\" < company_today())");
    }

    /**
     * Whether the row {@code bill} is a balance taken over; every other bill loses the columns that only such a one
     * has.
     */
    static boolean old(Map<String, Object> bill) {
        boolean old = Boolean.TRUE.equals(bill.remove("oldBalance"));
        if (!old) {
            bill.remove("oldNumber");
            bill.remove("billedOn");
        }
        return old;
    }

    /** Where a bill opens; a return without a receipt has no page. */
    static String routeOf(Map<String, Object> bill) {
        return bill.get("saleId") == null ? null : "pos".equals(bill.get("source")) ? "/pos/receipts/" + bill.get("saleId")
                : (CREDIT_NOTE.equals(bill.get("type")) ? "/credit-notes/" : "/invoices/") + bill.get("id");
    }
}
