package com.inventoryerp.accounting.application;

import com.inventoryerp.shared.persistence.OpeningDocument;

/**
 * One measure of what is owed to suppliers (purchase readiness fix B2, owner-approved 2026-11-27), shared by the AP
 * aging ({@code invoicing.ApAgingService}), its nightly snapshot ({@link ReportSnapshotService}), the AP open items of
 * the reports ({@code reporting.OpenItems}) and the supplier-overpayment cap ({@code invoicing.PaymentService}): open
 * vendor bills at their carrying rate, open receipt-voucher payables at the receipts' rate, less unapplied supplier
 * payments at their payment rate — the finance audit A5 tie-out measure, in base currency, which ties to the payable
 * control accounts per partner.
 *
 * <p>Accounting Wave D1 (owner decision S1, 2026-12-14): the unpaid part of a supplier's credit expense is a supplier
 * debt too ({@link #OPEN_EXPENSE_PAYABLES}). Its accrual credits the payable control account with the supplier as
 * partner (ADR-S051), so without it the ledger owed a supplier more than the aging, the statement and the tie-out
 * showed. The supplier-overpayment cap leaves expenses out on purpose: a supplier payment is allocated to bills only,
 * an expense is paid on the expense itself.
 */
public final class ApOpenItemsSql {

    private ApOpenItemsSql() {}

    /**
     * An expense's currency code when it posted in a foreign currency, else null: a currency other than the
     * organisation's with a stated rate above zero, as {@code expenses.ExpensesService} decides it. Needs
     * {@code "Expense" e} and {@code JOIN "Organization" org}.
     */
    private static final String EXPENSE_CURRENCY = "(CASE WHEN coalesce(e.\"exchangeRate\", 0) > 0 THEN"
            + " nullif(upper(nullif(trim(e.\"currencyCode\"), '')), upper(org.\"currencyCode\")) END)";

    /**
     * A document's currency code, null for the organisation's base currency. Needs {@code JOIN "Organization" org} and
     * {@code LEFT JOIN "Currency" c ON c.id = <alias>."currencyId"} ({@code currencyId} holds the code; a
     * {@code Currency} id is read through the join for older rows).
     */
    public static String currencyOf(String alias) {
        return "nullif(upper(coalesce(c.code, nullif(trim(" + alias + ".\"currencyId\"), ''))), upper(org.\"currencyCode\"))";
    }

    /**
     * The rate a document's base residual is measured at, its carrying rate ({@code invoicing.DocumentFxRates}): 1 for a
     * base-currency document; a stated rate (anything but 1) as stored; the default 1 ("not stated", FX-1) at the rate
     * of the document's own journal entry (its rate snapshot, else Σ base ÷ Σ transaction amount of its lines). Same
     * joins as {@link #currencyOf}.
     */
    public static String carryingRate(String alias) {
        String entry = alias + ".\"journalEntryId\"";
        return "(CASE WHEN " + currencyOf(alias) + " IS NULL THEN 1 WHEN coalesce(" + alias + ".\"exchangeRate\", 1) <> 1"
                + " OR " + entry + " IS NULL THEN coalesce(" + alias + ".\"exchangeRate\", 1) ELSE coalesce((SELECT r.rate"
                + " FROM \"JournalEntryFxRate\" r JOIN \"JournalEntry\" je ON je.id = r.\"journalEntryId\" WHERE"
                + " r.\"journalEntryId\" = " + entry + " ORDER BY (upper(r.\"fromCode\") = upper(coalesce(je.\"currencyId\","
                + " ''))) DESC, r.\"createdAt\" LIMIT 1), (SELECT sum(jl.\"baseDebit\" + jl.\"baseCredit\")"
                + " / nullif(sum(jl.debit + jl.credit), 0) FROM \"JournalLine\" jl WHERE jl.\"journalEntryId\" = " + entry
                + "), 1) END)";
    }

    /** Receipt-priced value of a GRN line incl. the PO line's tax, over {@code GoodsReceiptLine l} / {@code pl}. */
    private static final String LINE_VALUE = "l.quantity * l.\"unitCost\" * (1 + COALESCE(pl.\"taxRate\", 0) / 100)";

