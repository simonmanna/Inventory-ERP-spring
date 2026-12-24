package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.org;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Product revenue lines of posted customer documents (ADR-S011 S9), what commissions, rebates and the advisor are worked
 * out on. Invoices count positive, credit notes negative (returns claw back); lines without a product (menu items, service
 * charge, deposits, fees, rebate settlements) are left out, although the reports count those that are revenue. Each line is
 * attributed to a salesperson — the invoice's, else the owner of its sales order (or of the invoice or order a credit note
 * reverses), else the customer's — and to the order's team. Amounts are in the functional currency at the rate the
 * document's journal entry carries, net of tax and line discount.
 */
@Component
public class SalesRevenueQuery {

    private static final String RATE = SalesReportFacts.docRate("d");

    private static final String COLUMNS = """
            SELECT d.id AS "documentId", d."documentNumber" AS number, d."documentType"::text AS type,
                   company_day(d."issueDate") AS date, d."partnerId", p."categoryId" AS "partnerCategoryId",
                   COALESCE(d."branchId", rd."branchId", so."branchId", rso."branchId") AS "branchId",
                   COALESCE(d."salespersonId", so."ownerId", rd."salespersonId", rso."ownerId", p."salespersonId")
                        AS "salespersonId",
                   COALESCE(so."teamId", rso."teamId") AS "teamId",
                   COALESCE(so."teamId", rso."teamId", p."salesTeamId") AS "customerTeamId", l."productId",
                   pr."categoryId" AS "productCategoryId", 'product' AS "itemType", {channel} AS channel,
                   COALESCE(d."paymentMode", rd."paymentMode")::text AS "paymentMode", l.description,
            """.replace("{channel}", SalesReportFacts.channelSql("d", "rd"));

    private static final String JOINS = """
              FROM "DocumentLine" l JOIN "Document" d ON d.id = l."documentId"
              LEFT JOIN "Partner" p ON p.id = d."partnerId"
              LEFT JOIN "Product" pr ON pr.id = l."productId"
              LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
              LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
              LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
            """;

    /** The columns of {@link #COLUMNS} from the fact, and no others: a year of lines is held in memory at once. */
    private static final String INVOICED = """
            SELECT f."documentId", f.number, f.type::text AS type, f.date, f."partnerId",
                   f."customerCategoryId" AS "partnerCategoryId", f."branchId", f."salespersonId", f."teamId",
                   f."teamId" AS "customerTeamId", f."productId", f."categoryId" AS "productCategoryId", f."itemType",
                   f.channel, f."paymentMode", f."itemName" AS description, f.quantity, f.revenue, f.cost,
                   'invoiced' AS basis, f.date AS "earnedOn"
            """;

    /** Always the same order: what a line earns under a rule with tiers depends on the lines before it. */
    private static final String BY_LINE = ", l.\"lineNumber\", l.id";

    /** Cost of a line at the cost price of today, in base units; the quantity itself is in the unit sold. */
    private static final String COST = "l.quantity * COALESCE(l.\"uomFactor\", 1) * COALESCE(pr.\"costPrice\", 0)";

    private static final String SCOPE = " d.\"organizationId\" = ? AND d.\"documentType\" IN ('sales_invoice',"
            + " 'credit_note') AND d.status IN ('posted', 'paid') AND l.\"productId\" IS NOT NULL";

    private final SalesDb db;
    private final SalesReportFacts facts;

    public SalesRevenueQuery(SalesDb db, SalesReportFacts facts) {
        this.db = db;
        this.facts = facts;
    }

    /**
     * Product lines of documents issued in {@code [from, to]} (basis {@code invoiced}), read from the report center's fact so
     * that commissions and reports share one revenue: net of tax and discount, at actual cost where the ledger knows it. A
     * return without a receipt names no sale, so it takes nobody's commission back.
     */
    List<Map<String, Object>> invoiced(LocalDate from, LocalDate to) {
        db.forReports();
        SalesReportKit.Sql s = facts.base(SalesReportKit.Filter.of(from, to), INVOICED).add(" AND f.\"productId\" IS NOT NULL"
                + " AND f.\"saleId\" IS NOT NULL ORDER BY f.date, f.number, f.\"documentId\", f.\"itemId\", f.quantity DESC,"
                + " f.revenue DESC");
        return db.rows(s.toString(), s.params);
    }

    /**
     * Basis {@code paid}: invoice lines pro rata to the payment allocations made in {@code [from, to]}, plus credit
     * notes issued in the period (clawback), plus zero-total invoices posted in the period (paid by their down payments).
     * {@code earnedOn} is that day of the allocation, credit note or posting.
     */
    List<Map<String, Object>> paid(LocalDate from, LocalDate to) {
        db.forReports();
        String share = "(a.amount - COALESCE(a.\"refundedAmount\", 0)) / NULLIF(d.\"totalAmount\", 0)";
        List<Map<String, Object>> out = new java.util.ArrayList<>(db.rows(COLUMNS + "l.quantity * " + share
                + " AS quantity, l.subtotal * " + RATE + " * " + share + " AS revenue, " + COST + " * " + share
                + " AS cost, 'paid' AS basis, company_day(a.\"createdAt\") AS \"earnedOn\", a.\"paymentId\"" + JOINS + " JOIN \"PaymentAllocation\" a ON COALESCE(a.\"documentId\","
                + " a.\"invoiceId\") = d.id WHERE" + SCOPE + " AND d.\"documentType\" = 'sales_invoice' AND"
                + " company_between(a.\"createdAt\", ?, ?) ORDER BY a.\"createdAt\", a.id" + BY_LINE, org(), from, to.plusDays(1)));
        out.addAll(db.rows(COLUMNS + "-l.quantity AS quantity, -l.subtotal * " + RATE + " AS revenue, -" + COST
                + " AS cost, 'paid' AS basis, company_day(d.\"issueDate\") AS \"earnedOn\"" + JOINS + " WHERE" + SCOPE
                + " AND d.\"documentType\" = 'credit_note' AND company_between(d.\"issueDate\", ?, ?) ORDER BY d.\"issueDate\","
                + " d.id" + BY_LINE, org(), from, to.plusDays(1)));
        // ADR-S094 C1b: an invoice its taxed down payments cover in full totals zero and gets no allocation; it is paid
        // in full when posted.
        out.addAll(db.rows(COLUMNS + "l.quantity AS quantity, l.subtotal * " + RATE + " AS revenue, " + COST
                + " AS cost, 'paid' AS basis, company_day(d.\"postedAt\") AS \"earnedOn\"" + JOINS + " WHERE" + SCOPE
                + " AND d.\"documentType\" = 'sales_invoice' AND d.\"totalAmount\" = 0 AND"
                + " company_between(d.\"postedAt\", ?, ?) ORDER BY d.\"postedAt\", d.id" + BY_LINE, org(), from,
                to.plusDays(1)));
        return out;
    }
}
