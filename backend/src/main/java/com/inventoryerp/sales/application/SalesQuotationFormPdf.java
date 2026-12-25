package com.inventoryerp.sales.application;

import com.inventoryerp.core.application.ProductSizingService;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.openpdf.text.Document;
import org.openpdf.text.DocumentException;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.FontFactory;
import org.openpdf.text.Image;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;

/**
 * Customer quotation in the "letterhead" style of {@link QuoteLayout}: a banner across the page, the centred title, a
 * bill-to block beside the dates, a fully ruled item table (S/N, description, type, unit, quantity, prices) and the
 * subtotal / tax / total under its price columns. Prices print without tax, so the lines add up to the subtotal.
 */
public final class SalesQuotationFormPdf {

    /**
     * What to print. {@code billTo} and {@code project} rows print even when their value is empty, like a form;
     * {@code dates} rows without a value are left out. {@code lines} are the rows of {@link SalesQuotationPdf.Quote}
     * plus {@code type}, with {@code unitPrice} and {@code total} before tax.
     */
    public record Form(SalesQuotationPdf.Company company, byte[] banner, List<SalesQuotationPdf.Fact> billTo,
            List<SalesQuotationPdf.Fact> project, List<SalesQuotationPdf.Fact> dates, List<Map<String, Object>> lines,
            String currency, BigDecimal subtotal, String taxLabel, BigDecimal tax, BigDecimal total, String notes,
            String terms, boolean images) {}

    /** One table column: its heading, relative width and the alignment of its cells. */
    private record Column(String key, String heading, float width, int align) {}

    private static final Color CELL = new Color(245, 245, 245);
    private static final Color TOTAL = new Color(255, 243, 224);
    private static final Color GRID = Color.BLACK;
    private static final int MIN_ROWS = 12;

    private SalesQuotationFormPdf() {}

