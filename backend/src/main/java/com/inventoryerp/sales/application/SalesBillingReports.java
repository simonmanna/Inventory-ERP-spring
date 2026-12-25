package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesBills.CREDIT_NOTE;
import static com.inventoryerp.sales.application.SalesBills.INVOICE;
import static com.inventoryerp.sales.application.SalesBills.LIVE;
import static com.inventoryerp.sales.application.SalesBills.OWN;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.BRANCH;
import static com.inventoryerp.sales.application.SalesReportKit.CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER_CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.PAYMENT_MODE;
import static com.inventoryerp.sales.application.SalesReportKit.PERIOD;
import static com.inventoryerp.sales.application.SalesReportKit.PRODUCT;
import static com.inventoryerp.sales.application.SalesReportKit.SALESPERSON;
import static com.inventoryerp.sales.application.SalesReportKit.SEARCH;
import static com.inventoryerp.sales.application.SalesReportKit.STATUS;
import static com.inventoryerp.sales.application.SalesReportKit.TEAM;
import static com.inventoryerp.sales.application.SalesReportKit.bar;
import static com.inventoryerp.sales.application.SalesReportKit.line;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.num;
import static com.inventoryerp.sales.application.SalesReportKit.pct;
import static com.inventoryerp.sales.application.SalesReportKit.route;
import static com.inventoryerp.sales.application.SalesReportKit.table;
import static com.inventoryerp.sales.application.SalesReportSet.BILL;
import static com.inventoryerp.sales.application.SalesReportSet.DOC;
import static com.inventoryerp.sales.application.SalesReportSet.OPEN_BILL;
import static com.inventoryerp.sales.application.SalesReportSet.def;
import static com.inventoryerp.sales.application.SalesReportSet.with;
import static com.inventoryerp.sales.application.SalesReportSet.without;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Listing;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Scope;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.persistence.OpeningDocument;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Invoice, collection, commission and return reports of the report center (ADR-S057). Invoices, credit notes, till sales
 * and till refunds are read as one list of bills ({@link SalesBills}), amounts in base currency at the rate each document's
 * journal entry carries.
 */
@Component
@Order(3)
class SalesBillingReports implements SalesReportSet {

    static final String INV = "invoices";
    static final String COL = "collections";
    static final String DISC = SalesRevenueReports.DISC;
    static final String TEAMS = SalesRevenueReports.TEAMS;

    /** The branch of payment {@code pm}: the one it names, else that of the till that took it. */
    static final String PAYMENT_BRANCH = "COALESCE(pm.\"branchId\", (SELECT cr.\"branchId\" FROM \"CashSession\" cs JOIN"
            + " \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = pm.\"cashSessionId\"))";

    /**
     * Payment {@code %1$s} stands. The status is compared as text: under row-level security Postgres may not use the
     * statistics of an enum, takes such a NOT IN for no rows at all, and planned a report over a year for one payment.
     */
    static final String STANDS = "%1$s.\"voidedAt\" IS NULL AND %1$s.status::text NOT IN ('draft', 'cancelled')";

    /**
     * Money received from a customer, of payment {@code pm} by partner {@code p}: not what a supplier paid back, and not a
     * deposit used to pay an invoice, which came in before (ADR-S094 M4). Also the cash collected of the performance module.
     */
    static final String CUSTOMER_RECEIPT = "(pm.direction = 'inbound' AND (p.\"isCustomer\" OR EXISTS (SELECT 1 FROM"
            + " \"PaymentAllocation\" pa WHERE pa.\"paymentId\" = pm.id)) AND NOT (pm.\"paymentMethod\" = 'customer_deposit'"
            + " AND EXISTS (SELECT 1 FROM \"DepositApplication\" du WHERE du.\"paymentId\" = pm.id AND du.kind ="
            + " 'application')))";

    /**
     * Money paid back to a customer, of payment {@code pm} to partner {@code p}: the return of a receipt, or a payment to
     * a customer that is not on a payable account. Somebody can be customer and supplier at once, and paying their bill
     * is no refund. Also the cash collected of the performance module.
     */
    static final String CUSTOMER_REFUND = """
            pm.direction = 'outbound' AND (pm."refundOfId" IS NOT NULL OR p."isCustomer" AND NOT EXISTS (
                SELECT 1 FROM "JournalLine" jl
                  JOIN "Account" ja ON ja.id = jl."accountId"
                  JOIN "AccountCategory" jc ON jc.id = ja."categoryId"
                 WHERE jl."journalEntryId" = pm."journalEntryId" AND jc.key = 'payable'
                   AND jl."partnerId" = pm."partnerId"))""";

    /**
     * Deposit {@code cd} is money of its own; one that comes from a down-payment invoice was received with the payment of
     * that invoice.
     */
    static final String DEPOSIT_RECEIPT = "cd.source = 'receipt' AND cd.status <> 'void'";

    /** Money of a deposit paid back, {@code da}. */
    static final String DEPOSIT_REFUND = "da.kind = 'refund' AND da.\"reversedAt\" IS NULL";

    /** Branch of deposit {@code cd} of sales order {@code so}. */
    static final String DEPOSIT_BRANCH = "COALESCE(cd.\"branchId\", so.\"branchId\")";

    /**
     * Money received from customers less refunds, by payment date, as {@code "salespersonId", "teamId", "branchId",
     * "customerCategoryId", amount} in the functional currency: cash collected of the performance module and the collection
     * targets. What a receipt paid counts for the salesperson of that invoice, what it has not paid yet for the customer's
     * salesperson: the whole receipt counts for that one and each part of it that paid an invoice is moved on, so the rows
     * only make sense added up. A deposit counts when it is received, for the salesperson of its order, and not again when
     * it pays an invoice (ADR-S094 M4). A refund counts against the invoice or credit note it belongs to; what the till
     * pays back in cash without a receipt has none and is no payment document. Gift cards and store credit are left out:
     * that money came in earlier.
     */
    static Sql cashCollected(LocalDate from, LocalDate to) {
        return new Sql("""
                (WITH pay AS (
                    SELECT pm.id, p."salespersonId" AS sp, p."salesTeamId" AS team, p."categoryId" AS category,
                           {branch} AS branch,
                           pm.direction = 'inbound' AS received,
                           CASE WHEN pm.direction = 'inbound' THEN 1 ELSE -1 END
                                * round(pm.amount * pm."exchangeRate", 6) AS amount,
                           CASE WHEN pm.amount > 0 THEN LEAST(pm."allocatedAmount" / pm.amount, 1) ELSE 0 END AS applied
                      FROM "Payment" pm
                      JOIN "Partner" p ON p.id = pm."partnerId"
                     WHERE pm."organizationId" = ? AND {stands}
                       AND pm."paymentMethod" NOT IN ('gift_card', 'store_credit')
                       AND company_between(pm."paymentDate", ?, ?) AND ({receipt} OR {refund})),
                paid AS (
                    SELECT pay.*, a."documentId", a."invoiceId", a.amount AS share
                      FROM pay JOIN "PaymentAllocation" a ON a."paymentId" = pay.id WHERE pay.received
                    UNION ALL
                    SELECT pay.*, NULL, r."invoiceId", (e ->> 'amount')::numeric
                      FROM "PosRefund" r CROSS JOIN LATERAL jsonb_array_elements(r.payments::jsonb) e
                      JOIN pay ON pay.id = e ->> 'paymentId' WHERE r."organizationId" = ?
                    UNION ALL
                    SELECT pay.*, c."creditNoteId", NULL, c.amount
                      FROM "CreditNoteRefund" c JOIN pay ON pay.id = c."paymentId" WHERE c."organizationId" = ?),
                part AS (
                    SELECT paid.sp AS "ownSp", paid.team AS "ownTeam", paid.branch, paid.category,
                           paid.amount * CASE WHEN paid.received THEN paid.applied ELSE 1 END
                                * paid.share / sum(paid.share) OVER (PARTITION BY paid.id) AS amount,
                           COALESCE(d."salespersonId", so."ownerId", rd."salespersonId", rso."ownerId", u.id, paid.sp) AS sp,
                           COALESCE(so."teamId", rso."teamId", paid.team) AS team
                      FROM paid
                      LEFT JOIN "Document" d ON d.id = paid."documentId"
                      LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
                      LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
                      LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
                      LEFT JOIN "Invoice" v ON v.id = paid."invoiceId"
                      LEFT JOIN "User" u ON u.id = v."waiterId"
                     WHERE paid.share > 0)
                SELECT sp AS "salespersonId", team AS "teamId", branch AS "branchId", category AS "customerCategoryId",
                       amount FROM part
                UNION ALL
                SELECT sp, team, branch, category, amount FROM pay
                UNION ALL
                SELECT "ownSp", "ownTeam", branch, category, -amount FROM part
                UNION ALL
                SELECT p."salespersonId", p."salesTeamId", cs."branchId", p."categoryId", -n.amount
                  FROM "PosNoReceiptReturn" n
                  LEFT JOIN "CashSession" cs ON cs.id = n."cashSessionId"
                  LEFT JOIN "Partner" p ON p.id = n."partnerId"
                 WHERE n."organizationId" = ? AND n."refundTo" = 'cash' AND company_between(n."createdAt", ?, ?)
                UNION ALL
                SELECT COALESCE(so."ownerId", p."salespersonId"), COALESCE(so."teamId", p."salesTeamId"), {depositBranch},
                       p."categoryId", round(cd.amount * cd."exchangeRate", 6)
                  FROM "CustomerDeposit" cd
                  LEFT JOIN "SalesOrder" so ON so.id = cd."salesOrderId"
                  LEFT JOIN "Partner" p ON p.id = cd."partnerId"
                 WHERE cd."organizationId" = ? AND {deposit} AND cd."receivedDate" >= ? AND cd."receivedDate" < ?
                UNION ALL
                SELECT COALESCE(so."ownerId", p."salespersonId"), COALESCE(so."teamId", p."salesTeamId"), {depositBranch},
                       p."categoryId", -round(da.amount * cd."exchangeRate", 6)
                  FROM "DepositApplication" da
                  JOIN "CustomerDeposit" cd ON cd.id = da."depositId"
                  LEFT JOIN "SalesOrder" so ON so.id = cd."salesOrderId"
                  LEFT JOIN "Partner" p ON p.id = cd."partnerId"
                 WHERE da."organizationId" = ? AND {depositRefund} AND company_between(da."createdAt", ?, ?))"""
                .replace("{branch}", PAYMENT_BRANCH).replace("{receipt}", CUSTOMER_RECEIPT)
                .replace("{stands}", STANDS.formatted("pm")).replace("{refund}", CUSTOMER_REFUND)
                .replace("{depositBranch}", DEPOSIT_BRANCH).replace("{depositRefund}", DEPOSIT_REFUND)
                .replace("{deposit}", DEPOSIT_RECEIPT), org(), from,
                to.plusDays(1), org(), org(), org(), from, to.plusDays(1), org(), from, to.plusDays(1), org(), from,
                to.plusDays(1));
    }

    /** Method {@code %1$s} by its usual name; some channels write their own. */
    private static final String METHOD = "CASE lower(%1$s) WHEN 'bank_transfer' THEN 'bank' WHEN 'transfer' THEN 'bank' WHEN"
            + " 'momo' THEN 'mobile_money' WHEN 'mtn_momo' THEN 'mobile_money' WHEN 'airtel_money' THEN 'mobile_money' WHEN"
            + " 'check' THEN 'cheque' ELSE lower(%1$s) END";

