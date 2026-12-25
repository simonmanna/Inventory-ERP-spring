package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.OpeningDocument;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.openpdf.text.Document;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.FontFactory;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * CSV and PDF report exports (port of {@code export.controller.ts}): trial balance CSV, AR aging CSV and the invoice
 * PDF. CSV follows {@code csv-stringify} defaults (header row, {@code \n} records, trailing newline, quoting only when
 * needed); numbers use JavaScript {@code Number(x).toFixed(2)}.
 */
@Service
public class ReportExportService {

    /** A rendered export: download file name and content. */
    public record Export(String filename, byte[] content) {}

    private final JdbcClient jdbc;

    public ReportExportService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** JavaScript {@code Number(value).toFixed(2)} (rounds the exact binary value half-up on the magnitude). */
    static String toFixed2(Object value) {
        double d = value == null ? 0 : value instanceof Number n ? n.doubleValue() : Double.parseDouble(value.toString());
        if (Double.isNaN(d)) {
            return "NaN";
        }
        String abs = new BigDecimal(Math.abs(d)).setScale(2, RoundingMode.HALF_UP).toPlainString();
        return d < 0 ? "-" + abs : abs;
    }

    private static String csvField(Object v) {
        String s = v == null ? "" : v.toString();
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static String csv(List<String> columns, List<List<Object>> rows) {
        StringBuilder out = new StringBuilder(String.join(",", columns)).append('\n');
        for (List<Object> row : rows) {
            out.append(String.join(",", row.stream().map(ReportExportService::csvField).toList())).append('\n');
        }
        return out.toString();
    }

    private static String day(Instant i) {
        return BusinessZone.day(i).toString();
    }

    @Transactional(readOnly = true)
    public Export trialBalanceCsv(String asOf) {
        String org = TenantContext.organizationId();
        java.time.ZoneId zone = AccountingDay.zone(jdbc);
        Instant date = asOf != null && !asOf.isEmpty() ? LedgerQueries.dateEnd(asOf, zone) : Instant.now();
        // Nest put the entry filter only in the LEFT JOIN condition but summed every line, so drafts and lines after
        // asOf were counted; sum only lines whose entry passed the filter (review 2026-11-15, R-5).
        List<List<Object>> rows = SqlRows.list(jdbc.sql("SELECT a.code, a.name, ac.key AS \"categoryKey\", ac.name AS \"categoryName\","
                        + " ac.\"classification\"::text AS classification, COALESCE(SUM(jl.\"baseDebit\") FILTER (WHERE je.id IS NOT NULL), 0)::text AS debit,"
                        + " COALESCE(SUM(jl.\"baseCredit\") FILTER (WHERE je.id IS NOT NULL), 0)::text AS credit,"
                        + " COALESCE(SUM(jl.\"baseDebit\" - jl.\"baseCredit\") FILTER (WHERE je.id IS NOT NULL), 0)::text"
                        + " AS balance"
                        + " FROM \"Account\" a LEFT JOIN \"AccountCategory\" ac ON ac.id = a.\"categoryId\""
                        + " LEFT JOIN \"JournalLine\" jl ON jl.\"accountId\" = a.id"
                        + " LEFT JOIN \"JournalEntry\" je ON je.id = jl.\"journalEntryId\" AND je.status IN ('posted', 'reversed')"
                        + " AND je.\"postingDate\" <= ? WHERE a.\"organizationId\" = ?"
                        + " GROUP BY a.id, a.code, a.name, a.\"sortOrder\", ac.key, ac.name, ac.\"classification\""
                        + " ORDER BY a.\"sortOrder\", a.code").params(FiscalPeriodControl.ts(date), org))
                .stream().map(r -> List.<Object>of(r.get("code"), r.get("name"),
                        r.get("categoryName") != null ? r.get("categoryName") : r.get("categoryKey") != null ? r.get("categoryKey") : "",
                        r.get("classification") != null ? r.get("classification") : "",
                        toFixed2(r.get("debit")), toFixed2(r.get("credit")), toFixed2(r.get("balance"))))
                .toList();
        String body = csv(List.of("code", "name", "category", "classification", "debit", "credit", "balance"), rows);
        // The as-of day is the organisation's calendar day (accounting day): name the file after it, not after the UTC
        // instant of its midnight (which is the day before east of UTC).
        return new Export("trial-balance-" + java.time.LocalDate.ofInstant(date, zone) + ".csv", body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Open customer invoices. With balances from other books (ADR-S108) two columns more: number and date of the old
     * invoice.
     */
    @Transactional(readOnly = true)
    public Export arAgingCsv() {
        String org = TenantContext.organizationId();
        Instant now = Instant.now();
        List<Map<String, Object>> open = SqlRows.list(jdbc.sql("SELECT d.\"documentNumber\", p.name AS partner, d.\"issueDate\", d.\"dueDate\","
                        + " d.\"totalAmount\", d.\"amountResidual\", " + OpeningDocument.oldNumber("d")
                        + " AS \"oldNumber\", "
                        + OpeningDocument.oldDate("d")
                        + " AS \"oldDate\" FROM \"Document\" d LEFT JOIN \"Partner\" p ON p.id = d.\"partnerId\""
                        + " WHERE d.\"organizationId\" = ? AND d.\"documentType\"::text = 'sales_invoice' AND d.status::text = 'posted'"
                        + " AND d.\"amountResidual\" > 0 ORDER BY d.\"dueDate\" ASC").param(org));
        boolean old = open.stream().anyMatch(d -> d.get("oldNumber") != null || d.get("oldDate") != null);
        List<List<Object>> rows = open.stream().map(d -> {
            Instant due = (Instant) d.get("dueDate");
            List<Object> row = new ArrayList<>(List.<Object>of(d.get("documentNumber"), d.get("partner") != null
                    ? d.get("partner") : "", day((Instant) d.get("issueDate")), due != null ? day(due) : "",
                    bucket(due, now), toFixed2(SqlRows.dec(d, "totalAmount").doubleValue()),
                    toFixed2(SqlRows.dec(d, "amountResidual").doubleValue())));
            if (old) {
                row.add(d.get("oldNumber") == null ? "" : d.get("oldNumber"));
                row.add(d.get("oldDate") == null ? "" : d.get("oldDate").toString());
            }
            return row;
        }).toList();
        List<String> header = new ArrayList<>(List.of("documentNumber", "partner", "issueDate", "dueDate", "bucket",
                "amount", "residual"));
        if (old) {
            header.addAll(List.of("oldNumber", "oldDate"));
        }
        String body = csv(header, rows);
        return new Export("ar-aging-" + day(now) + ".csv", body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String bucket(Instant due, Instant now) {
        long diffDays = due == null ? 0 : BusinessZone.daysBetween(due, now);
        if (diffDays <= 0) {
            return "Current";
        }
        if (diffDays <= 30) {
            return "1-30";
        }
        if (diffDays <= 60) {
            return "31-60";
        }
        if (diffDays <= 90) {
            return "61-90";
        }
        return "90+";
    }

    /**
     * Invoice / document PDF; {@code null} when not found. Like Nest, the id comes from the {@code ?id=} query
     * parameter (the path segment is ignored); without it the organization's first document is rendered.
     */
    @Transactional(readOnly = true)
    public Export invoicePdf(String id) {
        String org = TenantContext.organizationId();
        Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT d.*, d.\"documentType\"::text AS doc_type, p.name AS partner_name,"
                + " p.\"taxNumber\" AS partner_tin, p.phone AS partner_phone, p.email AS partner_email,"
                + " COALESCE(c.code, g.\"currencyCode\") AS currency, COALESCE(c.\"decimalPlaces\", gc.\"decimalPlaces\", 2) AS dp, "
                + OpeningDocument.is("d") + " AS old, " + OpeningDocument.oldNumber("d") + " AS old_number, "
                + OpeningDocument.oldDate("d") + " AS old_date"
                + " FROM \"Document\" d LEFT JOIN \"Partner\" p ON p.id = d.\"partnerId\" JOIN \"Organization\" g ON g.id ="
                + " d.\"organizationId\" LEFT JOIN \"Currency\" c ON (c.id = d.\"currencyId\" OR c.code = d.\"currencyId\") LEFT JOIN \"Currency\" gc ON gc.code ="
                + " g.\"currencyCode\" WHERE d.\"organizationId\" = :org" + (id != null ? " AND d.id = :id" : "") + " LIMIT 1")
                .param("org", org).params(id != null ? Map.of("id", id) : Map.of()));
        if (doc == null) {
            return null;
        }
        // SF-15: seller name, address, phone, e-mail and TIN as on the other sales documents (company settings first,
        // then the receipt header).
        Map<String, Object> organization = SqlRows.one(jdbc.sql("SELECT COALESCE(NULLIF(\"receiptHeader\"->>'businessName',"
                + " ''), name) AS name, COALESCE(NULLIF(settings->>'address', ''), \"receiptHeader\"->>'addressLine1') AS a1,"
                + " \"receiptHeader\"->>'addressLine2' AS a2, COALESCE(NULLIF(settings->>'phone', ''),"
                + " \"receiptHeader\"->>'phone') AS phone, settings->>'email' AS email, COALESCE(NULLIF(settings->>'taxNumber',"
                + " ''), NULLIF(settings->>'tin', ''), \"receiptHeader\"->>'taxId') AS tin FROM \"Organization\" WHERE id = ?")
                .param(org));
        List<Map<String, Object>> lines = SqlRows.list(jdbc.sql("SELECT l.description, l.quantity, l.\"unitPrice\","
                + " l.\"discountPercent\", l.subtotal, l.\"taxAmount\", l.total, (SELECT coalesce(u.symbol, u.code, u.name) FROM"
                + " \"UnitOfMeasure\" u WHERE u.id = l.\"uomId\") AS unit FROM \"DocumentLine\" l WHERE l.\"documentId\" = ?"
                + " ORDER BY l.\"lineNumber\", l.id").param(doc.get("id")));
        List<Map<String, Object>> taxes = SqlRows.list(jdbc.sql("SELECT t.name, x.rate, sum(x.base) AS base, sum(x.amount) AS"
                + " amount FROM \"DocumentLineTax\" x JOIN \"Tax\" t ON t.id = x.\"taxId\" WHERE x.\"documentId\" = ? GROUP BY"
                + " t.name, x.rate ORDER BY t.name").param(doc.get("id")));
        int dp = ((Number) doc.get("dp")).intValue();
        String cur = String.valueOf(doc.get("currency"));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document pdf = new Document(PageSize.A4, 40, 40, 40, 40);
        PdfWriter.getInstance(pdf, out);
        pdf.open();
        Font gray9 = FontFactory.getFont(FontFactory.HELVETICA, 9, java.awt.Color.GRAY);
        Font f9 = FontFactory.getFont(FontFactory.HELVETICA, 9);
        Font b9 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9);
        Font f10 = FontFactory.getFont(FontFactory.HELVETICA, 10);
        Font b10 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 10);
        Font b12 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12);

        String type = (String) doc.get("doc_type");
        boolean taxed = SqlRows.dec(doc, "taxAmount").signum() != 0;
        // a balance from other books (ADR-S108) is no invoice of this company: its paper is the old one
        boolean old = Boolean.TRUE.equals(doc.get("old"));
        String title = old ? "OPENING BALANCE" : "sales_invoice".equals(type) ? (taxed ? "TAX INVOICE" : "INVOICE")
                : "credit_note".equals(type) ? "CREDIT NOTE" : type.toUpperCase();
        PdfPTable head = new PdfPTable(new float[] {3, 2});
        head.setWidthPercentage(100);
        PdfPCell seller = cell(null);
        seller.addElement(new Paragraph(organization == null ? "ERP" : String.valueOf(organization.get("name")),
                FontFactory.getFont(FontFactory.HELVETICA_BOLD, 16)));
        if (organization != null) {
            for (String[] k : new String[][] {{"a1", ""}, {"a2", ""}, {"phone", "Tel: "}, {"email", ""}, {"tin", "TIN: "}}) {
                Object v = organization.get(k[0]);
                if (v != null && !v.toString().isBlank()) {
                    seller.addElement(new Paragraph(k[1] + v, gray9));
                }
            }
        }
        head.addCell(seller);
        PdfPCell meta = cell(null);
        meta.addElement(aligned(title, FontFactory.getFont(FontFactory.HELVETICA_BOLD, 16), Element.ALIGN_RIGHT));
        meta.addElement(aligned("No. " + doc.get("documentNumber"), b10, Element.ALIGN_RIGHT));
        if (doc.get("old_number") != null || doc.get("old_date") != null) {
            meta.addElement(aligned("Old invoice" + (doc.get("old_number") == null ? "" : " " + doc.get("old_number"))
                    + (doc.get("old_date") == null ? "" : " of " + doc.get("old_date")), b10, Element.ALIGN_RIGHT));
        }
        meta.addElement(aligned("Date: " + docDay((Instant) doc.get("issueDate")), f10, Element.ALIGN_RIGHT));
        if (doc.get("dueDate") != null) {
            meta.addElement(aligned("Due: " + docDay((Instant) doc.get("dueDate")), f10, Element.ALIGN_RIGHT));
        }
        meta.addElement(aligned("Currency: " + cur, f10, Element.ALIGN_RIGHT));
        if (!old && doc.get("reference") != null && !((String) doc.get("reference")).isEmpty()) {
            meta.addElement(aligned("Reference: " + doc.get("reference"), f10, Element.ALIGN_RIGHT));
        }
        head.addCell(meta);
        pdf.add(head);
        pdf.add(new Paragraph(" "));
        pdf.add(new Paragraph("Bill to", b10));
        pdf.add(new Paragraph(doc.get("partner_name") != null ? (String) doc.get("partner_name") : "", f10));
        for (String[] k : new String[][] {{"deliveryAddress", ""}, {"partner_phone", "Tel: "}, {"partner_email", ""},
                {"partner_tin", "TIN: "}}) {
            Object v = doc.get(k[0]);
            if (v != null && !v.toString().isBlank()) {
                pdf.add(new Paragraph(k[1] + v, f9));
            }
        }
        pdf.add(new Paragraph(" "));

        // Unit price and discount are tax-exclusive unless the line says otherwise; net, VAT and total per line, so the
        // line maths reads left to right (net = qty × price × (1 − discount)).
        PdfPTable t = new PdfPTable(new float[] {5, 1.3f, 1, 2, 1.1f, 2, 1.7f,
                2});
        t.setWidthPercentage(100);
        t.setHeaderRows(1);
        for (String h : List.of("Description", "Qty", "Unit", "Unit price", "Disc %", "Net", "Tax", "Total")) {
            PdfPCell c = cell(new Phrase(h, b9));
            c.setBorder(Rectangle.BOTTOM);
            c.setHorizontalAlignment("Description".equals(h) || "Unit".equals(h) ? Element.ALIGN_LEFT : Element.ALIGN_RIGHT);
            t.addCell(c);
        }
        for (Map<String, Object> ln : lines) {
            t.addCell(cell(new Phrase(String.valueOf(ln.get("description")), f9)));
            t.addCell(right(PostingService.plain(SqlRows.dec(ln, "quantity")), f9));
            t.addCell(cell(new Phrase(ln.get("unit") == null ? "" : String.valueOf(ln.get("unit")), f9)));
            t.addCell(right(money(SqlRows.dec(ln, "unitPrice"), Math.max(dp, 0), true), f9));
            t.addCell(right(SqlRows.dec(ln, "discountPercent").signum() == 0 ? ""
                    : PostingService.plain(SqlRows.dec(ln, "discountPercent")), f9));
            t.addCell(right(money(SqlRows.dec(ln, "subtotal"), dp, false), f9));
            t.addCell(right(money(SqlRows.dec(ln, "taxAmount"), dp, false), f9));
            t.addCell(right(money(SqlRows.dec(ln, "total"), dp, false), f9));
        }
        pdf.add(t);
        pdf.add(new Paragraph(" "));
        PdfPTable sums = new PdfPTable(new float[] {4, 2});
        sums.setWidthPercentage(50);
        sums.setHorizontalAlignment(Element.ALIGN_RIGHT);
        sums.addCell(cell(new Phrase("Total excluding tax (" + cur + ")", f10)));
        sums.addCell(right(money(SqlRows.dec(doc, "subtotal"), dp, false), f10));
        for (Map<String, Object> x : taxes) {
            sums.addCell(cell(new Phrase(x.get("name") + " " + PostingService.plain(SqlRows.dec(x, "rate"))
                    + "% on " + money(SqlRows.dec(x, "base"), dp, false), f10)));
            sums.addCell(right(money(SqlRows.dec(x, "amount"), dp, false), f10));
        }
        if (taxes.isEmpty() && taxed) {
            sums.addCell(cell(new Phrase("Tax", f10)));
            sums.addCell(right(money(SqlRows.dec(doc, "taxAmount"), dp, false), f10));
        }
        sums.addCell(cell(new Phrase("Total (" + cur + ")", b12)));
        sums.addCell(right(money(SqlRows.dec(doc, "totalAmount"), dp, false), b12));
        sums.addCell(cell(new Phrase("Amount due", b10)));
        sums.addCell(right(money(SqlRows.dec(doc, "amountResidual"), dp, false), b10));
        pdf.add(sums);
        if (doc.get("notes") != null && !((String) doc.get("notes")).isEmpty()) {
            pdf.add(new Paragraph(" "));
            pdf.add(new Paragraph("Notes: " + doc.get("notes"), gray9));
        }
        pdf.close();
        return new Export(doc.get("documentNumber") + ".pdf", out.toByteArray());
    }