    /**
     * Payables raised by purchase-order receipts (receipt vouchers, P1-7) that no supplier bill has taken over yet:
     * unbilled receipts less the PO payments not applied to a bill, aged from the first receipt (ACR-2: a billed receipt
     * is the bill's open item). Only the lines a receipt vouchers count: inventory-tracked goods, not services (the
     * {@code STOCKED_SQL} predicate of the PO pay route and of {@code GoodsReceiptsService.post}); a received service
     * line raises no AP until its bill. {@code amountResidual} is in the PO currency; {@code rate} is the receipts'
     * value-weighted rate (the PO rate before any receipt rate was recorded, 1 for a functional-currency PO), so
     * {@code amountResidual × rate} is what AP carries. The receipt lines are joined by organisation as well, because
     * their index starts with it: the list of orders looks up one order at a time. Columns: po, orderNumber, partnerId,
     * partnerName, dueDate, issueDate, currency, branchId, amountResidual, rate. Two organisation parameters.
     */
    public static final String RECEIPT_VOUCHER_PAYABLES = "SELECT po.id AS po, po.\"orderNumber\", po.\"partnerId\","
            + " p.name AS \"partnerName\", v.at AS \"dueDate\", v.at AS \"issueDate\", nullif(upper(po.\"currencyCode\"),"
            + " upper(org.\"currencyCode\")) AS currency, NULL::text AS \"branchId\", LEAST(po.\"totalAmount\", v.amt) -"
            + " v.billed - (GREATEST(COALESCE(pp.paid, 0), COALESCE(po.\"totalPaid\", 0)) - COALESCE(ap.applied, 0)) AS"
            + " \"amountResidual\", (CASE WHEN po.\"currencyCode\" IS NULL OR org.\"currencyCode\" IS NULL OR"
            + " upper(po.\"currencyCode\") = upper(org.\"currencyCode\") THEN 1 ELSE coalesce(v.rate, CASE WHEN"
            + " po.\"exchangeRate\" > 0 THEN po.\"exchangeRate\" ELSE 1 END) END) AS rate FROM (SELECT"
            + " g.\"purchaseOrderId\" AS po, MIN(g.\"receivedAt\") AS at, SUM(" + LINE_VALUE + ") AS amt,"
            + " SUM(LEAST(l.\"billedQuantity\", l.quantity) * l.\"unitCost\" * (1 + COALESCE(pl.\"taxRate\", 0) / 100))"
            + " AS billed, SUM(CASE WHEN g.\"exchangeRate\" IS NOT NULL THEN l.quantity * l.\"unitCost\" *"
            + " g.\"exchangeRate\" END) / nullif(SUM(CASE WHEN g.\"exchangeRate\" IS NOT NULL THEN l.quantity *"
            + " l.\"unitCost\" END), 0) AS rate FROM \"GoodsReceiptLine\" l JOIN \"GoodsReceiptNote\" g ON g.id ="
            + " l.\"goodsReceiptId\" AND g.\"organizationId\" = l.\"organizationId\" JOIN \"Product\" pr ON pr.id ="
            + " l.\"productId\" AND pr.\"organizationId\" = g.\"organizationId\" LEFT JOIN \"PurchaseOrderLine\" pl ON"
            + " pl.id = l.\"purchaseOrderLineId\" WHERE"
            + " g.\"organizationId\" = ? AND g.status = 'posted' AND g.\"deletedAt\" IS NULL AND"
            + " g.\"purchaseOrderId\" IS NOT NULL AND pr.\"trackInventory\" AND COALESCE(pr.\"productType\"::text, '') <>"
            + " 'service' GROUP BY g.\"purchaseOrderId\") v JOIN \"PurchaseOrder\" po ON po.id = v.po JOIN"
            + " \"Organization\" org ON org.id = po.\"organizationId\" LEFT JOIN \"Partner\" p ON p.id = po.\"partnerId\""
            + " LEFT JOIN (SELECT \"purchaseOrderId\", SUM(amount) AS paid FROM \"PurchasePayment\" WHERE"
            + " \"organizationId\" = ? GROUP BY \"purchaseOrderId\") pp ON pp.\"purchaseOrderId\" = po.id LEFT JOIN LATERAL"
            + " (SELECT SUM(a.amount) AS applied FROM \"PurchaseOrderBillApplication\" a WHERE a.\"organizationId\" ="
            + " po.\"organizationId\" AND a.\"purchaseOrderId\" = po.id AND a.\"releasedAt\" IS NULL) ap ON true WHERE"
            + " po.status::text <> 'cancelled' AND LEAST(po.\"totalAmount\", v.amt) - v.billed - (GREATEST(COALESCE(pp.paid,"
            + " 0), COALESCE(po.\"totalPaid\", 0)) - COALESCE(ap.applied, 0)) > 0.005";

    /**
     * Open posted vendor bills: id, partnerId, partnerName, dueDate, issueDate, due (the due date, else the issue date;
     * null for an old balance without a due date, which is never overdue), currency (null = base), residual (document
     * currency), rate (carrying), base (residual × rate, 2 dp). One organisation parameter.
     */
    public static final String OPEN_BILLS = "SELECT d.id, d.\"partnerId\", pt.name AS \"partnerName\", d.\"dueDate\","
            + " d.\"issueDate\", " + OpeningDocument.due("d") + " AS due, " + currencyOf("d")
            + " AS currency, d.\"amountResidual\" AS residual, "
            + carryingRate("d") + " AS rate, round(d.\"amountResidual\" * " + carryingRate("d") + ", 2) AS base FROM"
            + " \"Document\" d JOIN \"Organization\" org ON org.id = d.\"organizationId\" LEFT JOIN \"Partner\" pt ON"
            + " pt.id = d.\"partnerId\" LEFT JOIN \"Currency\" c ON (c.id = d.\"currencyId\" OR c.code = d.\"currencyId\") WHERE d.\"organizationId\" = ?"
            + " AND d.\"documentType\"::text = 'vendor_bill' AND d.status::text IN ('posted', 'paid') AND"
            + " d.\"amountResidual\" > 0";

