package com.inventoryerp.sales.application;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.openpdf.text.Document;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.FontFactory;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.Rectangle;
import org.openpdf.text.pdf.ColumnText;
import org.openpdf.text.pdf.PdfCopy;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfPageEventHelper;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.PdfWriter;

/**
 * The size list behind a quotation made from site measurements (ADR-S111): every measured row as it was written, with the
 * quantity it counts for. A document of its own that is put after the quotation, whatever layout that was printed in.
 */
public final class SalesMeasurementPdf {

    /** {@code quantity}: m² or m, as the group is billed. */
    public record Row(BigDecimal a, BigDecimal b, int pieces, String label, BigDecimal quantity) {}

    /** {@code billBy}: {@code area} or {@code length}. */
    public record Group(String name, String billBy, List<Row> rows) {}

    public record SizeList(String quotationNumber, String unit, List<Group> groups) {}

    private static final Color BAND = new Color(243, 244, 246);
    private static final Color RULE = new Color(209, 213, 219);
    private static final Color MUTED = new Color(100, 108, 120);

    private SalesMeasurementPdf() {}

    /** {@code quotation} followed by the size list; the quotation alone when there is no list. */
    static byte[] append(byte[] quotation, SizeList list, QuoteLayout layout) {
        if (list == null) {
            return quotation;
        }
        PdfReader first = null;
        PdfReader second = null;
        try {
            first = new PdfReader(quotation);
            second = new PdfReader(render(list, layout, first.getNumberOfPages()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Document doc = new Document();
            PdfCopy copy = new PdfCopy(doc, out);
            doc.open();
            for (PdfReader r : List.of(first, second)) {
                for (int i = 1; i <= r.getNumberOfPages(); i++) {
                    copy.addPage(copy.getImportedPage(r, i));
                }
            }
            doc.close();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            if (first != null) {
                first.close();
            }
            if (second != null) {
                second.close();
            }
        }
    }

    /** The list alone; its pages are numbered on from {@code pagesBefore}. */
    static byte[] render(SizeList list, QuoteLayout layout, int pagesBefore) {
        Rectangle size = switch (layout.paperSize()) {
            case "A5" -> PageSize.A5;
            case "Letter" -> PageSize.LETTER;
            default -> PageSize.A4;
        };
        boolean small = "A5".equals(layout.paperSize());
        float base = small ? 8 : 9.5f;
        Color accent = Color.decode(layout.accentColor().length() == 4 ? layout.accentColor().replaceAll("([0-9a-fA-F])",
                "$1$1") : layout.accentColor());
        Font body = FontFactory.getFont(FontFactory.HELVETICA, base);
        Font bold = FontFactory.getFont(FontFactory.HELVETICA_BOLD, base);
        Font muted = FontFactory.getFont(FontFactory.HELVETICA, base - 1, MUTED);
        float margin = small ? 28 : 40;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document pdf = new Document("landscape".equals(layout.orientation()) ? size.rotate() : size, margin, margin, margin,
                margin + 10);
        PdfWriter writer = PdfWriter.getInstance(pdf, out);
        writer.setPageEvent(new PdfPageEventHelper() {
            @Override
            public void onEndPage(PdfWriter w, Document d) {
                ColumnText.showTextAligned(w.getDirectContent(), Element.ALIGN_LEFT, new Phrase(list.quotationNumber(),
                        muted), d.left(), d.bottom() - 14, 0);
                ColumnText.showTextAligned(w.getDirectContent(), Element.ALIGN_RIGHT, new Phrase("Page " + (pagesBefore
                        + w.getPageNumber()), muted), d.right(), d.bottom() - 14, 0);
            }
        });
        pdf.open();
        pdf.add(new Paragraph("Size list", FontFactory.getFont(FontFactory.HELVETICA_BOLD, small ? 13 : 16, accent)));
        Paragraph sub = new Paragraph("Quotation " + list.quotationNumber() + ". Sizes in " + list.unit()
                + ", as measured on site.", muted);
        sub.setSpacingAfter(4);
        pdf.add(sub);
        for (Group g : list.groups()) {
            boolean length = "length".equals(g.billBy());
            String unit = length ? "m" : "m²";
            PdfPTable t = new PdfPTable(new float[] {0.6f, 2.2f, 1, 3, 1.4f});
            t.setWidthPercentage(100);
            t.setSpacingBefore(8);
            t.setHeaderRows(2);
            PdfPCell name = cell(g.name(), bold, Element.ALIGN_LEFT);
            name.setColspan(5);
            name.setBackgroundColor(BAND);
            t.addCell(name);
            t.addCell(cell("No.", bold, Element.ALIGN_RIGHT));
            t.addCell(cell("Size (" + list.unit() + ")", bold, Element.ALIGN_LEFT));
            t.addCell(cell("Pieces", bold, Element.ALIGN_RIGHT));
            t.addCell(cell("Note", bold, Element.ALIGN_LEFT));
            t.addCell(cell(length ? "Length (m)" : "Area (m²)", bold, Element.ALIGN_RIGHT));
            int pieces = 0;
            BigDecimal total = BigDecimal.ZERO;
            int no = 1;
            for (Row r : g.rows()) {
                t.addCell(cell(String.valueOf(no++), muted, Element.ALIGN_RIGHT));
                t.addCell(cell(side(r.a()) + " × " + side(r.b()), body, Element.ALIGN_LEFT));
                t.addCell(cell(String.valueOf(r.pieces()), body, Element.ALIGN_RIGHT));
                t.addCell(cell(r.label() == null ? "" : r.label(), body, Element.ALIGN_LEFT));
                t.addCell(cell(r.quantity().setScale(4, RoundingMode.HALF_UP).toPlainString(), body, Element.ALIGN_RIGHT));
                pieces += r.pieces();
                total = total.add(r.quantity());
            }
            PdfPCell label = cell("Total", bold, Element.ALIGN_LEFT);
            label.setColspan(2);
            t.addCell(label);
            t.addCell(cell(String.valueOf(pieces), bold, Element.ALIGN_RIGHT));
            // The same rounding as the quantity on the quotation, so the two pages show one figure.
            PdfPCell sum = cell(total.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " " + unit,
                    bold, Element.ALIGN_RIGHT);
            sum.setColspan(2);
            t.addCell(sum);
            pdf.add(t);
        }
        pdf.close();
        return out.toByteArray();
    }

    /** 2.5 prints as 2.50, the way sizes are written; more decimals stay. */
    private static String side(BigDecimal v) {
        BigDecimal s = v.stripTrailingZeros();
        return (s.scale() < 2 && v.compareTo(BigDecimal.TEN) < 0 ? s.setScale(2) : s).toPlainString();
    }

    private static PdfPCell cell(String text, Font font, int align) {
        PdfPCell c = new PdfPCell(new Phrase(text, font));
        c.setHorizontalAlignment(align);
        c.setPadding(3);
        c.setBorderColor(RULE);
        return c;
    }
}