    /**
     * SF-15: the calendar day of a document date. Typed dates are stored at midnight UTC, due dates worked out before
     * V864 at midnight in the organization's zone (21:00 UTC the day before in Kampala).
     */
    static String docDay(Instant i) {
        return docDay(i, com.inventoryerp.kernel.common.BusinessZone.get());
    }

    static String docDay(Instant i, java.time.ZoneId zone) {
        return BusinessZone.day(i, zone).toString();
    }

    /** An amount with thousands separators in the currency's decimals ({@code atLeast}: never fewer than needed). */
    static String money(BigDecimal v, int dp, boolean atLeast) {
        BigDecimal x = v == null ? BigDecimal.ZERO : v;
        int scale = atLeast ? Math.max(dp, Math.min(6, x.stripTrailingZeros().scale())) : dp;
        java.text.DecimalFormat f = new java.text.DecimalFormat(scale <= 0 ? "#,##0" : "#,##0." + "0".repeat(scale),
                java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT));
        return f.format(x.setScale(Math.max(scale, 0), RoundingMode.HALF_UP));
    }

    private static PdfPCell cell(Phrase p) {
        PdfPCell c = p == null ? new PdfPCell() : new PdfPCell(p);
        c.setBorder(Rectangle.NO_BORDER);
        c.setPadding(3);
        return c;
    }

    private static PdfPCell right(String text, Font font) {
        PdfPCell c = cell(new Phrase(text, font));
        c.setHorizontalAlignment(Element.ALIGN_RIGHT);
        return c;
    }

    private static Paragraph aligned(String text, Font font, int alignment) {
        Paragraph p = new Paragraph(text, font);
        p.setAlignment(alignment);
        return p;
    }
}