    public static byte[] render(Form q, QuoteLayout layout) {
        Color accent = SalesQuotationPdf.color(layout.accentColor());
        Rectangle size = switch (layout.paperSize()) {
            case "A5" -> PageSize.A5;
            case "Letter" -> PageSize.LETTER;
            default -> PageSize.A4;
        };
        boolean landscape = "landscape".equals(layout.orientation());
        if (landscape) {
            size = size.rotate();
        }
        boolean small = "A5".equals(layout.paperSize()) && !landscape;
        float base = small ? 7 : 9;
        Font body = FontFactory.getFont(FontFactory.HELVETICA, base);
        Font bold = FontFactory.getFont(FontFactory.HELVETICA_BOLD, base);
        Font muted = FontFactory.getFont(FontFactory.HELVETICA, base - 1, SalesQuotationPdf.MUTED);
        Font italic = FontFactory.getFont(FontFactory.HELVETICA_OBLIQUE, base);
        Font label = FontFactory.getFont(FontFactory.TIMES_BOLD, base + 0.5f);
        Font value = FontFactory.getFont(FontFactory.TIMES_ROMAN, base + 0.5f);
        Font heading = FontFactory.getFont(FontFactory.TIMES_BOLD, base + 0.5f, accent);
        Font head = FontFactory.getFont(FontFactory.TIMES_BOLD, base + 0.5f, Color.WHITE);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        float margin = small ? 24 : 36;
        Document pdf = new Document(size, margin, margin, margin, margin + (layout.footerText().isBlank() ? 10 : 24));
        try {
            PdfWriter writer = PdfWriter.getInstance(pdf, out);
            writer.setPageEvent(new SalesQuotationPdf.Footer(layout.footerText(), muted));
            pdf.open();
            float width = pdf.right() - pdf.left();

            if (!banner(pdf, q.banner(), width, small)) {
                letterhead(pdf, q.company(), layout, accent, muted, small);
            }
            Paragraph title = new Paragraph(layout.title(), FontFactory.getFont(FontFactory.TIMES_BOLD, small ? 14 : 18,
                    SalesQuotationPdf.color(layout.titleColor())));
            title.setAlignment(Element.ALIGN_CENTER);
            title.setSpacingAfter(6);
            pdf.add(title);

            // Bill to on the left, number and dates on the right.
            PdfPTable top = new PdfPTable(new float[] {1.6f, 1});
            top.setWidthPercentage(100);
            PdfPCell left = SalesQuotationPdf.plain();
            left.addElement(new Paragraph("BILL TO:", heading));
            facts(left, q.billTo(), bold, body);
            left.addElement(new Paragraph(" ", body));
            facts(left, q.project(), bold, body);
            top.addCell(left);
            PdfPTable dates = new PdfPTable(new float[] {1, 1.3f});
            for (SalesQuotationPdf.Fact f : q.dates()) {
                if (f.value() == null || f.value().isBlank()) {
                    continue;
                }
                for (Phrase p : List.of(new Phrase(f.label() + ":", label), new Phrase(f.value(), value))) {
                    PdfPCell c = SalesQuotationPdf.plain();
                    c.setPhrase(p);
                    c.setPaddingBottom(3);
                    dates.addCell(c);
                }
            }
            PdfPCell right = SalesQuotationPdf.plain();
            right.addElement(dates);
            top.addCell(right);
            pdf.add(top);

            if (!layout.headerText().isBlank()) {
                Paragraph h = new Paragraph(layout.headerText(), body);
                h.setSpacingBefore(6);
                pdf.add(h);
            }

            List<Column> cols = columns(q, layout);
            float[] w = new float[cols.size()];
            for (int i = 0; i < w.length; i++) {
                w[i] = cols.get(i).width();
            }
            boolean cents = hasCents(q);
            PdfPTable t = new PdfPTable(w);
            t.setWidthPercentage(100);
            t.setHeaderRows(1);
            t.setSpacingBefore(6);
            for (Column c : cols) {
                PdfPCell h = grid(new Phrase(c.heading(), head), Element.ALIGN_CENTER, accent);
                h.setVerticalAlignment(Element.ALIGN_BOTTOM);
                t.addCell(h);
            }
            int serial = 0;
            int rows = 0;
            for (Map<String, Object> l : q.lines()) {
                Object kind = l.get("displayType");
                if (kind != null && !layout.showSections()) {
                    continue;
                }
                rows++;
                if (kind != null) {
                    textRow(t, cols, SalesQuotationPdf.text(l.get("description")),
                            "line_section".equals(kind) ? bold : italic, !"line_section".equals(kind));
                    continue;
                }
                serial++;
                for (Column c : cols) {
                    if ("image".equals(c.key())) {
                        PdfPCell image = SalesQuotationPdf.imageCell(l.get("imageBytes") instanceof byte[] b ? b : null);
                        image.setBorderColor(GRID);
                        image.setBackgroundColor(CELL);
                        t.addCell(image);
                        continue;
                    }
                    Phrase p = new Phrase(switch (c.key()) {
                        case "serial" -> String.valueOf(serial);
                        case "quantity" -> SalesQuotationPdf.qty(l.get("quantity"));
                        case "unitPrice", "total" -> money(l.get(c.key()), cents);
                        case "discountPercent" -> SalesQuotationPdf.disc(l.get("discountPercent"));
                        default -> SalesQuotationPdf.text(l.get(c.key()));
                    }, body);
                    String sized = "description".equals(c.key()) && layout.showSize() ? ProductSizingService.label(
                            ProductSizingService.Sizing.stored(l), l.get("sizingUnit") == null ? null
                                    : String.valueOf(l.get("sizingUnit"))) : null;
                    if (sized != null) {
                        p.add(new Phrase("\n" + sized, muted));
                    }
                    t.addCell(grid(p, c.align(), CELL));
                }
            }
            // A short quotation keeps the height of the paper form: empty ruled rows under the items.
            if (!landscape && !small && !q.images()) {
                for (; rows < MIN_ROWS; rows++) {
                    textRow(t, cols, " ", body, false);
                }
            }
            pdf.add(t);
            totals(pdf, q, cols, w, cents, label, body, heading, accent);

            block(pdf, "NOTES", layout.showNotes() ? q.notes() : null, heading, body);
            block(pdf, "TERMS & CONDITIONS", layout.showTerms() ? q.terms() : null, heading, body);
            if (layout.showSignature()) {
                SalesQuotationPdf.signature(pdf, bold, muted);
            }
            pdf.close();
        } catch (DocumentException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static List<Column> columns(Form q, QuoteLayout layout) {
        String currency = q.currency() == null || q.currency().isBlank() ? "" : "\n(" + q.currency() + ")";
        List<Column> cols = new ArrayList<>();
        cols.add(new Column("serial", "S/N", 0.6f, Element.ALIGN_CENTER));
        if (q.images()) {
            cols.add(new Column("image", "Image", 1.2f, Element.ALIGN_CENTER));
        }
        cols.add(new Column("description", "Item Description", 3.6f, Element.ALIGN_LEFT));
        cols.add(new Column("type", "Type", 1.3f, Element.ALIGN_LEFT));
        if (layout.showUnit()) {
            cols.add(new Column("unit", "UOM", 0.9f, Element.ALIGN_LEFT));
        }
        cols.add(new Column("quantity", "Qty", 0.9f, Element.ALIGN_RIGHT));
        cols.add(new Column("unitPrice", "Unit Price" + currency, 1.5f, Element.ALIGN_RIGHT));
        // Only when something is discounted: without the column such a line would not add up.
        if (layout.showDiscount() && q.lines().stream().anyMatch(l -> !SalesQuotationPdf.disc(l.get("discountPercent"))
                .isEmpty())) {
            cols.add(new Column("discountPercent", "Disc %", 1.1f, Element.ALIGN_RIGHT));
        }
        if (layout.showTax()) {
            cols.add(new Column("tax", "Tax", 1, Element.ALIGN_LEFT));
        }
        cols.add(new Column("total", "Total Price" + currency, 1.6f, Element.ALIGN_RIGHT));
        return cols;
    }

    /** The banner scaled to the page width; false when there is none or it cannot be read. */
    private static boolean banner(Document pdf, byte[] bytes, float width, boolean small) throws DocumentException {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        Image image;
        try {
            image = Image.getInstance(bytes);
        } catch (Exception e) {
            return false;
        }
        image.scaleToFit(width, small ? 80 : 120);
        image.setAlignment(Element.ALIGN_CENTER);
        pdf.add(image);
        return true;
    }

    /** Without a banner: the logo beside the company name and contact lines. */
    private static void letterhead(Document pdf, SalesQuotationPdf.Company company, QuoteLayout layout, Color accent,
            Font muted, boolean small) throws DocumentException {
        Image logo = null;
        if (layout.showLogo() && company.logo() != null) {
            try {
                logo = Image.getInstance(company.logo());
                logo.scaleToFit(small ? 80 : 120, small ? 45 : 60);
            } catch (Exception e) {
                logo = null; // unreadable logo: print without it
            }
        }
        PdfPTable t = new PdfPTable(logo == null ? new float[] {1} : new float[] {1, 3});
        t.setWidthPercentage(100);
        t.setSpacingAfter(6);
        if (logo != null) {
            PdfPCell c = SalesQuotationPdf.plain();
            c.addElement(logo);
            t.addCell(c);
        }
        PdfPCell c = SalesQuotationPdf.plain();
        c.addElement(new Paragraph(company.name(), FontFactory.getFont(FontFactory.TIMES_BOLD, small ? 13 : 16, accent)));
        if (layout.showCompanyDetails()) {
            for (String l : company.lines()) {
                c.addElement(new Paragraph(l, muted));
            }
        }
        t.addCell(c);
        pdf.add(t);
    }

    private static void facts(PdfPCell cell, List<SalesQuotationPdf.Fact> facts, Font bold, Font body) {
        for (SalesQuotationPdf.Fact f : facts) {
            Paragraph p = new Paragraph();
            p.setLeading(body.getSize() * 1.4f);
            p.add(new Phrase(f.label() + ": ", bold));
            p.add(new Phrase(f.value() == null ? "" : f.value(), body));
            cell.addElement(p);
        }
    }

    /** A section, note or empty row: the text starts in the description column; {@code wide} lets it run to the end. */
    private static void textRow(PdfPTable t, List<Column> cols, String text, Font font, boolean wide) {
        for (int i = 0; i < cols.size(); i++) {
            boolean here = "description".equals(cols.get(i).key());
            PdfPCell c = grid(new Phrase(here ? text : "", font), Element.ALIGN_LEFT, CELL);
            if (here && wide) {
                c.setColspan(cols.size() - i);
                t.addCell(c);
                return;
            }
            t.addCell(c);
        }
    }

    /** Subtotal, tax and total under the two price columns of the item table. */
    private static void totals(Document pdf, Form q, List<Column> cols, float[] w, boolean cents, Font label, Font body,
            Font heading, Color accent) throws DocumentException {
        int from = 0;
        while (!"unitPrice".equals(cols.get(from).key())) {
            from++;
        }
        PdfPTable m = new PdfPTable(w);
        m.setWidthPercentage(100);
        m.setKeepTogether(true);
        Font strong = FontFactory.getFont(FontFactory.HELVETICA_BOLD, body.getSize(), accent);
        Object[][] rows = {{"SUBTOTAL:", q.subtotal(), label, body}, {q.taxLabel(), q.tax(), label, body},
                {"TOTAL:", q.total(), heading, strong}};
        for (int r = 0; r < rows.length; r++) {
            PdfPCell gap = SalesQuotationPdf.plain();
            gap.setColspan(from);
            m.addCell(gap);
            PdfPCell a = grid(new Phrase((String) rows[r][0], (Font) rows[r][2]), Element.ALIGN_LEFT, null);
            a.setColspan(cols.size() - 1 - from);
            m.addCell(a);
            m.addCell(grid(new Phrase(money(rows[r][1], cents), (Font) rows[r][3]), Element.ALIGN_RIGHT,
                    r == rows.length - 1 ? TOTAL : null));
        }
        pdf.add(m);
    }

    private static void block(Document pdf, String title, String text, Font heading, Font body)
            throws DocumentException {
        if (text == null || text.isBlank()) {
            return;
        }
        Paragraph h = new Paragraph(title, heading);
        h.setSpacingBefore(8);
        pdf.add(h);
        Paragraph p = new Paragraph(text, body);
        p.setLeading(body.getSize() * 1.4f);
        pdf.add(p);
    }

    private static PdfPCell grid(Phrase p, int align, Color background) {
        PdfPCell c = new PdfPCell(p);
        c.setHorizontalAlignment(align);
        c.setVerticalAlignment(Element.ALIGN_MIDDLE);
        c.setPadding(2.5f);
        c.setPaddingBottom(3.5f);
        c.setBorderColor(GRID);
        c.setBackgroundColor(background);
        return c;
    }

    /** Whole amounts print without decimals; as soon as one amount has cents, every amount shows two. */
    private static boolean hasCents(Form q) {
        List<Object> amounts = new ArrayList<>(List.of(q.subtotal(), q.tax(), q.total()));
        for (Map<String, Object> l : q.lines()) {
            if (l.get("displayType") == null) {
                amounts.add(l.get("unitPrice"));
                amounts.add(l.get("total"));
            }
        }
        return amounts.stream().filter(a -> a != null).map(a -> new BigDecimal(a.toString()).setScale(2,
                RoundingMode.HALF_UP)).anyMatch(a -> a.stripTrailingZeros().scale() > 0);
    }

    private static String money(Object v, boolean cents) {
        if (v == null) {
            return "";
        }
        int scale = cents ? 2 : 0;
        return String.format(Locale.ROOT, "%,." + scale + "f", new BigDecimal(v.toString()).setScale(scale,
                RoundingMode.HALF_UP));
    }
}