    /**
     * Open supplier payables of credit expenses (accounting Wave D1): expenses that are not void or deleted, name a
     * supplier, and whose live accrual entry ({@code expense_accrual}, posted, not reversed) credited a payable control
     * account with that supplier as partner — so an employee-paid expense (reimbursement payable, no partner), a cash
     * expense and an expense approved before ADR-S051 are left out, as the ledger leaves them out of AP. What is open is
     * {@code amount − paid}: {@code Expense.amount} is in base currency at the expense's own rate and every payment or
     * settlement relieves the payable at that rate, so it is what the control account carries.
     *
     * <p>Columns: id, number (expense code), title, partnerId, partnerName, dueDate, issueDate (expense date), currency
     * (null = base), branchId, total and residual (expense currency), rate, base (open amount in base currency, 2 dp).
     *
     * @param paid          SQL for what has been paid of expense {@code e}, in base currency
     * @param accrualFilter SQL appended to the accrual entry's ({@code je}) conditions, or empty
     * @return the query; parameters in order: those of {@code paid}, the organisation, those of {@code accrualFilter}
     */
    public static String openExpensePayables(String paid, String accrualFilter) {
        return "SELECT x.id, x.number, x.title, x.\"partnerId\", x.\"partnerName\", x.\"dueDate\", x.\"issueDate\","
                + " x.currency, x.\"branchId\", round(x.amount / x.rate, 6) AS total, round(x.open / x.rate, 6) AS"
                + " residual, x.rate, round(x.open, 2) AS base FROM (SELECT e.id, e.\"expenseCode\" AS number, e.title,"
                + " e.\"supplierId\" AS \"partnerId\", pt.name AS \"partnerName\", e.\"dueDate\", e.\"expenseDate\" AS"
                + " \"issueDate\", " + EXPENSE_CURRENCY + " AS currency, e.\"branchId\", e.amount, e.amount - " + paid
                + " AS open, (CASE WHEN " + EXPENSE_CURRENCY + " IS NULL THEN 1 ELSE e.\"exchangeRate\" END) AS rate"
                + " FROM \"Expense\" e JOIN \"Organization\" org ON org.id = e.\"organizationId\" LEFT JOIN \"Partner\" pt"
                + " ON pt.id = e.\"supplierId\" WHERE e.\"organizationId\" = ? AND e.\"supplierId\" IS NOT NULL AND"
                + " e.\"deletedAt\" IS NULL AND e.status::text NOT IN ('VOID', 'CANCELLED') AND EXISTS (SELECT 1 FROM"
                + " \"JournalEntry\" je JOIN \"JournalLine\" jl ON jl.\"journalEntryId\" = je.id JOIN \"Account\" ja ON"
                + " ja.id = jl.\"accountId\" JOIN \"AccountCategory\" jc ON jc.id = ja.\"categoryId\" WHERE"
                + " je.\"organizationId\" = e.\"organizationId\" AND je.\"sourceType\" = 'expense_accrual' AND"
                + " je.\"sourceId\" = e.id AND je.status::text = 'posted' AND jl.credit > 0 AND jc.key = 'payable' AND"
                + " jl.\"partnerId\" = e.\"supplierId\"" + accrualFilter + ")) x WHERE x.open > 0.005";
    }

    /** {@link #openExpensePayables} as it stands now (the stored {@code amountPaid}). One organisation parameter. */
    public static final String OPEN_EXPENSE_PAYABLES = openExpensePayables("e.\"amountPaid\"", "");

    /**
     * Unapplied supplier payments now, per partner and payment currency: posted, not voided, not a refund, and posted
     * with the partner's leg on a payable control account (finance audit A5: a customer refund is no supplier payment).
     * Columns: partnerId, currency (null = base), open (payment currency), base (at the payment rate). One organisation
     * parameter.
     */
    public static final String UNAPPLIED_SUPPLIER_PAYMENTS = "SELECT p.\"partnerId\", nullif(upper(nullif(trim("
            + "p.\"currencyId\"), '')), upper(org.\"currencyCode\")) AS currency, sum(p.\"unallocatedAmount\") AS open,"
            + " sum(p.\"unallocatedAmount\" * coalesce(p.\"exchangeRate\", 1)) AS base FROM \"Payment\" p JOIN"
            + " \"Organization\" org ON org.id = p.\"organizationId\" WHERE p.\"organizationId\" = ? AND"
            + " p.direction::text = 'outbound' AND p.status::text <> 'cancelled' AND p.\"voidedAt\" IS NULL AND"
            + " p.\"refundOfId\" IS NULL AND p.\"unallocatedAmount\" > 0 AND (p.\"journalEntryId\" IS NULL OR EXISTS"
            + " (SELECT 1 FROM \"JournalLine\" jl JOIN \"Account\" ja ON ja.id = jl.\"accountId\" JOIN \"AccountCategory\""
            + " jc ON jc.id = ja.\"categoryId\" WHERE jl.\"journalEntryId\" = p.\"journalEntryId\" AND jc.key = 'payable'"
            + " AND jl.\"partnerId\" IS NOT DISTINCT FROM p.\"partnerId\")) GROUP BY 1, 2";
}