    /**
     * {@code {what}} of the sale that payment {@code pm} paid, or paid back, most of. A column of its own for each, not a
     * join: Postgres then looks the sale up only in a query that uses it. The CASE is a COALESCE that can use the index:
     * row-level security lets only expressions near the table that Postgres knows to be safe, and a COALESCE is none, so
     * it read all allocations for each payment.
     */
    private static final String PAID_SALE = """
            (SELECT {what}
               FROM (SELECT pa.id, pa."documentId", pa."invoiceId", pa.amount FROM "PaymentAllocation" pa
                      WHERE pa."paymentId" = CASE WHEN pm."refundOfId" IS NULL THEN pm.id ELSE pm."refundOfId" END
                     UNION ALL
                     SELECT cr."paymentId", cr."creditNoteId", NULL, cr.amount FROM "CreditNoteRefund" cr
                      WHERE cr."paymentId" = pm.id) pa
               LEFT JOIN "Document" sd ON sd.id = pa."documentId"
               LEFT JOIN "SalesOrder" so ON sd."sourceType" = 'sales_order' AND so.id = sd."sourceId"
               LEFT JOIN "Document" rd ON rd.id = sd."reversedDocumentId"
               LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
               LEFT JOIN "Invoice" sv ON sv.id = pa."invoiceId"
              ORDER BY pa.amount DESC, pa.id LIMIT 1)""";

    /** Who made the sale that payment {@code pm} paid. */
    private static final String PAID_SELLER = PAID_SALE.replace("{what}", "COALESCE(sd.\"salespersonId\", so.\"ownerId\","
            + " rd.\"salespersonId\", rso.\"ownerId\", (SELECT su.id FROM \"User\" su WHERE su.id = sv.\"waiterId\"))");

    /** The team of the order that payment {@code pm} paid. */
    private static final String PAID_TEAM = PAID_SALE.replace("{what}", "COALESCE(so.\"teamId\", rso.\"teamId\")");

    /**
     * Payments from and to customers, deposits received and paid back ({@code deposit}), and what the till paid back
     * without a receipt; the last two are no payment documents. Four organization parameters. The columns have the same
     * types in each part, literals included, so that Postgres leaves out what a query has no use for.
     */
    static final String PAYMENTS = """
            (SELECT pm.id, '/payments/' || pm.id AS page, pm."paymentNumber" AS number, false AS deposit,
                    pm."paymentDate" AS at, company_day(pm."paymentDate") AS date,
                    {method} AS method, round(pm.amount * pm."exchangeRate", 6) AS amount,
                    round(pm."allocatedAmount" * pm."exchangeRate", 6) AS "allocatedAmount",
                    round(pm."unallocatedAmount" * pm."exchangeRate", 6) AS "unallocatedAmount", pm.status::text AS status,
                    {receipt} AS received, {refund} AS refunded, pm."partnerId", p.name AS customer,
                    p."categoryId" AS "customerCategoryId", {branch} AS "branchId",
                    COALESCE({seller}, p."salespersonId") AS "salespersonId",
                    COALESCE({team}, p."salesTeamId") AS "teamId",
                    pm.reference, concat_ws(' ', pm."paymentNumber", pm.reference, p.name, p.code) AS text
               FROM "Payment" pm JOIN "Partner" p ON p.id = pm."partnerId"
              WHERE pm."organizationId" = ? AND {stands}
             UNION ALL
             SELECT n.id, NULL, n.number, false, n."createdAt", company_day(n."createdAt"), n."refundTo", n.amount, 0::numeric, 0::numeric,
                    'posted', false, true, n."partnerId", p.name, p."categoryId", cs."branchId", p."salespersonId",
                    p."salesTeamId", n.reason, concat_ws(' ', n.number, n.reason, p.name, p.code)
               FROM "PosNoReceiptReturn" n LEFT JOIN "CashSession" cs ON cs.id = n."cashSessionId"
               LEFT JOIN "Partner" p ON p.id = n."partnerId"
              WHERE n."organizationId" = ?
             UNION ALL
             SELECT cd.id, '/sales/deposits?deposit=' || cd.id, cd.number, true, cd."receivedDate"::timestamp,
                    cd."receivedDate", {depositMethod}, round(cd.amount * cd."exchangeRate", 6),
                    round(cd."appliedAmount" * cd."exchangeRate", 6),
                    round((cd.amount - cd."appliedAmount" - cd."refundedAmount") * cd."exchangeRate", 6), 'posted', true,
                    false, cd."partnerId", p.name, p."categoryId", {depositBranch}, COALESCE(so."ownerId", p."salespersonId"),
                    COALESCE(so."teamId", p."salesTeamId"), COALESCE(cd.reference, so.number),
                    concat_ws(' ', cd.number, cd.reference, so.number, p.name, p.code)
               FROM "CustomerDeposit" cd LEFT JOIN "SalesOrder" so ON so.id = cd."salesOrderId"
               LEFT JOIN "Partner" p ON p.id = cd."partnerId"
              WHERE cd."organizationId" = ? AND {deposit}
             UNION ALL
             SELECT da.id, '/sales/deposits?deposit=' || cd.id, cd.number, true, da."createdAt", company_day(da."createdAt"),
                    (SELECT CASE WHEN rc.key IN ('cash', 'petty_cash') THEN 'cash' WHEN rc.key = 'mobile_money' THEN rc.key
                                 ELSE 'bank' END
                       FROM "JournalLine" rl JOIN "Account" ra ON ra.id = rl."accountId"
                       JOIN "AccountCategory" rc ON rc.id = ra."categoryId"
                      WHERE rl."journalEntryId" = da."paymentId" AND rl."baseCredit" > 0 ORDER BY rl."baseCredit" DESC LIMIT 1),
                    round(da.amount * cd."exchangeRate", 6), 0::numeric, 0::numeric, 'posted', false, true, cd."partnerId",
                    p.name, p."categoryId", {depositBranch}, COALESCE(so."ownerId", p."salespersonId"),
                    COALESCE(so."teamId", p."salesTeamId"), COALESCE(cd.reference, so.number),
                    concat_ws(' ', cd.number, cd.reference, so.number, p.name, p.code)
               FROM "DepositApplication" da JOIN "CustomerDeposit" cd ON cd.id = da."depositId"
               LEFT JOIN "SalesOrder" so ON so.id = cd."salesOrderId"
               LEFT JOIN "Partner" p ON p.id = cd."partnerId"
              WHERE da."organizationId" = ? AND {depositRefund})"""
            .replace("{method}", METHOD.formatted("pm.\"paymentMethod\"")).replace("{receipt}", CUSTOMER_RECEIPT)
            .replace("{refund}", "(" + CUSTOMER_REFUND + ")").replace("{branch}", PAYMENT_BRANCH)
            .replace("{stands}", STANDS.formatted("pm"))
            .replace("{seller}", PAID_SELLER).replace("{team}", PAID_TEAM).replace("{depositMethod}", METHOD.formatted("cd.\"paymentMethod\""))
            .replace("{depositBranch}", DEPOSIT_BRANCH).replace("{depositRefund}", DEPOSIT_REFUND)
            .replace("{deposit}", DEPOSIT_RECEIPT);

    private static final Scope PAYMENT_SCOPE = new Scope("y.at").by(BRANCH, "y.\"branchId\"")
            .by(SALESPERSON, "y.\"salespersonId\"").by(TEAM, "y.\"teamId\"").by(CUSTOMER, "y.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "y.\"customerCategoryId\"").by(PAYMENT_MODE, "y.method").search("y.text");

    /** A report with one row per customer {@code p}: their own salesperson and team. */
    static final Scope CUSTOMER_SCOPE = new Scope(null).by(SALESPERSON, "p.\"salespersonId\"")
            .by(TEAM, "p.\"salesTeamId\"").by(CUSTOMER, "p.id").by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .search("p.name", "p.code", "p.phone");

    private static final List<String> PAYMENT_FILTERS = List.of(PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER,
            CUSTOMER_CATEGORY, PAYMENT_MODE, SEARCH);

    private final SalesDb db;
    private final SalesReportFacts facts;
    private final SalesCommissionService commissions;

    SalesBillingReports(SalesDb db, SalesReportFacts facts, SalesCommissionService commissions) {
        this.db = db;
        this.facts = facts;
        this.commissions = commissions;
    }

