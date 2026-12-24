package com.inventoryerp.reporting.application;

import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.shared.persistence.OpeningDocument;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Open receivable and payable items at a date. Receivables: posted sales invoices and debit notes, credit notes as
 * negative items, and POS invoices. Payables: posted vendor bills, receipt-voucher payables (the same measure as
 * the AP aging, P1-7) and the unpaid part of suppliers' credit expenses (accounting Wave D1: their accrual credits the
 * payable control account, ADR-S051). At today or later the stored residual is used; before today everything that
 * changed it after the date is undone ({@link OpenAmountChanges}: payments, credit notes, refunds, write-offs, voids
 * and reversals), so the list of a past day adds up to the ledger of that day also when a document was paid, corrected
 * or cancelled later; for an expense it is the amount less the payments posted up to the date. Receipt-voucher payables
 * are always current.
 *
 * <p>Finance audit A5 (P2-5): the base residual of a foreign-currency document uses its carrying rate, the rate its own
 * journal entry was posted at, when the document stores no stated rate (the default 1 of documents created through the
 * API, FX-1), as payments settle it ({@code invoicing.DocumentFxRates}); an item's currency is its code (it was always
 * null: {@code currencyId} holds the code, not a {@code Currency} id), null for the base currency; and a payment counts
 * as unapplied on a side only when its entry posted the partner's leg to that side's control accounts (a customer's
 * credit-note refund is no unapplied supplier payment).
 *
 * <p>A balance from other books (ADR-S108) has the date of the old invoice, where it is known, and without a due date
 * it has none: it is open, but never overdue.
 */
@Component("reportingOpenItems")
public class OpenItems {

    /**
     * One open item; {@code residual} is positive for amounts owed (a credit note is negative), in the document's
     * currency; {@code baseResidual} is the same at the document's rate, in base currency (what the control account
     * carries), so totals across currencies add up (review 2026-11-15, R-9). {@code oldNumber} is the number of the old
     * invoice behind a balance from other books, else null. {@code billedOn} is the day the document was written, from
     * which its age counts; {@code issueDate} is shown. They differ for a balance from other books whose invoice date
     * is not known: it shows the day it was entered here and has no age.
     */
    public record Item(String id, String kind, String number, String partnerId, String partnerName,
            LocalDate issueDate, LocalDate dueDate, BigDecimal total, BigDecimal residual, String currency,
            String branchId, String route, BigDecimal baseResidual, String oldNumber, LocalDate billedOn) {}

    private final JdbcClient jdbc;