    @Override
    public List<Def> definitions() {
        List<Def> d = new ArrayList<>();
        // ---- invoices
        d.add(def("invoice-register", INV, "Sales Invoice Register", "All sales invoices and till sales of the period.",
                with(BILL, STATUS), f -> invoices(f, "", "register")).choice(STATUS, null, "not_paid|Not paid",
                        "partial|Partly paid", "paid|Paid", "overpaid|Overpaid"));
        d.add(def("outstanding-invoices", INV, "Outstanding Invoices", "Every invoice with a balance on the day you"
                + " choose.", OPEN_BILL, f -> invoices(f, "", "open")).asOf("Open on"));
        d.add(def("paid-invoices", INV, "Paid Invoices", "Fully paid invoices.", BILL,
                f -> invoices(f, only("b.\"paymentStatus\" IN ('paid', 'overpaid')"), "list")));
        d.add(def("unpaid-invoices", INV, "Unpaid Invoices", "Invoices with no payment yet.", BILL,
                f -> invoices(f, OWED + only("b.\"paymentStatus\" = 'not_paid'"), "list")));
        d.add(def("partially-paid-invoices", INV, "Partially Paid Invoices", "Invoices with an outstanding balance"
                + " after part payment.", BILL, f -> invoices(f, OWED + only("b.\"paymentStatus\" = 'partial'"),
                        "list")));
        d.add(def("overdue-invoices", INV, "Overdue Invoices", "Open invoices past their due date.", OPEN_BILL,
                f -> invoices(f, " AND b.\"dueDate\" < '" + f.asOf() + "'", "overdue")).asOf("Overdue on"));
        d.add(def("credit-sales", INV, "Credit Sales", "Invoices sold on credit terms (not paid at sale).",
                without(BILL, PAYMENT_MODE), f -> invoices(f, only("COALESCE(b.\"paymentMode\", 'credit') = 'credit'"),
                        "list")));
        d.add(def("cash-sales", INV, "Cash Sales", "Invoices paid at the time of sale (cash, card, mobile money).",
                BILL, f -> invoices(f, only("b.\"paymentMode\" IN ('cash', 'card', 'mobile_money', 'mixed')"), "list"))
                .choice(PAYMENT_MODE, null, "cash|Cash", "card|Card", "mobile_money|Mobile money", "mixed|Mixed"));
        d.add(def("invoice-aging", INV, "Invoice Aging", "Outstanding invoices by customer in aging buckets.", OPEN_BILL,
                this::aging).asOf("Aged on"));
        d.add(def("cancelled-invoices", INV, "Cancelled Invoices", "Cancelled or voided invoices.", BILL,
                f -> invoices(f, null, "cancelled")));
        d.add(def("sales-tax", INV, "Sales Tax Report", "Taxable sales and tax by tax rate (credit notes deducted).",
                BILL, this::salesTax));
        d.add(def("invoice-due-dates", INV, "Invoice Due Date Report", "Open invoices that fall due in the coming days.",
                with(OPEN_BILL, "days"), f -> invoices(f, " AND b.\"dueDate\" >= '" + f.asOf() + "' AND b.\"dueDate\" <= '"
                        + f.asOf().plusDays(f.days()) + "'", "due")).days("Due within (days)", 14).asOf("Counted from"));
        d.add(def("billing-summary", INV, "Sales Billing Summary", "Invoiced, credited, paid and outstanding by period.",
                with(BILL, "groupBy"), this::billingSummary));
        d.add(def("credit-notes", INV, "Credit Note Register", "Credit notes issued to customers and refunds at the till.",
                BILL, this::creditNotes));
        // ---- collections
        d.add(byMethod(def("collection-summary", COL, "Sales Collection Summary", "Receipts by period and payment method.",
                with(PAYMENT_FILTERS, "groupBy"), f -> collections(f, f.bucket()))));
        d.add(byMethod(def("daily-collections", COL, "Daily Collection Report", "Receipts per day by payment method.",
                PAYMENT_FILTERS, f -> collections(f, Bucket.DAY))));
        d.add(byMethod(def("customer-payments", COL, "Customer Payment History", "Every receipt from customers.",
                PAYMENT_FILTERS, f -> payments(f, " AND y.received", "register"))));
        d.add(byMethod(def("payment-methods", COL, "Payment Method Analysis", "Receipts by cash, bank, mobile money and"
                + " other methods.", PAYMENT_FILTERS, this::methods)));
        d.add(def("outstanding-balances", COL, "Outstanding Customer Balances",
                "Open invoices, unapplied credits and payments and the net amount each customer owes.",
                List.of(BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, SEARCH), this::balances));
        d.add(def("customer-receivables", COL, "Customer Receivables",
                "Invoiced and collected in the period, outstanding and overdue now, per customer.",
                List.of(PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, SEARCH), this::receivables));
        d.add(def("collection-performance", COL, "Collection Performance",
                "Amounts falling due vs collected per period and the collection rate.", with(BILL, "groupBy"),
                this::collectionPerformance));
        d.add(def("advance-payments", COL, "Advance Payments", "Customer deposits and advances with their applied and"
                + " remaining balance.", List.of(PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, STATUS,
                        SEARCH), this::deposits).choice(STATUS, null, "open|Open", "closed|Closed", "void|Void"));
        d.add(byMethod(def("unallocated-payments", COL, "Unallocated Customer Payments", "Receipts not yet allocated to"
                + " invoices; deposits held are in Advance Payments.", PAYMENT_FILTERS, f -> payments(f, " AND y.received AND"
                        + " NOT y.deposit AND y.\"unallocatedAmount\" > 0", "unallocated"))));
        d.add(byMethod(def("refunds", COL, "Refund Report", "Refunds paid to customers.", PAYMENT_FILTERS,
                f -> payments(f, " AND y.refunded", "refund"))));
        d.add(def("payment-allocations", COL, "Payment Allocation Report", "Receipts allocated against invoices and"
                + " the days the customer took to pay.", BILL, this::allocations));
        d.add(def("salesperson-collections", TEAMS, "Salesperson Collection Performance",
                "Customer payments allocated to each representative's invoices.", BILL, this::collectionsBySalesperson));
        d.add(def("commissions", TEAMS, "Sales Commission Report", "Commission earned under the approved rules.",
                Permissions.SALES__COMMISSION_READ, List.of(PERIOD, SALESPERSON), this::commissionReport));
        // ---- discounts & returns
        d.add(def("discount-approvals", DISC, "Discount Approval Report",
                "Orders and quotations that needed approval, with their maximum discount.", with(DOC, STATUS),
                this::approvals).choice(STATUS, null, "pending|Awaiting approval", "approved|Approved",
                        "rejected|Rejected", "draft|Draft"));
        d.add(def("return-register", DISC, "Sales Returns Register", "All customer returns, till refunds included.",
                with(DOC, STATUS), this::returnRegister).choice(STATUS, null, "requested|Requested", "approved|Approved",
                        "received|Received", "inspected|Inspected", "closed|Closed", "rejected|Rejected",
                        "cancelled|Cancelled"));
        d.add(def("returns-by-product", DISC, "Sales Return by Product", "Returned quantities per product.", DOC,
                this::returnsByProduct));
        d.add(def("returns-by-customer", DISC, "Sales Return by Customer", "Returns per customer.", DOC,
                f -> returnGroup(f, "x.\"partnerId\"", "Customer")));
        d.add(def("return-reasons", DISC, "Sales Return Reasons", "Returns by reason (wrong grade, damaged, short"
                + " quantity, …).", DOC, f -> returnGroup(f, "x.reason", "Reason")));
        d.add(def("return-value", DISC, "Sales Return Value", "Credit-note value of returns by period.",
                with(DOC, "groupBy"), this::returnValue));
        return d;
    }

    /** How money comes, as the filter of the reports on receipts offers it. */
    private static final List<String> METHODS = List.of("cash", "bank", "mobile_money", "card", "cheque",
            "customer_deposit", "gift_card", "store_credit");

    /** Said of receipts that hold gift cards or store credit used. */
    private static Report earlierMoney(Report rep, Collection<String> methods) {
        return methods.contains("gift_card") || methods.contains("store_credit") ? rep.note("Gift cards and store credit"
                + " used are included. Cash collected in the targets and the presentation leaves them out, because that money"
                + " came in earlier.") : rep;
    }

    /** The payment-mode filter of a report on receipts: how the money came. */
    private static Def byMethod(Def d) {
        return d.set(PAYMENT_MODE, new SalesReportKit.Param("Payment method", null, SalesReportKit.options(METHODS.stream()
                .map(m -> m + "|" + methodLabel(m)).toArray(String[]::new)), null));
    }

    // ------------------------------------------------------------------ invoices

    private static final String OWED = " AND b.\"amountResidual\" > 0";

    private static String only(String condition) {
        return " AND " + SalesReportKit.workedOut(condition);
    }

    /**
     * A list of invoices. {@code variant}: {@code register} (with how much of it was paid), {@code list} (the same, all of
     * one kind), {@code open}, {@code overdue} and {@code due} (what is owed on the day of the filter) or {@code cancelled}.
     * A balance taken over from other books is in the lists of what is owed, with the number and date of the old
     * invoice, and not in those of what was invoiced in the period.
     */
    private Report invoices(Filter f, String where, String variant) {
        boolean owed = List.of("open", "overdue", "due").contains(variant);
        boolean cancelled = "cancelled".equals(variant);
        Listing all = new Listing(db, owed ? SalesBills.open(f, INVOICE, f.asOf(), where)
                : SalesBills.of(f, INVOICE, OWN + (cancelled ? only("b.status = 'cancelled'") : LIVE + where)));
        String late = "DATE '" + f.asOf() + "' - x.\"dueDate\"";
        Map<String, Object> t = all.totals("subtotal", "taxAmount", "totalAmount", "amountPaid", "amountResidual",
                "settled|COALESCE(sum(x.\"totalAmount\" - x.\"amountResidual\"), 0)",
                "credited|COALESCE(sum(x.\"totalAmount\" - x.\"amountPaid\" - x.\"writtenOff\" - x.\"amountResidual\"), 0)",
                "writtenOff",
                "customers|count(DISTINCT x.\"partnerId\")", "avgLate|round(avg(" + late + "), 1)");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows(owed ? "x.\"dueDate\", x.number, x.id"
                : "x.date DESC, x.number DESC, x.id", f.cap());
        boolean old = false;
        boolean oldDate = false;
        for (Map<String, Object> r : rows) {
            old |= SalesBills.old(r);
            oldDate |= r.get("billedOn") != null;
            Long od = SalesReportKit.daysBetween(r.get("dueDate"), f.asOf());
            r.put("daysOverdue", od != null && od > 0 && dec(r.get("amountResidual")).signum() > 0 ? od : null);
            r.put("daysToDue", od == null ? null : -od);
            r.put("channelLabel", SalesReportFacts.CHANNELS.get(str(r.get("channel"))));
            r.put("settled", num(dec(r.get("totalAmount")).subtract(dec(r.get("amountResidual")))));
            r.put("credited", num(dec(r.get("settled")).subtract(dec(r.get("amountPaid"))).subtract(dec(r.get(
                    "writtenOff")))));
            route(r, SalesBills.routeOf(r));
        }
        List<String> spec = new ArrayList<>(List.of("number|Invoice|text", "date|Date|date", "customer|Customer|text",
                "salesperson|Salesperson|text", "branch|Branch|text", "channelLabel|Channel|text"));
        if (old) {
            spec.addAll(2, oldDate ? List.of("oldNumber|Old invoice|text", "billedOn|Old date|date")
                    : List.of("oldNumber|Old invoice|text"));
        }
        if (cancelled) {
            spec.addAll(List.of("cancelledOn|Cancelled|date", "totalAmount|Total|money", "notes|Notes|text"));
        } else {
            spec.add("dueDate|Due|date");
            spec.addAll(!owed ? List.of("paymentMode|Payment mode|status", "paymentStatus|Payment|status",
                    "subtotal|Net|money", "taxAmount|Tax|money", "totalAmount|Total|money", "amountPaid|Paid|money",
                    "credited|Credited|money") : List.of("due".equals(variant) ? "daysToDue|Days to due|days"
                            : "daysOverdue|Days overdue|days", "totalAmount|Total|money",
                            "settled|Paid or credited|money"));
            if (!owed && lost(t)) {
                spec.add("writtenOff|Written off|money");
            }
            spec.add("amountResidual|Outstanding|money");
        }
        Report rep = table(rows, spec.toArray(String[]::new)).total("number", "Total").totals(t, "subtotal", "taxAmount",
                "totalAmount", "amountPaid", "credited", "writtenOff", "settled", "amountResidual");
        if (owed) {
            rep.first(rows.size(), count).kpi("count", "Invoices", count, "count").kpi("outstanding", "Outstanding",
                    t.get("amountResidual"), "money").kpi("customers", "Customers", t.get("customers"), "count");
        } else {
            rep.latest(rows.size(), count).kpi("count", "Invoices", count, "count").kpi("total", cancelled ? "Cancelled"
                    : "Invoiced", t.get("totalAmount"), "money");
        }
        if (!owed && !cancelled) {
            rep.kpi("paid", "Paid", t.get("amountPaid"), "money").kpi("outstanding", "Outstanding",
                    t.get("amountResidual"), "money");
        }
        switch (variant) {
            case "overdue", "open" -> {
                if ("overdue".equals(variant)) {
                    rep.kpi("avgLate", "Avg days overdue", t.get("avgLate"), "days");
                } else {
                    rep.kpi("overdue", "Overdue", all.totals("overdue|COALESCE(sum(x.\"amountResidual\") FILTER (WHERE "
                            + late + " > 0), 0)").get("overdue"), "money");
                }
                rep.chart("hbar", "label", bar("amountResidual", "Outstanding"))
                        .chartTop(all.by("COALESCE(x.customer, '(none)')", "amountResidual"), "amountResidual", 15);
            }
            case "due" -> {
                List<Map<String, Object>> days = all.by("to_char(x.\"dueDate\", 'YYYY-MM-DD')", "amountResidual");
                days.sort(java.util.Comparator.comparing(r -> str(r.get("label"))));
                rep.chart("bar", "label", bar("amountResidual", "Falling due")).chartData(days);
            }
            case "register" -> {
                List<Map<String, Object>> byStatus = all.by("x.\"paymentStatus\"", "totalAmount");
                byStatus.forEach(r -> r.put("label", SalesReportKit.label(str(r.get("label")))));
                rep.chart("pie", "label", bar("totalAmount", "Invoiced")).chartData(byStatus);
            }
            default -> rep.chart("bar", "label", bar("totalAmount", cancelled ? "Cancelled" : "Invoiced"))
                    .chartData(all.by(f.trend(), "x.date", f, "totalAmount"));
        }
        return whole(f, rep);
    }

    /** Whether an amount was written off: only then does a report say so. */
    private static boolean lost(Map<String, Object> totals) {
        return dec(totals.get("writtenOff")).signum() != 0;
    }

    /** Bills are listed whole, also when they were chosen by one of the things on them. */
    private static Report whole(Filter f, Report rep) {
        return f.picked(PRODUCT) || f.picked(CATEGORY) ? rep.note("Amounts are of the whole document, also when only one of"
                + " its products matches the filter.") : rep;
    }

    private Report creditNotes(Filter f) {
        Listing all = new Listing(db, SalesBills.of(f, CREDIT_NOTE, LIVE));
        Map<String, Object> t = all.totals("subtotal", "taxAmount", "totalAmount", "amountResidual",
                "settled|COALESCE(sum(x.\"totalAmount\" - x.\"amountResidual\"), 0)",
                "writtenOff|COALESCE(sum(x.\"totalAmount\") FILTER (WHERE x.\"badDebt\"), 0)");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.number DESC, x.id", f.cap());
        Map<String, Object> returns = new java.util.HashMap<>();
        db.rows("SELECT \"creditNoteId\" AS id, number FROM \"SalesReturn\" WHERE \"organizationId\" = ? AND"
                + " \"creditNoteId\" IS NOT NULL", org()).forEach(r -> returns.put(str(r.get("id")), r.get("number")));
        rows.forEach(r -> {
            SalesBills.old(r);
            r.put("return", returns.get(str(r.get("id"))));
            r.put("channelLabel", SalesReportFacts.CHANNELS.get(str(r.get("channel"))));
            r.put("settled", num(dec(r.get("totalAmount")).subtract(dec(r.get("amountResidual")))));
            r.put("writtenOff", Boolean.TRUE.equals(r.get("badDebt")) ? r.get("totalAmount") : 0);
            route(r, SalesBills.routeOf(r));
        });
        List<String> spec = new ArrayList<>(List.of("number|Credit note|text", "date|Date|date", "customer|Customer|text",
                "against|Against|text", "return|Return|text", "salesperson|Salesperson|text", "channelLabel|Channel|text",
                "subtotal|Net|money", "taxAmount|Tax|money", "totalAmount|Total|money"));
        if (lost(t)) {
            spec.add("writtenOff|of which written off|money");
        }
        spec.addAll(List.of("settled|Applied or refunded|money", "amountResidual|Unapplied|money",
                "notes|Reason / notes|text"));
        Report rep = table(rows, spec.toArray(String[]::new)).total("number", "Total").totals(t, "subtotal", "taxAmount",
                "totalAmount", "writtenOff", "settled", "amountResidual").latest(rows.size(), count);
        rep.kpi("count", "Credit notes", count, "count").kpi("value", "Credited", money(dec(t.get("totalAmount")).subtract(
                dec(t.get("writtenOff")))), "money").kpi("unapplied", "Not yet applied", t.get("amountResidual"), "money");
        if (lost(t)) {
            rep.kpi("writtenOff", "Written off", t.get("writtenOff"), "money").note("Writing off a bad debt makes a credit note"
                    + " too. It is no credit to the customer, so Credited leaves it out.");
        }
        rep.chart("bar", "label", bar("totalAmount", "Credited")).chartData(all.by(f.trend(), "x.date", f,
                "totalAmount"));
        return whole(f, rep);
    }

    private Report aging(Filter f) {
        Listing all = new Listing(db, SalesBills.open(f, INVOICE, f.asOf(), ""));
        String late = "(DATE '" + f.asOf() + "' - x.\"dueDate\")";
        String[] sums = {bucket("current", "(" + late + " <= 0 OR x.\"dueDate\" IS NULL)"),
                bucket("d1_30", late + " BETWEEN 1 AND 30"),
            bucket("d31_60", late + " BETWEEN 31 AND 60"), bucket("d61_90", late + " BETWEEN 61 AND 90"),
            bucket("d90", late + " > 90"), "total|COALESCE(sum(x.\"amountResidual\"), 0)", "customer|min(x.customer)",
            "undated|count(*) FILTER (WHERE x.\"dueDate\" IS NULL)"};
        List<Map<String, Object>> rows = all.by("x.\"partnerId\"", sums);
        Map<String, Object> t = all.totals(sums);
        rows.forEach(r -> {
            r.remove("undated");
            r.put("partnerId", r.get("label"));
            r.put("invoices", r.get("count"));
            r.put("overduePercent", pct(dec(r.get("total")).subtract(dec(r.get("current"))), dec(r.get("total"))));
            SalesReportKit.drill(r, "outstanding-invoices", "partnerId", r.get("partnerId") == null ? SalesReportKit.NONE
                    : r.get("partnerId"), "asOf", f.asOf());
        });
        rows.sort(SalesReportKit.byDesc("total"));
        BigDecimal overdue = dec(t.get("total")).subtract(dec(t.get("current")));
        Report rep = table(SalesReportKit.top(rows, f.cap()), "customer|Customer|text", "invoices|Invoices|count",
                "current|Current / not due|money", "d1_30|1–30 days|money", "d31_60|31–60 days|money",
                "d61_90|61–90 days|money", "d90|Over 90 days|money", "total|Outstanding|money",
                "overduePercent|Overdue %|percent").total("customer", "Total").total("invoices", t.get("count"))
                .totals(t, "current", "d1_30", "d31_60", "d61_90", "d90", "total")
                .total("overduePercent", pct(overdue, dec(t.get("total")))).top(Math.min(rows.size(), f.cap()), rows.size());
        rep.kpi("total", "Outstanding", t.get("total"), "money").kpi("current", "Not yet due", t.get("current"), "money")
                .kpi("overdue", "Overdue", money(overdue), "money",
                        SalesReportFacts.hint("", rep.totals.get("overduePercent"), " of balance"))
                .kpi("d90", "Over 90 days", t.get("d90"), "money");
        List<Map<String, Object>> data = new ArrayList<>();
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("current", "Current");
        labels.put("d1_30", "1–30");
        labels.put("d31_60", "31–60");
        labels.put("d61_90", "61–90");
        labels.put("d90", "90+");
        labels.forEach((k, label) -> data.add(Obj.of("label", label, "value", t.get(k))));
        rep.chart("bar", "label", bar("value", "Outstanding")).chartData(data);
        rep.note("Aged by due date. An invoice without one is due on its own date, as in Accounting.");
        return dec(t.get("undated")).signum() == 0 ? rep
                : rep.note("An old balance without a due date is never overdue.");
    }

    private static String bucket(String key, String when) {
        return key + "|COALESCE(sum(x.\"amountResidual\") FILTER (WHERE " + when + "), 0)";
    }

    /** A tax belongs to a line, so a product or category picks lines here and not whole bills. */
    private static final Scope TAX_SCOPE = SalesBills.SCOPE.dated("b.at").by(PRODUCT, "l.item").by(CATEGORY,
            SalesBills.LINE_CATEGORY);

    private Report salesTax(Filter f) {
        Sql s = new Sql("SELECT t.name AS tax, t.code, t.rate, b.id, CASE WHEN b.type = 'credit_note' THEN -1 ELSE 1 END *"
                + " l.subtotal * b.rate AS base, CASE WHEN b.type = 'credit_note' THEN -1 ELSE 1 END *"
                + " COALESCE(l.\"taxAmount\", 0) * b.rate AS \"taxAmount\", t.id IS NOT NULL AS taxed FROM "
                + SalesBills.view(null) + " b JOIN " + SalesBills.LINES + " l ON l.bill = b.id" + SalesBills.TO_CATEGORY
                + " LEFT JOIN \"Tax\" t ON t.id = l.\"taxId\" WHERE b.live" + OWN, SalesBills.params());
        SalesReportKit.apply(s, f, TAX_SCOPE, true);
        // untaxed lines are sales only when they post to revenue: not an advance or a rounding
        s.add(" AND (l.\"taxId\" IS NOT NULL OR l.\"accountId\" IS NULL OR EXISTS (SELECT 1 FROM \"Account\" ra JOIN"
                + " \"AccountCategory\" rc ON rc.id = ra.\"categoryId\" WHERE ra.id = l.\"accountId\" AND"
                + " rc.classification = 'revenue'))");
        Listing all = new Listing(db, s);
        String[] sums = {"base", "taxAmount", "documents|count(DISTINCT x.id)", "code|min(x.code)", "rate|max(x.rate)"};
        List<Map<String, Object>> rows = all.by("COALESCE(x.tax, 'No tax')", sums);
        Map<String, Object> t = all.totals("base", "taxAmount", "documents|count(DISTINCT x.id)",
                "taxed|COALESCE(sum(x.base) FILTER (WHERE x.taxed), 0)");
        rows.sort(SalesReportKit.byDesc("base"));
        rows.forEach(r -> {
            r.put("gross", money(dec(r.get("base")).add(dec(r.get("taxAmount")))));
            r.put("effective", pct(dec(r.get("taxAmount")), dec(r.get("base"))));
        });
        Report rep = table(rows, "label|Tax|text", "code|Code|text", "rate|Rate %|percent", "documents|Documents|count",
                "base|Sales before tax|money", "taxAmount|Tax|money", "gross|Sales incl. tax|money",
                "effective|Effective rate %|percent").total("label", "Total").totals(t, "documents", "base", "taxAmount")
                .total("gross", money(dec(t.get("base")).add(dec(t.get("taxAmount")))));
        rep.kpi("base", "Taxable sales", t.get("taxed"), "money").kpi("tax", "Output tax", t.get("taxAmount"), "money")
                .kpi("effective", "Effective rate", pct(dec(t.get("taxAmount")), dec(t.get("taxed"))), "percent")
                .kpi("untaxed", "Sales without tax", money(dec(t.get("base")).subtract(dec(t.get("taxed")))), "money");
        rep.chart("pie", "label", bar("taxAmount", "Tax"));
        return rep.note("Operational view of the sales documents; the tax return comes from Accounting → Tax.");
    }

    /**
     * What was billed and what became of it. Money paid back is no longer paid, also what the till gave back without a
     * receipt; an amount written off stays billed and is shown as lost. A balance taken over from other books was
     * billed there, so neither it nor what was paid of it is in here.
     */
    private Report billingSummary(Filter f) {
        Bucket b = f.bucket();
        Listing invoices = new Listing(db, SalesBills.of(f, INVOICE, LIVE + OWN));
        Listing credits = new Listing(db, SalesBills.of(f, CREDIT_NOTE, LIVE + " AND NOT b.\"badDebt\""));
        String[] sums = {"invoiced|COALESCE(sum(x.\"totalAmount\"), 0)", "received|COALESCE(sum(x.\"amountPaid\"), 0)",
            "writtenOff", "outstanding|COALESCE(sum(x.\"amountResidual\"), 0)"};
        String[] back = {"credited|COALESCE(sum(x.\"totalAmount\"), 0)", "returned|COALESCE(sum(x.\"totalAmount\") FILTER"
                + " (WHERE x.\"saleId\" IS NULL AND x.\"paymentMode\" = 'cash'), 0)"};
        List<Map<String, Object>> rows = invoices.by(b, "x.date", f, sums);
        List<Map<String, Object>> credited = credits.by(b, "x.date", f, back);
        Map<String, Object> t = invoices.totals(sums);
        Map<String, Object> given = credits.totals(back);
        for (int i = 0; i <= rows.size(); i++) {
            Map<String, Object> r = i < rows.size() ? rows.get(i) : t;
            Map<String, Object> c = i < rows.size() ? credited.get(i) : given;
            BigDecimal net = dec(r.get("invoiced")).subtract(dec(c.get("credited")));
            BigDecimal paid = dec(r.get("received")).subtract(dec(c.get("returned")));
            r.put("invoices", r.get("count"));
            r.put("credited", c.get("credited"));
            r.put("net", money(net));
            r.put("paid", money(paid));
            r.put("collected", net.signum() > 0 ? pct(paid, net) : null);
        }
        List<String> spec = new ArrayList<>(List.of("label|Period|text", "invoices|Invoices|count", "invoiced|Invoiced|money",
                "credited|Credit notes|money", "net|Net billed|money", "paid|Paid to date|money"));
        if (lost(t)) {
            spec.add("writtenOff|Written off|money");
        }
        spec.addAll(List.of("outstanding|Outstanding|money", "collected|Collected %|percent"));
        Report rep = table(rows, spec.toArray(String[]::new)).total("label", "Total").totals(t, "invoices", "invoiced",
                "credited", "net", "paid", "writtenOff", "outstanding", "collected");
        rep.kpi("invoiced", "Total invoiced", t.get("invoiced"), "money").kpi("paid", "Paid", t.get("paid"), "money")
                .kpi("outstanding", "Outstanding", t.get("outstanding"), "money")
                .kpi("collected", "Collected", t.get("collected"), "percent");
        rep.per(b).chart("combo", "label", bar("invoiced", "Invoiced"), bar("paid", "Paid"), line("outstanding",
                "Outstanding"));
        return whole(f, rep);
    }