    public OpenItems(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Finance audit A5: a document's currency code, null for the organisation's base currency. {@code currencyId} holds
     * the code ({@code USD}); a {@code Currency} id is read through the join for older rows.
     */
    static String currencyOf(String alias) {
        return com.inventoryerp.accounting.application.ApOpenItemsSql.currencyOf(alias);
    }

    /**
     * Finance audit A5: the rate a document's base residual is measured at, its carrying rate as
     * {@code invoicing.DocumentFxRates} reads it. A base-currency document: 1. A foreign-currency document with a stated
     * rate (anything but 1): that rate, the one it posted at. A foreign-currency document storing the default 1
     * ("not stated", FX-1) posted at the rate table's rate, so the rate of its own journal entry: the entry's rate
     * snapshot (its own pair first), else Σ base ÷ Σ transaction amount of its lines.
     */
    static String carryingRate(String alias) {
        return com.inventoryerp.accounting.application.ApOpenItemsSql.carryingRate(alias);
    }

    /** Open items of one side ({@code AR} or {@code AP}) at the context's as-of date, with partner / branch filters. */
    public List<Item> at(ReportContext ctx, String side, LocalDate asOf) {
        boolean current = !asOf.isBefore(ctx.today());
        Timestamp end = SqlRows.ts(ctx.endExclusive(asOf));
        List<Item> out = new ArrayList<>();
        String types = "AR".equals(side) ? "('sales_invoice', 'debit_note', 'credit_note')" : "('vendor_bill')";
        String residual = current ? "d.\"amountResidual\"" : "(CASE WHEN d.status::text = 'cancelled' THEN"
                + " d.\"totalAmount\" - d.\"withholdingAmount\" ELSE d.\"amountResidual\" END"
                + " + coalesce(ch.amount, 0))";
        for (Map<String, Object> r : SqlRows.list(spec(ctx, end, "SELECT d.id, d.\"documentType\"::text AS kind,"
                + " d.\"documentNumber\" AS number, d.\"partnerId\", pt.name AS \"partnerName\", d.\"issueDate\","
                + " d.\"dueDate\", d.\"totalAmount\" AS total, " + residual + " AS residual,"
                + " " + currencyOf("d") + " AS currency, " + carryingRate("d") + " AS rate, "
                + OpeningDocument.is("d") + " AS old, " + OpeningDocument.oldNumber("d") + " AS \"oldNumber\", "
                + OpeningDocument.oldDate("d") + " AS \"oldDate\","
                + " d.\"branchId\" FROM \"Document\" d JOIN \"Organization\" org ON org.id = d.\"organizationId\""
                + " LEFT JOIN \"Partner\" pt ON pt.id = d.\"partnerId\" LEFT JOIN"
                + " \"Currency\" c ON (c.id = d.\"currencyId\" OR c.code = d.\"currencyId\")"
                + (current ? "" : " LEFT JOIN (" + OpenAmountChanges.OF_DOCUMENTS + ") ch ON ch.id = d.id")
                + " WHERE d.\"organizationId\" = :org AND d.\"documentType\"::text IN " + types + " AND "
                + (current ? "d.status::text IN ('posted', 'paid')" : OpenAmountChanges.DOCUMENT_IN_FORCE)
                + " AND d.\"issueDate\" < :end" + filters(ctx, "d")))) {
            BigDecimal res = SqlRows.dec(r, "residual");
            if (res.abs().compareTo(new BigDecimal("0.005")) < 0) {
                continue;
            }
            String kind = (String) r.get("kind");
            boolean credit = "credit_note".equals(kind);
            out.add(item(ctx, r, kind, credit ? res.abs().negate() : res, route(kind, (String) r.get("id"))));
        }
        if ("AR".equals(side)) {
            for (Map<String, Object> r : SqlRows.list(spec(ctx, end, "SELECT i.id, 'pos_invoice' AS kind,"
                    + " i.\"invoiceNumber\" AS number, i.\"partnerId\", pt.name AS \"partnerName\", i.\"issueDate\","
                    + " i.\"dueDate\", i.\"totalAmount\" AS total, i.\"amountResidual\""
                    + (current ? "" : " + coalesce(ch.amount, 0)") + " AS residual, " + currencyOf("i")
                    + " AS currency, " + carryingRate("i") + " AS rate, i.\"branchId\""
                    + " FROM \"Invoice\" i JOIN \"Organization\" org ON org.id = i.\"organizationId\""
                    + " LEFT JOIN \"Partner\" pt ON pt.id = i.\"partnerId\" LEFT JOIN \"Currency\" c ON"
                    + " (c.id = i.\"currencyId\" OR c.code = i.\"currencyId\")"
                    + (current ? "" : " LEFT JOIN (" + OpenAmountChanges.OF_TILL_INVOICES + ") ch ON ch.id = i.id")
                    + " WHERE i.\"organizationId\" = :org AND i.status::text IN ('posted', 'paid'"
                    + (current ? "" : ", 'refunded'") + ") AND i.\"issueDate\" < :end" + filters(ctx, "i")))) {
                BigDecimal res = SqlRows.dec(r, "residual");
                if (res.abs().compareTo(new BigDecimal("0.005")) >= 0) {
                    out.add(item(ctx, r, "pos_invoice", res, null));
                }
            }
        } else {
            if (ctx.request().branchIds().isEmpty()) {
                List<Object> q = new ArrayList<>(List.of(ctx.organizationId(), ctx.organizationId()));
                for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT * FROM (" + RECEIPT_VOUCHER_PAYABLES + ") rv"
                        + (ctx.request().partnerIds().isEmpty() ? "" : " WHERE rv.\"partnerId\" = ANY(?::text[])"))
                        .params(ctx.request().partnerIds().isEmpty() ? q : append(q, ctx.request().partnerIds()
                                .toArray(String[]::new))))) {
                    r.put("id", "PO:" + r.get("po"));
                    r.put("number", r.get("orderNumber"));
                    r.put("total", r.get("amountResidual"));
                    r.put("residual", r.get("amountResidual"));
                    out.add(item(ctx, r, "receipt_voucher", SqlRows.dec(r, "amountResidual"),
                            "/procurement/purchase-orders/" + r.get("po")));
                }
            }
            out.addAll(expensePayables(ctx, current, end));
        }
        out.sort((a, b) -> {
            int c = String.valueOf(a.partnerName()).compareToIgnoreCase(String.valueOf(b.partnerName()));
            c = c != 0 ? c : String.valueOf(a.dueDate()).compareTo(String.valueOf(b.dueDate()));
            return c != 0 ? c : String.valueOf(a.number()).compareTo(String.valueOf(b.number()));
        });
        return out;
    }

    /**
     * Accounting Wave D1: what was paid of expense {@code e} before a date — its posted payments and settlements by the
     * date of their journal entry (a payment without one by when it was recorded). One date parameter.
     */
    static final String EXPENSE_PAID_AT = "coalesce((SELECT sum(ep.amount) FROM \"ExpensePayment\" ep LEFT JOIN"
            + " \"JournalEntry\" pe ON pe.id = ep.\"journalEntryId\" WHERE ep.\"expenseId\" = e.id AND ep.status ="
            + " 'posted' AND coalesce(pe.\"postingDate\", ep.\"createdAt\") < ?), 0)";

    /**
     * Accounting Wave D1: the unpaid part of suppliers' credit expenses at the date
     * ({@link com.inventoryerp.accounting.application.ApOpenItemsSql#openExpensePayables}): accrued by an entry dated up
     * to the date, less what was paid up to it. {@code baseResidual} is the open amount itself: an expense's amount is
     * kept in base currency at its own rate, which is what the payable carries.
     */
    private List<Item> expensePayables(ReportContext ctx, boolean current, Timestamp end) {
        List<Object> p = new ArrayList<>();
        if (!current) {
            p.add(end);
        }
        p.add(ctx.organizationId());
        p.add(end);
        String filters = "";
        if (!ctx.request().partnerIds().isEmpty()) {
            filters += " AND xp.\"partnerId\" = ANY(?::text[])";
            p.add(ctx.request().partnerIds().toArray(String[]::new));
        }
        if (!ctx.request().branchIds().isEmpty()) {
            filters += " AND xp.\"branchId\" = ANY(?::text[])";
            p.add(ctx.request().branchIds().toArray(String[]::new));
        }
        List<Item> out = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT * FROM ("
                + com.inventoryerp.accounting.application.ApOpenItemsSql.openExpensePayables(current
                        ? "e.\"amountPaid\"" : EXPENSE_PAID_AT, " AND je.\"postingDate\" < ?") + ") xp WHERE true"
                + filters).params(p))) {
            Item i = item(ctx, r, "expense", SqlRows.dec(r, "residual"), "/expenses");
            out.add(new Item(i.id(), i.kind(), i.number(), i.partnerId(), i.partnerName(), i.issueDate(), i.dueDate(),
                    i.total(), i.residual(), i.currency(), i.branchId(), i.route(), SqlRows.dec(r, "base"), null,
                    i.billedOn()));
        }
        return out;
    }

    private static List<Object> append(List<Object> l, Object o) {
        List<Object> out = new ArrayList<>(l);
        out.add(o);
        return out;
    }

    /** The partner and branch filters of the report on table {@code alias}, for {@link #spec}. */
    private static String filters(ReportContext ctx, String alias) {
        return (ctx.request().partnerIds().isEmpty() ? "" : " AND " + alias
                + ".\"partnerId\" = ANY(CAST(:partners AS text[]))") + (ctx.request().branchIds().isEmpty() ? ""
                        : " AND " + alias + ".\"branchId\" = ANY(CAST(:branches AS text[]))");
    }

    /** {@code sql} with its {@code :org}, {@code :end} (the first moment after the day) and the filters' values. */
    private JdbcClient.StatementSpec spec(ReportContext ctx, Timestamp end, String sql) {
        return jdbc.sql(sql).param("org", ctx.organizationId()).param("end", end)
                .param("partners", ctx.request().partnerIds().toArray(String[]::new))
                .param("branches", ctx.request().branchIds().toArray(String[]::new));
    }

    private static Item item(ReportContext ctx, Map<String, Object> r, String kind, BigDecimal residual,
            String route) {
        String issue = Tables.day(r.get("issueDate"), ctx.zone());
        String due = Tables.day(r.get("dueDate"), ctx.zone());
        String billed = issue;
        if (Boolean.TRUE.equals(r.get("old"))) {
            billed = Tables.day(r.get("oldDate"), ctx.zone());
            issue = billed == null ? issue : billed;
        } else if (due == null) {
            due = issue;
        }
        return new Item((String) r.get("id"), kind, (String) r.get("number"), (String) r.get("partnerId"),
                r.get("partnerName") == null ? "(no partner)" : (String) r.get("partnerName"), issue == null ? null
                        : LocalDate.parse(issue), due == null ? null : LocalDate.parse(due), SqlRows.dec(r, "total"),
                residual, (String) r.get("currency"), (String) r.get("branchId"), route, r.get("rate") == null
                ? residual
                        : residual.multiply(SqlRows.dec(r, "rate")).setScale(2, java.math.RoundingMode.HALF_UP),
                (String) r.get("oldNumber"), billed == null ? null : LocalDate.parse(billed));
    }

    static String route(String kind, String id) {
        return switch (kind) {
            case "sales_invoice", "debit_note" -> "/invoices/" + id;
            case "credit_note" -> "/credit-notes/" + id;
            case "vendor_bill" -> "/vendor-bills/" + id;
            default -> null;
        };
    }

    /**
     * Payables raised by purchase-order receipts (same measure as the AP aging, purchase readiness B2: stocked lines
     * only, with the receipts' rate in {@code rate}); two organization parameters.
     */
    static final String RECEIPT_VOUCHER_PAYABLES = com.inventoryerp.accounting.application.ApOpenItemsSql
            .RECEIPT_VOUCHER_PAYABLES;

    /**
     * partnerId → payments not yet allocated at the date ({@code inbound} for customers), in base currency; an
     * allocation counts from the later of the payment's and the document's date, as in {@link #at}. Finance audit A5:
     * only payments whose journal entry posted the partner's leg to the side's control accounts (receivable for
     * inbound, payable for outbound) count, or that have no entry: a customer's credit-note refund (outbound, against
     * the receivable) or a supplier refund (inbound, against the payable) is no unapplied payment of the other side,
     * and neither is a payment posted to an advance or deposit account.
     */
    public Map<String, BigDecimal> unapplied(ReportContext ctx, String direction, LocalDate asOf) {
        Timestamp end = SqlRows.ts(ctx.endExclusive(asOf));
        Map<String, BigDecimal> out = new java.util.LinkedHashMap<>();
        String control = "inbound".equals(direction) ? "receivable" : "payable";
        for (Map<String, Object> r : SqlRows.list(spec(ctx, end, "SELECT p.\"partnerId\", sum((p.amount - ("
                + OpenAmountChanges.APPLIED + ")) * coalesce(p.\"exchangeRate\", 1)) AS open FROM \"Payment\" p WHERE"
                + " p.\"organizationId\" = :org AND p.direction::text = :direction AND p.\"paymentDate\" < :end AND"
                + " (p.\"voidedAt\" IS NULL AND p.status::text <> 'cancelled' OR " + OpenAmountChanges.VOIDED_LATER
                + ") AND p.\"refundOfId\" IS NULL AND (p.\"journalEntryId\" IS NULL OR EXISTS (SELECT 1 FROM"
                + " \"JournalLine\" jl JOIN \"Account\" ja ON ja.id = jl.\"accountId\" JOIN \"AccountCategory\" jc"
                + " ON jc.id = ja.\"categoryId\" WHERE jl.\"journalEntryId\" = p.\"journalEntryId\" AND"
                + " jc.key = :control AND jl.\"partnerId\" IS NOT DISTINCT FROM p.\"partnerId\"))" + filters(ctx, "p")
                + " GROUP BY p.\"partnerId\"").param("direction", direction).param("control", control))) {
            BigDecimal v = SqlRows.dec(r, "open");
            if (v.signum() > 0) {
                out.put(r.get("partnerId") == null ? "" : (String) r.get("partnerId"), v);
            }
        }
        return out;
    }
}