    // ------------------------------------------------------------------ collections

    /** The payments {@code y} that match {@code f}, with the name of their branch. */
    private static Sql paymentQuery(Filter f, boolean period, String where) {
        Sql s = new Sql("SELECT y.*, (SELECT br.name FROM \"Branch\" br WHERE br.id = y.\"branchId\") AS branch FROM "
                + PAYMENTS + " y WHERE 1 = 1", org(), org(), org(), org());
        SalesReportKit.apply(s, f, PAYMENT_SCOPE, period);
        return s.add(where);
    }

    static String methodLabel(String m) {
        if (m == null) {
            return "Other";
        }
        return switch (m) {
            case "cash" -> "Cash";
            case "bank" -> "Bank";
            case "mobile_money" -> "Mobile money";
            case "card" -> "Card";
            case "cheque" -> "Cheque";
            case "gift_card" -> "Gift card";
            case "store_credit" -> "Store credit";
            case "customer_deposit" -> "Customer deposit";
            default -> SalesReportKit.label(m);
        };
    }

    /** The id of a till refund in the reference of its payment ("Refund 8ce7… of PAY-2026-000080"): nothing to read. */
    private static final Pattern ID = Pattern.compile(" [0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private Report payments(Filter f, String where, String variant) {
        Listing all = new Listing(db, paymentQuery(f, true, where));
        Map<String, Object> t = all.totals("amount", "allocatedAmount", "unallocatedAmount");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.at DESC, x.number DESC, x.id", f.cap());
        rows.forEach(r -> {
            r.put("methodLabel", methodLabel(str(r.get("method"))));
            r.computeIfPresent("reference", (k, v) -> ID.matcher(v.toString()).replaceAll(""));
            route(r, str(r.get("page")));
        });
        boolean refund = "refund".equals(variant);
        List<String> spec = new ArrayList<>(List.of("number|Receipt|text", "date|Date|date", "customer|Customer|text",
                "branch|Branch|text", "methodLabel|Method|text", "reference|Reference|text"));
        spec.addAll(refund ? List.of("amount|Refunded|money", "status|Status|status") : List.of("amount|Amount|money",
                "allocatedAmount|Allocated|money", "unallocatedAmount|Unallocated|money"));
        Report rep = table(rows, spec.toArray(String[]::new)).total("number", "Total").totals(t, "amount")
                .latest(rows.size(), count);
        rep.kpi("count", refund ? "Refunds" : "Receipts", count, "count").kpi("amount", refund ? "Refunded" : "Received",
                t.get("amount"), "money");
        if (!refund) {
            rep.totals(t, "allocatedAmount", "unallocatedAmount").kpi("unallocated", "Unallocated",
                    t.get("unallocatedAmount"), "money");
        }
        return rep.chart("bar", "label", bar("amount", "Amount")).chartData(all.by(f.trend(), "x.date", f, "amount"));
    }

    private Report collections(Filter f, Bucket b) {
        Listing all = new Listing(db, paymentQuery(f, true, " AND y.received"));
        Map<String, String> columns = new LinkedHashMap<>();
        all.by("x.method").stream().map(r -> str(r.get("label"))).sorted().forEach(m -> columns.put("m_"
                + m.replaceAll("[^a-z0-9_]", "_"), m));
        String[] sums = Stream.concat(columns.entrySet().stream().map(c -> c.getKey() + "|COALESCE(sum(x.amount) FILTER"
                + " (WHERE x.method = '" + c.getValue().replace("'", "''") + "'), 0)"),
                Stream.of("total|COALESCE(sum(x.amount), 0)")).toArray(String[]::new);
        List<Map<String, Object>> rows = all.by(b, "x.date", f, sums);
        Map<String, Object> t = all.totals(sums);
        List<String> periods = b.keys(f.from(), f.to());
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            r.put("receipts", r.get("count"));
            SalesReportKit.drill(r, "customer-payments", b, periods.get(i), f);
        }
        Report rep = new Report().col("label", "Period", "text").col("receipts", "Receipts", "count");
        List<SalesReportKit.Series> series = new ArrayList<>();
        columns.forEach((key, method) -> {
            rep.col(key, methodLabel(method), "money");
            series.add(bar(key, methodLabel(method)));
        });
        rep.col("total", "Total collected", "money").rows(rows).total("label", "Total").total("receipts", t.get("count"))
                .totals(t, columns.keySet().toArray(String[]::new)).totals(t, "total");
        rep.kpi("total", "Collected", t.get("total"), "money").kpi("receipts", "Receipts", t.get("count"), "count")
                .kpi("avg", "Average per " + b.id(), money(dec(t.get("total")).divide(BigDecimal.valueOf(Math.max(1,
                        rows.size())), 2, RoundingMode.HALF_UP)), "money");
        rep.chart = new SalesReportKit.Chart("bar", "label", series, true);
        return earlierMoney(rep.per(b), columns.values());
    }

    private Report methods(Filter f) {
        Listing all = new Listing(db, paymentQuery(f, true, " AND y.received"));
        List<Map<String, Object>> rows = all.by("x.method", "amount");
        List<String> used = rows.stream().map(r -> str(r.get("label"))).toList();
        Map<String, Object> t = all.totals("amount");
        rows.forEach(r -> {
            if (METHODS.contains(str(r.get("label")))) {
                SalesReportKit.drill(r, "customer-payments", "paymentMode", r.get("label"));
            }
            r.put("label", methodLabel(str(r.get("label"))));
            r.put("share", pct(dec(r.get("amount")), dec(t.get("amount"))));
            r.put("avg", money(dec(r.get("amount")).divide(dec(r.get("count")), 2, RoundingMode.HALF_UP)));
        });
        rows.sort(SalesReportKit.byDesc("amount"));
        Report rep = table(rows, "label|Method|text", "count|Receipts|count", "amount|Amount|money",
                "avg|Average receipt|money", "share|Share %|percent").total("label", "Total").totals(t, "count", "amount");
        rep.kpi("amount", "Collected", t.get("amount"), "money").kpi("methods", "Methods used", rows.size(), "count");
        if (!rows.isEmpty()) {
            rep.kpi("top", "Most used", rows.getFirst().get("share"), "percent", str(rows.getFirst().get("label")));
        }
        return earlierMoney(rep, used).chart("pie", "label", bar("amount", "Amount"));
    }

    /** One row per customer {@code p} of what {@code parts} ({@code "partnerId"} and measures) hold on them. */
    private Listing perCustomer(Filter f, Sql parts, String select, String having) {
        Sql s = new Sql("SELECT z.*, p.name AS customer, p.\"creditLimit\", "
                + SalesReportFacts.personName("p.\"salespersonId\"") + " AS salesperson FROM (SELECT q.\"partnerId\", " + select
                + " FROM (").add(parts).add(") q GROUP BY 1) z JOIN \"Partner\" p ON p.id = z.\"partnerId\" WHERE " + having);
        SalesReportKit.apply(s, f, CUSTOMER_SCOPE, false);
        return new Listing(db, s);
    }

    /** What each customer owes now. With a branch, only what that branch billed, credited and received. */
    private Report balances(Filter f) {
        Filter branch = f.justPick(BRANCH);
        // old debts that wait for the end of the move from other books are owed, but use no credit yet (ADR-S108)
        Sql parts = new Sql("SELECT \"partnerId\", \"amountResidual\" AS invoices, CASE WHEN \"dueDate\" < company_today() THEN"
                + " \"amountResidual\" ELSE 0 END AS overdue, 0 AS credits, 0 AS unallocated, 0 AS deposits, CASE WHEN"
                + " i.\"oldBalance\" AND " + OpeningDocument.waitsById("i.id") + " THEN \"amountResidual\" ELSE 0 END"
                + " AS waiting FROM (")
                .add(SalesBills.open(branch, INVOICE, null, ""))
                .add(") i UNION ALL SELECT \"partnerId\", 0, 0, \"amountResidual\", 0, 0, 0 FROM (")
                .add(SalesBills.open(branch, CREDIT_NOTE, null, ""))
                .add(") c UNION ALL SELECT \"partnerId\", 0, 0, 0, \"unallocatedAmount\", 0, 0 FROM (")
                .add(paymentQuery(branch, false, " AND y.received AND NOT y.deposit AND y.\"unallocatedAmount\" > 0"))
                .add(") u UNION ALL SELECT cd.\"partnerId\", 0, 0, 0, 0, (cd.amount - cd.\"appliedAmount\" -"
                        + " cd.\"refundedAmount\") * cd.\"exchangeRate\", 0 FROM \"CustomerDeposit\" cd LEFT JOIN"
                        + " \"SalesOrder\" so"
                        + " ON so.id = cd.\"salesOrderId\" WHERE cd.\"organizationId\" = ? AND cd.status = 'open'", org())
                .in(DEPOSIT_BRANCH, f.pick(BRANCH));
        Listing all = perCustomer(f.without(BRANCH), parts, "sum(invoices) AS invoices, sum(overdue) AS overdue,"
                + " sum(credits) AS credits, sum(unallocated) AS unallocated, sum(deposits) AS deposits,"
                + " sum(waiting) AS waiting, sum(invoices - credits - unallocated - deposits) AS net",
                "(z.invoices <> 0 OR z.net <> 0)");
        Map<String, Object> t = all.totals("invoices", "overdue", "credits", "unallocated", "deposits", "waiting",
                "net");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.net DESC, x.customer, x.\"partnerId\"", f.cap());
        rows.forEach(r -> {
            BigDecimal limit = dec(r.get("creditLimit"));
            BigDecimal used = dec(r.get("net")).subtract(dec(r.remove("waiting")));
            r.put("limitUsed", limit.signum() == 0 ? null : pct(used, limit));
            SalesReportKit.drill(r, "outstanding-invoices", "partnerId", r.get("partnerId"));
        });
        Report rep = table(rows, "customer|Customer|text", "salesperson|Salesperson|text",
                "invoices|Open invoices|money", "overdue|of which overdue|money", "credits|Unapplied credit notes|money",
                "unallocated|Unallocated receipts|money", "deposits|Deposits held|money", "net|Net owed|money",
                "creditLimit|Credit limit|money", "limitUsed|Limit used %|percent").total("customer", "Total")
                .totals(t, "invoices", "overdue", "credits", "unallocated", "deposits", "net").top(rows.size(), count);
        rep.kpi("net", "Net owed by customers", t.get("net"), "money").kpi("overdue", "Overdue", t.get("overdue"), "money")
                .kpi("customers", "Customers with a balance", count, "count")
                .kpi("credits", "Credits & deposits held", money(dec(t.get("credits")).add(dec(t.get("unallocated")))
                        .add(dec(t.get("deposits")))), "money");
        rep.chart("hbar", "customer", bar("net", "Net owed"), bar("overdue", "Overdue")).chartTop(rows, "net", 15);
        if (dec(t.get("waiting")).signum() > 0) {
            rep.note("Old debts use no credit limit until the move from the old books is finished.");
        }
        return rep.note("Balances as of now from the posted documents; Accounting → Receivables is the ledger authority.");
    }

    /** How much of receipt {@code y} paid off balances taken over from other books. */
    private static final String FOR_OLD_BALANCES = "COALESCE((SELECT sum(round(oa.amount * op.\"exchangeRate\", 6)) FROM"
            + " \"PaymentAllocation\" oa JOIN \"Payment\" op ON op.id = oa.\"paymentId\" JOIN \"Document\" od ON od.id ="
            + " oa.\"documentId\" WHERE oa.\"paymentId\" = y.id AND " + OpeningDocument.is("od") + "), 0)";

    /**
     * What was invoiced and collected in the period and is open now. The rate leaves out what paid off old balances, as
     * they are not among the invoices either; there is a column for it when there is any.
     */
    private Report receivables(Filter f) {
        Filter docs = f.withoutSearch();
        Sql parts = new Sql("SELECT \"partnerId\", 1 AS invoices, \"totalAmount\" AS invoiced, 0 AS collected, 0 AS"
                + " \"collectedOld\", 0 AS outstanding, 0 AS overdue, NULL::date AS due FROM (")
                .add(SalesBills.of(docs, INVOICE, LIVE + OWN))
                .add(") i UNION ALL SELECT \"partnerId\", 0, 0, 0, 0, \"amountResidual\", CASE WHEN \"dueDate\" <"
                        + " company_today() THEN \"amountResidual\" ELSE 0 END, \"dueDate\" FROM (")
                .add(SalesBills.open(docs, INVOICE, null, ""))
                .add(") o UNION ALL SELECT \"partnerId\", 0, 0, amount, " + FOR_OLD_BALANCES + ", 0, 0, NULL FROM (")
                .add(paymentQuery(docs, true, " AND y.received")).add(") y");
        // the documents are filtered already; a customer is only searched for by name
        Filter found = new Filter(f.from(), f.to(), null, Map.of(), f.search(), null, null, null, null, null, null, null,
                f.asOf(), f.cap());
        Listing all = perCustomer(found, parts, "sum(invoices) AS invoices, sum(invoiced) AS invoiced, sum(collected) AS"
                + " collected, sum(\"collectedOld\") AS \"collectedOld\", sum(outstanding) AS outstanding, sum(overdue) AS"
                + " overdue, min(due) AS \"oldestDue\"", "1 = 1");
        Map<String, Object> t = all.totals("invoices", "invoiced", "collected", "collectedOld", "outstanding", "overdue");
        boolean old = dec(t.get("collectedOld")).signum() != 0;
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.outstanding DESC, x.invoiced DESC, x.customer, x.\"partnerId\"",
                f.cap());
        rows.forEach(r -> {
            r.put("collectionRate", pct(dec(r.get("collected")).subtract(dec(r.get("collectedOld"))),
                    dec(r.get("invoiced"))));
            if (!old) {
                r.remove("collectedOld");
            }
            SalesReportKit.drill(r, "customer-history", "partnerId", r.get("partnerId"));
        });
        List<String> spec = new ArrayList<>(List.of("customer|Customer|text", "invoices|Invoices|count",
                "invoiced|Invoiced in period|money", "collected|Collected in period|money", "collectionRate|Collected %|percent",
                "outstanding|Outstanding now|money", "overdue|Overdue now|money", "oldestDue|Oldest due date|date"));
        if (old) {
            spec.add(4, "collectedOld|of which for old balances|money");
        }
        Report rep = table(rows, spec.toArray(String[]::new)).total("customer", "Total").totals(t, "invoices", "invoiced",
                "collected", "outstanding", "overdue").total("collectionRate", pct(dec(t.get("collected"))
                .subtract(dec(t.get("collectedOld"))), dec(t.get("invoiced")))).top(rows.size(), count);
        if (old) {
            rep.totals(t, "collectedOld");
        }
        rep.kpi("invoiced", "Invoiced", t.get("invoiced"), "money").kpi("collected", "Collected", t.get("collected"),
                "money").kpi("outstanding", "Outstanding now", t.get("outstanding"), "money")
                .kpi("overdue", "Overdue now", t.get("overdue"), "money");
        return rep.chart("hbar", "customer", bar("outstanding", "Outstanding"), bar("overdue", "Overdue"))
                .chartTop(rows, "outstanding", 15);
    }

    /**
     * What receipts paid off invoices {@code b}, by the date of the receipt, less what was paid back of it: one row per
     * receipt and invoice. The days to pay count from the invoice, so for a balance taken over from other books from
     * the old invoice; where its date is not known they are not counted.
     */
    private static Sql allocationQuery(Filter f) {
        Sql s = new Sql("SELECT a.id, pm.id AS \"paymentId\", pm.\"paymentNumber\" AS payment, company_day(pm.\"paymentDate\")"
                + " AS date, b.id AS \"billId\", b.number AS invoice, COALESCE(b.\"billedOn\", b.date) AS \"invoiceDate\","
                + " b.\"dueDate\","
                + " b.\"partnerId\", b.customer, b.\"salespersonId\", round((a.amount - COALESCE(a.\"refundedAmount\", 0)) *"
                + " b.rate, 6) AS amount, CASE WHEN b.\"billedOn\" IS NOT NULL THEN GREATEST(company_day(pm.\"paymentDate\") -"
                + " b.\"billedOn\", 0) END AS \"daysToPay\","
                + " NULLIF(GREATEST(company_day(pm.\"paymentDate\") - b.\"dueDate\", 0), 0) AS \"daysLate\" FROM"
                + " \"PaymentAllocation\" a JOIN \"Payment\" pm ON pm.id = a.\"paymentId\" JOIN " + SalesBills.view(null)
                + " b ON b.id = CASE WHEN a.\"documentId\" IS NULL THEN a.\"invoiceId\" ELSE a.\"documentId\" END WHERE"
                + " a.\"organizationId\" = ? AND pm.direction = 'inbound' AND " + STANDS.formatted("pm") + " AND b.type ="
                + " 'sales_invoice' AND a.amount <> COALESCE(a.\"refundedAmount\", 0)", SalesBills.params(org()));
        SalesReportKit.apply(s, f, SalesBills.SCOPE.dated("pm.\"paymentDate\""), true);
        // planned for all its rows: Postgres expects a hundred times as many and would join the first 2000 one by one
        return s.add(" OFFSET 0");
    }

    private Report collectionPerformance(Filter f) {
        Bucket b = f.bucket();
        Listing due = new Listing(db, SalesBills.of(f, INVOICE, LIVE, SalesBills.SCOPE.dated("b.\"dueDate\"::timestamp")));
        Listing paid = new Listing(db, allocationQuery(f));
        // what was credited is not due any more; what was written off is, and was never paid
        String[] sums = {"due|COALESCE(sum(x.\"amountPaid\" + x.\"writtenOff\" + x.\"amountResidual\"), 0)",
            "settled|COALESCE(sum(x.\"amountPaid\"), 0)"};
        List<Map<String, Object>> rows = due.by(b, "x.\"dueDate\"", f, sums);
        List<Map<String, Object>> collected = paid.by(b, "x.date", f, "amount");
        Map<String, Object> t = due.totals(sums);
        t.put("collected", paid.totals("amount").get("amount"));
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).put("collected", collected.get(i).get("amount"));
        }
        Stream.concat(rows.stream(), Stream.of(t)).forEach(r -> r.put("rate", pct(dec(r.get("settled")),
                dec(r.get("due")))));
        Report rep = table(rows, "label|Period|text", "due|Falling due|money", "settled|Of which paid|money",
                "rate|Collection rate %|percent", "collected|Paid in period|money").total("label", "Total")
                .totals(t, "due", "settled", "rate", "collected");
        rep.kpi("due", "Falling due", t.get("due"), "money").kpi("paid", "Paid of that", t.get("settled"), "money")
                .kpi("rate", "Collection rate", t.get("rate"), "percent")
                .kpi("collected", "Paid in period", t.get("collected"), "money");
        return rep.per(b).chart("combo", "label", bar("due", "Falling due"), bar("collected", "Collected"), line("rate",
                "Collection rate %")).note("What was credited is no longer due. An amount written off is, and counts as not"
                        + " paid.");
    }

    private static final Scope DEPOSIT_SCOPE = new Scope("cd.\"receivedDate\"::timestamp").by(BRANCH, DEPOSIT_BRANCH)
            .by(SALESPERSON, "COALESCE(so.\"ownerId\", p.\"salespersonId\")").by(TEAM,
                    "COALESCE(so.\"teamId\", p.\"salesTeamId\")").by(CUSTOMER, "cd.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "p.\"categoryId\"").by(STATUS, "cd.status")
            .search("cd.number", "cd.reference", "p.name", "p.code", "so.number");

    /**
     * An advance taken over from other books is listed, because it is still held, but it was not received in the
     * period.
     */
    private Report deposits(Filter f) {
        Sql s = new Sql("""
                SELECT cd.id, cd.number, cd."receivedDate" AS date, p.name AS customer, so.number AS "order",
                       cd."paymentMethod" AS method, round(cd.amount * cd."exchangeRate", 6) AS amount,
                       CASE WHEN cd.source = 'opening_balance' THEN 0 ELSE round(cd.amount * cd."exchangeRate", 6) END
                            AS received, cd.source = 'opening_balance' AS old,
                       round(cd."appliedAmount" * cd."exchangeRate", 6) AS "appliedAmount",
                       round(cd."refundedAmount" * cd."exchangeRate", 6) AS "refundedAmount",
                       round((cd.amount - cd."appliedAmount" - cd."refundedAmount") * cd."exchangeRate", 6) AS balance,
                       CASE WHEN cd."currencyCode" IS NULL THEN NULL ELSE cd."currencyCode" || ' '
                            || to_char(cd.amount, 'FM999,999,999,990.00') || ' @ ' || trim_scale(cd."exchangeRate")::text END
                            AS fx, cd.status, cd."salesOrderId"
                  FROM "CustomerDeposit" cd
                  LEFT JOIN "Partner" p ON p.id = cd."partnerId"
                  LEFT JOIN "SalesOrder" so ON so.id = cd."salesOrderId"
                 WHERE cd."organizationId" = ?""", org());
        SalesReportKit.apply(s, f, DEPOSIT_SCOPE, true);
        // a void deposit was never received: it is listed only when asked for
        Listing all = new Listing(db, f.picked(STATUS) ? s : s.add(" AND cd.status <> 'void'"));
        Map<String, Object> t = all.totals("amount", "received", "appliedAmount", "refundedAmount", "balance");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.number DESC, x.id", f.cap());
        rows.forEach(r -> {
            r.put("methodLabel", Boolean.TRUE.equals(r.remove("old")) ? "Opening balance"
                    : methodLabel(str(r.get("method"))));
            r.remove("received");
            if (r.get("salesOrderId") != null) {
                route(r, "/sales/orders/" + r.get("salesOrderId"));
            }
        });
        Report rep = table(rows, "number|Deposit|text", "date|Received|date", "customer|Customer|text",
                "order|Sales order|text", "methodLabel|Method|text", "fx|Currency|text", "amount|Amount|money",
                "appliedAmount|Applied|money", "refundedAmount|Refunded|money", "balance|Balance held|money",
                "status|Status|status").total("number", "Total").totals(t, "amount", "appliedAmount", "refundedAmount",
                        "balance").latest(rows.size(), count);
        rep.kpi("count", "Deposits", count, "count").kpi("amount", "Received", t.get("received"), "money")
                .kpi("balance", "Still held", t.get("balance"), "money");
        BigDecimal old = dec(t.get("amount")).subtract(dec(t.get("received")));
        if (old.signum() != 0) {
            rep.kpi("old", "Taken over from other books", old, "money");
        }
        return rep.chart("bar", "label", bar("amount", "Deposits")).chartData(all.by(f.trend(), "x.date", f,
                "amount|COALESCE(sum(x.received), 0)"));
    }

    private Report allocations(Filter f) {
        Listing all = new Listing(db, allocationQuery(f));
        Map<String, Object> t = all.totals("amount", "days|round(avg(x.\"daysToPay\"), 1)", "late|count(x.\"daysLate\")");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.payment DESC, x.id", f.cap());
        rows.forEach(r -> route(r, "/payments/" + r.get("paymentId")));
        Report rep = table(rows, "date|Received|date", "payment|Receipt|text", "customer|Customer|text",
                "invoice|Invoice|text", "invoiceDate|Invoice date|date", "dueDate|Due|date", "amount|Allocated|money",
                "daysToPay|Days to pay|days", "daysLate|Days late|days").total("payment", "Total").totals(t, "amount")
                .latest(rows.size(), count);
        rep.kpi("count", "Allocations", count, "count").kpi("amount", "Allocated", t.get("amount"), "money")
                .kpi("days", "Avg days to pay", t.get("days"), "days").kpi("late", "Paid late", t.get("late"), "count");
        return rep.chart("bar", "label", bar("amount", "Allocated")).chartData(all.by(f.trend(), "x.date", f, "amount"));
    }

    private Report collectionsBySalesperson(Filter f) {
        String[] sums = {"collected|COALESCE(sum(x.amount), 0)", "invoices|count(DISTINCT x.\"billId\")",
            "customers|count(DISTINCT x.\"partnerId\")"};
        String[] owed = {"outstanding|COALESCE(sum(x.\"amountResidual\"), 0)",
            "overdue|COALESCE(sum(x.\"amountResidual\") FILTER (WHERE x.\"dueDate\" < company_today()), 0)"};
        Listing paid = new Listing(db, allocationQuery(f));
        Listing open = new Listing(db, SalesBills.open(f, INVOICE, null, ""));
        Map<String, Map<String, Object>> g = new LinkedHashMap<>();
        paid.by("x.\"salespersonId\"", sums).forEach(r -> g.put(str(r.get("label")), r));
        open.by("x.\"salespersonId\"", owed).forEach(r -> g.computeIfAbsent(str(r.get("label")), k -> Obj.of("label", k,
                "collected", 0, "invoices", 0, "customers", 0)).putAll(Obj.of("outstanding", r.get("outstanding"), "overdue",
                        r.get("overdue"))));
        Map<String, Object> t = paid.totals(sums);
        t.putAll(open.totals(owed));
        List<Map<String, Object>> rows = new ArrayList<>(g.values());
        rows.forEach(r -> r.put("sp", r.get("label")));
        facts.label(rows, Dim.SALESPERSON, "sp", "salesperson");
        Stream.concat(rows.stream(), Stream.of(t)).forEach(r -> {
            r.putIfAbsent("outstanding", 0);
            r.putIfAbsent("overdue", 0);
            r.put("rate", pct(dec(r.get("collected")), dec(r.get("collected")).add(dec(r.get("outstanding")))));
        });
        rows.forEach(r -> SalesReportKit.drill(r, "payment-allocations", "salespersonId", r.get("sp") == null
                ? SalesReportKit.NONE : r.get("sp")));
        rows.sort(SalesReportKit.byDesc("collected"));
        Report rep = table(rows, "salesperson|Salesperson|text", "invoices|Invoices paid|count",
                "customers|Customers|count", "collected|Collected|money", "outstanding|Outstanding now|money",
                "overdue|Overdue now|money", "rate|Collected share %|percent").total("salesperson", "Total")
                .totals(t, "invoices", "customers", "collected", "outstanding", "overdue", "rate");
        rep.kpi("collected", "Collected", t.get("collected"), "money").kpi("outstanding", "Outstanding now",
                t.get("outstanding"), "money").kpi("overdue", "Overdue now", t.get("overdue"), "money");
        return rep.chart("bar", "salesperson", bar("collected", "Collected"), bar("overdue", "Overdue")).note("Collected is"
                + " what was paid on the invoices of each salesperson, by the day of the payment. A deposit counts when it"
                + " pays an invoice, not when it is received.");
    }

    private Report commissionReport(Filter f) {
        List<String> people = f.pick(SALESPERSON);
        Map<String, Map<String, Object>> g = new LinkedHashMap<>();
        for (Map<String, Object> l : commissions.compute(f.only(SALESPERSON), f.from(), f.to())) {
            String sp = str(l.get("salespersonId"));
            if (!people.isEmpty() && !people.contains(sp)) {
                continue;
            }
            Map<String, Object> x = g.computeIfAbsent(sp, k -> Obj.of("sp", sp, "lines", 0, "revenue", 0, "margin", 0,
                    "amount", 0));
            x.put("lines", ((Number) x.get("lines")).intValue() + 1);
            for (String k : List.of("revenue", "margin", "amount")) {
                x.put(k, money(dec(x.get(k)).add(dec(l.get(k)))));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(g.values());
        facts.label(out, Dim.SALESPERSON, "sp", "salesperson");
        out.forEach(r -> r.put("effective", pct(dec(r.get("amount")), dec(r.get("revenue")))));
        out.sort(SalesReportKit.byDesc("amount"));
        Report rep = table(out, "salesperson|Salesperson|text", "lines|Commissionable lines|count",
                "revenue|Revenue|money", "margin|Margin|money", "amount|Commission|money",
                "effective|Commission / revenue %|percent").sumTotals("lines", "revenue", "margin", "amount");
        rep.total("salesperson", "Total").total("effective", pct(dec(rep.totals.get("amount")),
                dec(rep.totals.get("revenue"))));
        rep.kpi("amount", "Commission earned", rep.totals.get("amount"), "money")
                .kpi("revenue", "Commissionable revenue", rep.totals.get("revenue"), "money")
                .kpi("people", "Earners", out.size(), "count");
        rep.chart("bar", "salesperson", bar("amount", "Commission"));
        return rep.note("Computed live from the active commission rules; approved statements are under Commissions &"
                + " Targets.");
    }

    // ------------------------------------------------------------------ approvals & returns

    /** Orders and quotations that needed an approval, two organization parameters. */
    private static final String APPROVALS = """
            (SELECT o.id, 'Sales order' AS kind, o.number, company_day(COALESCE(o."confirmedAt", o."createdAt")) AS date,
                    o."partnerId", o."ownerId", o."teamId", o."branchId", o."maxDiscountPercent",
                    array_to_string(o."approvalReasons", ', ') AS reasons, o.total * {orderRate} AS total,
                    CASE WHEN o.status = 'cancelled' OR o."approvalStatus" = 'rejected' THEN 'rejected'
                         WHEN o.status = 'draft' AND o."approvalStatus" = 'pending' THEN 'pending'
                         WHEN o.status = 'draft' AND o."approvalStatus" <> 'approved' THEN 'draft'
                         ELSE 'approved' END AS approval,
                    '/sales/orders/' || o.id AS _route
               FROM "SalesOrder" o
              WHERE o."organizationId" = ? AND o."deletedAt" IS NULL AND cardinality(o."approvalReasons") > 0
             UNION ALL
             SELECT q.id, 'Quotation', q.number, q."issueDate", q."partnerId", q."ownerId", q."teamId", q."branchId",
                    q."maxDiscountPercent", array_to_string(q."approvalReasons", ', '), q.total * {quoteRate},
                    CASE q.status WHEN 'pending_approval' THEN 'pending' WHEN 'rejected' THEN 'rejected'
                         WHEN 'cancelled' THEN 'rejected' WHEN 'draft' THEN 'draft' ELSE 'approved' END,
                    '/crm/quotations/' || q.id
               FROM "SalesQuotation" q
              WHERE q."organizationId" = ? AND q."deletedAt" IS NULL AND cardinality(q."approvalReasons") > 0)"""
            .replace("{orderRate}", SalesReportFacts.offerRate("o",
                    "company_day(COALESCE(o.\"confirmedAt\", o.\"createdAt\"))"))
            .replace("{quoteRate}", SalesReportFacts.offerRate("q", "q.\"issueDate\""));

    /** Products on an order or quotation {@code y}. */
    private static final String OFFER_LINES = "(SELECT \"orderId\" AS doc, \"productId\" FROM \"SalesOrderLine\" UNION ALL"
            + " SELECT \"quotationId\", \"productId\" FROM \"SalesQuotationLine\")";

    private static final Scope APPROVAL_SCOPE = new Scope("y.date::timestamp").by(BRANCH, "y.\"branchId\"")
            .by(SALESPERSON, "y.\"ownerId\"").by(TEAM, "y.\"teamId\"").by(CUSTOMER, "y.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .by(PRODUCT, "EXISTS (SELECT 1 FROM " + OFFER_LINES + " l WHERE l.doc = y.id AND {l.\"productId\"})")
            .by(CATEGORY, "EXISTS (SELECT 1 FROM " + OFFER_LINES + " l JOIN \"Product\" pr ON pr.id = l.\"productId\" WHERE"
                    + " l.doc = y.id AND {pr.\"categoryId\"})")
            .by(STATUS, "y.approval").search("y.number", "p.name", "p.code",
                    SalesReportFacts.personName("y.\"ownerId\""));

    private Report approvals(Filter f) {
        Sql s = new Sql("SELECT y.*, p.name AS customer, " + SalesReportFacts.personName("y.\"ownerId\"") + " AS salesperson"
                + " FROM " + APPROVALS + " y LEFT JOIN \"Partner\" p ON p.id = y.\"partnerId\" WHERE 1 = 1", org(), org());
        SalesReportKit.apply(s, f, APPROVAL_SCOPE, true);
        Listing all = new Listing(db, s);
        Map<String, Object> t = all.totals("total", "maxDiscount|max(x.\"maxDiscountPercent\")",
                "pending|count(*) FILTER (WHERE x.approval = 'pending')",
                "approved|count(*) FILTER (WHERE x.approval = 'approved')");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.number DESC, x.id", f.cap());
        List<Map<String, Object>> byResult = all.by("x.approval");
        Report rep = table(rows, "kind|Document|status", "number|Number|text", "date|Date|date",
                "customer|Customer|text", "salesperson|Salesperson|text", "maxDiscountPercent|Max discount %|percent",
                "reasons|Approval reasons|text", "approval|Approval|status", "total|Value|money").total("number", "Total")
                .totals(t, "total").latest(rows.size(), count);
        rep.kpi("count", "Needed approval", count, "count").kpi("pending", "Awaiting approval", t.get("pending"), "count")
                .kpi("approved", "Approved", t.get("approved"), "count")
                .kpi("maxDisc", "Highest discount", t.get("maxDiscount"), "percent");
        return rep.chart("pie", "label", bar("count", "Documents")).chartData(byResult);
    }

    /** Customer returns and till refunds, two organization parameters. */
    private static final String RETURNS = """
            (SELECT r.id, 'return' AS source, r.id AS "documentId", r.number, r."createdAt" AS at,
                    company_day(r."createdAt") AS date, r."partnerId", COALESCE(o."branchId", cn."branchId") AS "branchId",
                    COALESCE(o."ownerId", cn."salespersonId", p."salespersonId") AS "salespersonId",
                    COALESCE(o."teamId", p."salesTeamId") AS "teamId", o.number AS "order",
                    replace(r.reason, '_', ' ') AS reason, r.status, replace(r.outcome, '_', ' ') AS outcome,
                    cn."documentNumber" AS "creditNote", COALESCE(round(cn."totalAmount" * {docRate}, 6), 0) AS value,
                    concat_ws(' ', r.number, o.number, cn."documentNumber") AS text
               FROM "SalesReturn" r
               JOIN "Partner" p ON p.id = r."partnerId"
               LEFT JOIN "SalesOrder" o ON o.id = r."orderId"
               LEFT JOIN "Document" cn ON cn.id = r."creditNoteId" AND cn.status IN ('posted', 'paid')
              WHERE r."organizationId" = ?
             UNION ALL
             SELECT r.id, 'pos', v.id, v."invoiceNumber", r."createdAt", company_day(r."createdAt"), v."partnerId",
                    {posBranch}, {posSeller}, p."salesTeamId", NULL, r.reason, 'closed', 'refund', NULL,
                    round(r.amount * {refundRate}, 6), concat_ws(' ', v."invoiceNumber", v.reference)
               FROM "PosRefund" r JOIN "Invoice" v ON v.id = r."invoiceId"
               LEFT JOIN "Partner" p ON p.id = v."partnerId"
              WHERE r."organizationId" = ?
             UNION ALL
             SELECT n.id, 'pos', NULL, n.number, n."createdAt", company_day(n."createdAt"), n."partnerId", cs."branchId",
                    p."salespersonId", p."salesTeamId", NULL, n.reason, 'closed',
                    CASE n."refundTo" WHEN 'cash' THEN 'refund' ELSE n."refundTo" END, NULL, n.amount, n.number
               FROM "PosNoReceiptReturn" n LEFT JOIN "CashSession" cs ON cs.id = n."cashSessionId"
               LEFT JOIN "Partner" p ON p.id = n."partnerId"
              WHERE n."organizationId" = ?)""".replace("{docRate}", SalesReportFacts.docRate("cn"))
            .replace("{refundRate}", SalesReportFacts.refundRate("r", "v"))
            .replace("{posBranch}", SalesReportFacts.POS_BRANCH).replace("{posSeller}", SalesReportFacts.POS_SELLER);

    /** What came back: one row per line, in the product's base unit. */
    private static final String RETURN_LINES = """
            (SELECT l."returnId" AS ret, COALESCE(l."productId", 'charge:other') AS item, pr."categoryId",
                    COALESCE(NULLIF(pr.code, '') || ' · ', '') || COALESCE(pr.name, l.description) AS product,
                    l.quantity * COALESCE(ol."uomFactor", 1) AS qty,
                    COALESCE(l."receivedQty", 0) * COALESCE(ol."uomFactor", 1) AS received,
                    COALESCE(l."creditQty", 0) * COALESCE(ol."uomFactor", 1) AS credited
               FROM "SalesReturnLine" l LEFT JOIN "Product" pr ON pr.id = l."productId"
               LEFT JOIN "SalesOrderLine" ol ON ol.id = l."orderLineId"
             UNION ALL
             SELECT r.id, COALESCE(i."productId", i."menuItemId", 'charge:' || COALESCE(i."lineKind", 'other')),
                    COALESCE(pr."categoryId", mi."categoryId"),
                    COALESCE(NULLIF(pr.code, '') || ' · ', '') || COALESCE(pr.name, mi.name, i.description),
                    rq.qty, CASE WHEN r."stockDisposition" = 'restock' THEN rq.qty ELSE 0 END, rq.qty
               FROM "PosRefund" r CROSS JOIN LATERAL jsonb_array_elements(r.items::jsonb) e
               JOIN "InvoiceItem" i ON i."invoiceId" = r."invoiceId" AND i.id = e ->> 'lineId'
              CROSS JOIN LATERAL (SELECT COALESCE((e ->> 'quantity')::numeric, 0) * COALESCE(i."uomFactor", 1) AS qty) rq
               LEFT JOIN "Product" pr ON pr.id = i."productId" LEFT JOIN "MenuItem" mi ON mi.id = i."menuItemId"
             UNION ALL
             SELECT n.id, COALESCE(n."productId", 'charge:other'), pr."categoryId",
                    COALESCE(NULLIF(pr.code, '') || ' · ', '') || COALESCE(pr.name, n.description), n."baseQty",
                    CASE WHEN n.restocked THEN n."baseQty" ELSE 0 END, n."baseQty"
               FROM {noReceipt} n LEFT JOIN "Product" pr ON pr.id = n."productId")""".replace("{noReceipt}",
            SalesReportFacts.NO_RECEIPT);

    private static final Scope RETURN_SCOPE = new Scope("y.at").by(BRANCH, "y.\"branchId\"")
            .by(SALESPERSON, "y.\"salespersonId\"").by(TEAM, "y.\"teamId\"").by(CUSTOMER, "y.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .by(PRODUCT, "EXISTS (SELECT 1 FROM " + RETURN_LINES + " l WHERE l.ret = y.id AND {l.item})")
            .by(CATEGORY, "EXISTS (SELECT 1 FROM " + RETURN_LINES + " l WHERE l.ret = y.id AND {l.\"categoryId\"})")
            .by(STATUS, "y.status").search("y.text", "y.reason", "p.name", "p.code");

    private static Sql returnQuery(Filter f) {
        Sql s = new Sql("SELECT y.*, p.name AS customer, rl.qty, rl.received, rl.product FROM " + RETURNS + " y"
                + " LEFT JOIN \"Partner\" p ON p.id = y.\"partnerId\" LEFT JOIN LATERAL (SELECT sum(l.qty) AS qty,"
                + " sum(l.received) AS received, min(l.product) || CASE WHEN count(*) > 1 THEN ' +' || count(*) - 1 ELSE ''"
                + " END AS product FROM " + RETURN_LINES + " l WHERE l.ret = y.id) rl ON true WHERE 1 = 1", org(), org(),
                org());
        SalesReportKit.apply(s, f, RETURN_SCOPE, true);
        return s;
    }

    private Report returnRegister(Filter f) {
        Listing all = new Listing(db, returnQuery(f));
        Map<String, Object> t = all.totals("qty", "received", "value",
                "open|count(*) FILTER (WHERE x.status NOT IN ('closed', 'rejected', 'cancelled'))");
        long count = dec(t.get("count")).longValue();
        List<Map<String, Object>> rows = all.rows("x.at DESC, x.id", f.cap());
        rows.forEach(r -> route(r, r.get("documentId") == null ? null : ("pos".equals(r.get("source")) ? "/pos/receipts/"
                : "/sales/returns/") + r.get("documentId")));
        Report rep = table(rows, "number|Return|text", "date|Date|date", "customer|Customer|text",
                "order|Sales order|text", "product|Product|text", "reason|Reason|status", "qty|Qty|qty",
                "received|Received|qty", "status|Status|status", "outcome|Outcome|status",
                "creditNote|Credit note|text", "value|Credited|money").total("number", "Total").totals(t, "qty", "received",
                        "value").latest(rows.size(), count);
        rep.kpi("count", "Returns", count, "count").kpi("value", "Credited", t.get("value"), "money")
                .kpi("open", "Still open", t.get("open"), "count");
        return whole(f, rep.chart("pie", "label", bar("count", "Returns")).chartData(all.by("x.reason")));
    }

    private Report returnsByProduct(Filter f) {
        // a product or category picks the lines, not every product of the returns that hold it
        Filter others = f.without(PRODUCT).without(CATEGORY);
        Sql s = new Sql("SELECT l.*, y.id, y.date FROM (").add(returnQuery(others)).add(") y JOIN " + RETURN_LINES
                + " l ON l.ret = y.id WHERE 1 = 1").in("l.item", f.pick(PRODUCT)).in("l.\"categoryId\"", f.pick(CATEGORY));
        Listing all = new Listing(db, s);
        String[] sums = {"returns|count(DISTINCT x.id)", "qty", "received", "credited"};
        List<Map<String, Object>> rows = all.by("x.item", Stream.concat(Stream.of("product|min(x.product)"),
                Stream.of(sums)).toArray(String[]::new));
        Map<String, Object> t = all.totals(sums);
        rows.sort(SalesReportKit.byDesc("qty"));
        rows.forEach(r -> SalesReportKit.drill(r, "return-register", "productId", r.get("label")));
        Report rep = table(SalesReportKit.top(rows, f.cap()), "product|Product|text", "returns|Returns|count",
                "qty|Qty returned|qty", "received|Received back|qty", "credited|Credited qty|qty").total("product", "Total")
                .totals(t, "returns", "qty", "received", "credited").top(Math.min(rows.size(), f.cap()), rows.size());
        rep.kpi("products", "Products returned", rows.size(), "count").kpi("qty", "Qty returned", t.get("qty"), "qty");
        return rep.chart("hbar", "product", bar("qty", "Qty returned")).chartTop(rows, "qty", 15);
    }

    private Report returnGroup(Filter f, String key, String title) {
        Listing all = new Listing(db, returnQuery(f));
        boolean customers = "Customer".equals(title);
        List<Map<String, Object>> rows = all.by(key, "qty", "value", "customer|min(x.customer)");
        Map<String, Object> t = all.totals("qty", "value");
        rows.forEach(r -> {
            r.put("share", pct(dec(r.get("count")), dec(t.get("count"))));
            if (customers) {
                SalesReportKit.drill(r, "return-register", "partnerId", r.get("label") == null ? SalesReportKit.NONE
                        : r.get("label"));
                r.put("label", r.get("customer") == null ? "(none)" : r.get("customer"));
            }
        });
        Report rep = table(SalesReportKit.top(rows, f.cap()), "label|" + title + "|" + (customers ? "text" : "status"),
                "count|Returns|count", "qty|Qty|qty", "value|Credited|money", "share|Share %|percent")
                .total("label", "Total").totals(t, "count", "qty", "value").top(Math.min(rows.size(), f.cap()), rows.size());
        rep.kpi("count", "Returns", t.get("count"), "count").kpi("value", "Credited", t.get("value"), "money");
        if (!rows.isEmpty()) {
            rep.kpi("top", "Most frequent", rows.getFirst().get("share"), "percent", str(rows.getFirst().get("label")));
        }
        return rep.chart(customers ? "hbar" : "pie", "label", bar("count", "Returns")).chartTop(rows, "count", 15);
    }

    /** The returns logged, and what was credited of the sales, as in Net Sales: a write-off is not a return. */
    private Report returnValue(Filter f) {
        Bucket b = f.bucket();
        Listing returns = new Listing(db, returnQuery(f));
        List<Map<String, Object>> rows = returns.by(b, "x.date", f);
        SalesReportFacts.Split read = facts.split(f, Dim.valueOf(b.name()));
        List<Map<String, Object>> sold = SalesReportFacts.fill(read.rows(), b, f.from(), f.to());
        Map<String, Object> t = returns.totals();
        for (int i = 0; i <= rows.size(); i++) {
            Map<String, Object> r = i < rows.size() ? rows.get(i) : t;
            Map<String, Object> s = i < rows.size() ? sold.get(i) : read.total();
            r.put("returns", r.get("count"));
            r.put("credited", s.get("returns"));
            r.put("invoiced", money(dec(s.get("revenue")).add(dec(s.get("returns")))));
            r.put("rate", pct(dec(r.get("credited")), dec(r.get("invoiced"))));
        }
        Report rep = table(rows, "label|Period|text", "returns|Returns logged|count", "credited|Credit notes (net)|money",
                "invoiced|Invoiced (net)|money", "rate|Returns % of sales|percent").total("label", "Total")
                .totals(t, "returns", "credited", "invoiced", "rate");
        rep.kpi("credited", "Credited", t.get("credited"), "money").kpi("rate", "Returns % of sales", t.get("rate"),
                "percent").kpi("returns", "Returns logged", t.get("returns"), "count");
        return whole(f, rep.per(b).chart("combo", "label", bar("credited", "Credited"), line("rate", "% of sales")));
    }
}
