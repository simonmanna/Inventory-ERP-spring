package com.inventoryerp.invoicing.application;

import com.inventoryerp.kernel.common.BusinessZone;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import org.openpdf.text.pdf.ColumnText;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfPageEventHelper;
import org.openpdf.text.pdf.PdfWriter;

/**
 * A4 statement of account (statements STMT-1): letterhead (logo, company, contact lines), the partner block and a
 * summary box with the amount due, the transactions with balance brought forward and running balance, the customer's
 * deposits, open items with days overdue, the aging, and a footer with the page number on every page. Renders the map
 * {@link StatementService#statement} returns; amounts are base currency, formatted {@code #,##0.00}.
 */
final class StatementPdf {

    private static final Color ACCENT = new Color(0x1F, 0x3A, 0x5F);
    private static final Color SHADE = new Color(0xF1, 0xF4, 0xF8);
    private static final Color RULE = new Color(0xD5, 0xDB, 0xE3);
    private static final Color MUTED = new Color(0x5B, 0x67, 0x75);
    private static final Color LATE = new Color(0xB4, 0x23, 0x18);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);

    private static final Font H1 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 15, ACCENT);
    private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 13, ACCENT);
    private static final Font BOLD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 7.8f);
    private static final Font BODY = FontFactory.getFont(FontFactory.HELVETICA, 7.8f);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 7.5f, MUTED);
    private static final Font HEAD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 8, Color.WHITE);
    private static final Font LATE_FONT = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 7.8f, LATE);

    private StatementPdf() {}

    /** {@code letterhead}: name + contact lines; {@code logo}: PNG / JPEG bytes or null; {@code zone}: org zone. */
    @SuppressWarnings("unchecked")
    static byte[] render(Map<String, Object> st, String company, List<String> contact, byte[] logo, ZoneId zone) {
        boolean ar = "ar".equals(st.get("side"));
        Map<String, Object> partner = (Map<String, Object>) st.get("partner");
        String currency = st.get("currency") == null ? "" : String.valueOf(st.get("currency"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document pdf = new Document(PageSize.A4, 36, 36, 40, 48);
        try {
            PdfWriter writer = PdfWriter.getInstance(pdf, out);
            writer.setPageEvent(new Frame(company + " · Statement of account · " + partner.get("name")));
            pdf.open();

            // letterhead: logo + company on the left, title and facts on the right
            PdfPTable head = new PdfPTable(new float[] {1.25f, 1f});
            head.setWidthPercentage(100);
            PdfPCell left = plain();
            if (logo != null) {
                try {
                    Image img = Image.getInstance(logo);
                    img.scaleToFit(120, 52);
                    left.addElement(img);
                } catch (Exception e) {
                    // unreadable logo: print without it
                }
            }
            left.addElement(new Paragraph(company, H1));
            for (String line : contact) {
                left.addElement(new Paragraph(line, SMALL));
            }
            head.addCell(left);
            PdfPCell right = plain();
            Paragraph t = new Paragraph("STATEMENT OF ACCOUNT", TITLE);
            t.setAlignment(Element.ALIGN_RIGHT);
            right.addElement(t);
            right.addElement(fact(ar ? "Customer statement" : "Supplier statement", ""));
            right.addElement(fact("Statement date", day(st.get("statementDate"), zone)));
            right.addElement(fact("Period", period(st)));
            if (!currency.isBlank()) {
                right.addElement(fact("Currency", currency));
            }
            head.addCell(right);
            pdf.add(head);
            pdf.add(rule(ACCENT, 1.2f, 8));

            // partner block + summary box
            PdfPTable mid = new PdfPTable(new float[] {1.25f, 1f});
            mid.setWidthPercentage(100);
            PdfPCell who = plain();
            who.addElement(new Paragraph(ar ? "STATEMENT FOR" : "SUPPLIER", SMALL));
            who.addElement(new Paragraph(String.valueOf(partner.get("name")), FontFactory.getFont(
                    FontFactory.HELVETICA_BOLD, 10.5f)));
            addLine(who, "Account ", partner.get("code"));
            addLine(who, "", partner.get("address"));
            addLine(who, "Tel: ", partner.get("phone"));
            addLine(who, "", partner.get("email"));
            addLine(who, "TIN: ", partner.get("taxNumber"));
            mid.addCell(who);
            PdfPTable sum = new PdfPTable(new float[] {1.1f, 1.2f});
            sum.setWidthPercentage(100);
            BigDecimal debits = dec(st.get("totalDebit"));
            BigDecimal credits = dec(st.get("totalCredit"));
            summary(sum, "Balance brought forward", money(st.get("openingBalance")), false);
            summary(sum, ar ? "Invoiced and charged" : "Billed by supplier", money(ar ? debits : credits), false);
            summary(sum, ar ? "Payments and credits" : "Paid and debited", money(ar ? credits : debits), false);
            Map<String, Object> deposits = (Map<String, Object>) st.get("deposits");
            boolean showDeposits = deposits != null && hasDeposits(deposits);
            if (showDeposits) {
                summary(sum, "Closing balance", money(st.get("closingBalance")), false);
                summary(sum, "Less deposits held", money(deposits.get("closingBalance")), false);
                summary(sum, "Net amount due", cur(currency) + money(st.get("netBalance")), true);
            } else {
                summary(sum, ar ? "Amount due" : "Balance we owe", cur(currency) + money(st.get("closingBalance")),
                        true);
            }
            PdfPCell box = plain();
            box.addElement(sum);
            mid.addCell(box);
            pdf.add(mid);
            pdf.add(spacer(8));

            // transactions
            PdfPTable lines = table(new float[] {1.05f, 0.85f, 1.4f, 2.55f, 1.3f, 1.3f, 1.4f});
            header(lines, 4, "Date", "Type", "Reference", "Description", "Debit", "Credit", "Balance");
            PdfPCell bf = cell("Balance brought forward", BOLD, Element.ALIGN_LEFT, SHADE);
            bf.setColspan(6);
            lines.addCell(bf);
            lines.addCell(cell(money(st.get("openingBalance")), BOLD, Element.ALIGN_RIGHT, SHADE));
            if (st.get("oldBalances") instanceof Map<?, ?> old) {
                for (Map<String, Object> l : (List<Map<String, Object>>) old.get("lines")) {
                    ofWhich(lines, oldInvoice(l, ar, zone), l.get("amount"));
                }
            }
            List<Map<String, Object>> rows = (List<Map<String, Object>>) st.get("lines");
            for (Map<String, Object> l : rows) {
                lines.addCell(cell(day(l.get("date"), zone), BODY, Element.ALIGN_LEFT, null));
                lines.addCell(cell(label(l.get("type")), BODY, Element.ALIGN_LEFT, null));
                lines.addCell(cell(str(l.get("reference")), BODY, Element.ALIGN_LEFT, null));
                lines.addCell(cell(str(l.get("description")), BODY, Element.ALIGN_LEFT, null));
                lines.addCell(cell(blankZero(l.get("debit")), BODY, Element.ALIGN_RIGHT, null));
                lines.addCell(cell(blankZero(l.get("credit")), BODY, Element.ALIGN_RIGHT, null));
                lines.addCell(cell(money(l.get("balance")), BODY, Element.ALIGN_RIGHT, null));
            }
            if (rows.isEmpty()) {
                PdfPCell none = cell("No transactions in this period.", SMALL, Element.ALIGN_LEFT, null);
                none.setColspan(7);
                lines.addCell(none);
            }
            PdfPCell tot = cell("Totals for the period", BOLD, Element.ALIGN_LEFT, SHADE);
            tot.setColspan(4);
            lines.addCell(tot);
            lines.addCell(cell(money(debits), BOLD, Element.ALIGN_RIGHT, SHADE));
            lines.addCell(cell(money(credits), BOLD, Element.ALIGN_RIGHT, SHADE));
            lines.addCell(cell(money(st.get("closingBalance")), BOLD, Element.ALIGN_RIGHT, SHADE));
            pdf.add(lines);
            Paragraph closing = new Paragraph("Closing balance: " + money(st.get("closingBalance")),
                    FontFactory.getFont(FontFactory.HELVETICA_BOLD, 10.5f, ACCENT));
            closing.setAlignment(Element.ALIGN_RIGHT);
            closing.setSpacingBefore(4);
            pdf.add(closing);

            if (showDeposits) {
                pdf.add(section("Advances / deposits held on account"));
                PdfPTable dt = table(new float[] {1.05f, 1.25f, 3.5f, 1.2f, 1.2f, 1.3f});
                header(dt, 3, "Date", "Deposit", "Description", "Received", "Used", "Held");
                PdfPCell start = cell("Held at start of period", BOLD, Element.ALIGN_LEFT, SHADE);
                start.setColspan(5);
                dt.addCell(start);
                dt.addCell(cell(money(deposits.get("openingBalance")), BOLD, Element.ALIGN_RIGHT, SHADE));
                if (deposits.get("oldBalances") instanceof List<?> advances) {
                    for (Map<String, Object> l : (List<Map<String, Object>>) advances) {
                        ofWhich(dt, l.get("reference") + ", " + l.get("description"), l.get("amount"));
                    }
                }
                for (Map<String, Object> l : (List<Map<String, Object>>) deposits.get("lines")) {
                    dt.addCell(cell(day(l.get("date"), zone), BODY, Element.ALIGN_LEFT, null));
                    dt.addCell(cell(str(l.get("reference")), BODY, Element.ALIGN_LEFT, null));
                    dt.addCell(cell(str(l.get("description")), BODY, Element.ALIGN_LEFT, null));
                    dt.addCell(cell(blankZero(l.get("received")), BODY, Element.ALIGN_RIGHT, null));
                    dt.addCell(cell(blankZero(l.get("used")), BODY, Element.ALIGN_RIGHT, null));
                    dt.addCell(cell(money(l.get("balance")), BODY, Element.ALIGN_RIGHT, null));
                }
                pdf.add(dt);
                Paragraph held = new Paragraph("Deposits held: " + money(deposits.get("closingBalance")), BOLD);
                held.setAlignment(Element.ALIGN_RIGHT);
                held.setSpacingBefore(4);
                pdf.add(held);
                Paragraph net = new Paragraph("Net amount due after deposits: " + money(st.get("netBalance")),
                        FontFactory.getFont(FontFactory.HELVETICA_BOLD, 10.5f, ACCENT));
                net.setAlignment(Element.ALIGN_RIGHT);
                pdf.add(net);
            }

            Map<String, Object> aging = (Map<String, Object>) st.get("aging");
            List<Map<String, Object>> docs = (List<Map<String, Object>>) aging.get("documents");
            if (!docs.isEmpty()) {
                pdf.add(section(ar ? "Open invoices" : "Open bills and unbilled receipts"));
                PdfPTable ot = table(new float[] {1.6f, 1.1f, 1.1f, 1f, 1.3f, 1.3f});
                header(ot, 3, "Document", "Issued", "Due", "Days overdue", "Amount", "Open");
                for (Map<String, Object> d : docs) {
                    long late = d.get("daysOverdue") instanceof Number n ? n.longValue() : 0;
                    // a balance from other books: the number and date the partner knows, not those of the entry here
                    ot.addCell(cell(d.get("oldNumber") == null ? str(d.get("documentNumber")) : d.get("oldNumber")
                            + " (" + d.get("documentNumber") + ")", BODY, Element.ALIGN_LEFT, null));
                    ot.addCell(cell(day(d.get(d.get("oldDate") == null ? "issueDate" : "oldDate"), zone), BODY,
                            Element.ALIGN_LEFT, null));
                    ot.addCell(cell(day(d.get("dueDate"), zone), BODY, Element.ALIGN_LEFT, null));
                    ot.addCell(cell(late > 0 ? String.valueOf(late) : "-", late > 0 ? LATE_FONT : BODY,
                            Element.ALIGN_RIGHT, null));
                    ot.addCell(cell(money(d.get("total")), BODY, Element.ALIGN_RIGHT, null));
                    ot.addCell(cell(money(d.get("residual")), BOLD, Element.ALIGN_RIGHT, null));
                }
                pdf.add(ot);
            }

            pdf.add(section("Aging of open items"));
            Map<String, Object> buckets = (Map<String, Object>) aging.get("buckets");
            boolean unapplied = dec(aging.get("unapplied")).signum() != 0;
            PdfPTable at = table(unapplied ? new float[] {1, 1, 1, 1, 1, 1.15f, 1.2f} : new float[] {1, 1, 1, 1, 1,
                1.2f});
            if (unapplied) {
                header(at, 0, "Current", "1-30 days", "31-60 days", "61-90 days", "90+ days", "Unapplied", "Total open");
            } else {
                header(at, 0, "Current", "1-30 days", "31-60 days", "61-90 days", "90+ days", "Total open");
            }
            for (String k : List.of("current", "d1_30", "d31_60", "d61_90", "d90_plus")) {
                at.addCell(cell(money(buckets.get(k)), BODY, Element.ALIGN_RIGHT, null));
            }
            if (unapplied) {
                at.addCell(cell("-" + money(aging.get("unapplied")), BODY, Element.ALIGN_RIGHT, null));
            }
            at.addCell(cell(money(aging.get("totalOpen")), BOLD, Element.ALIGN_RIGHT, SHADE));
            pdf.add(at);

            Paragraph note = new Paragraph(ar
                    ? "Please check this statement and tell us within 14 days of any difference. Payments made after"
                            + " the statement date may not be shown."
                    : "This is your account with us as recorded in our books. Please send us any invoice or credit"
                            + " note that is not shown here.", SMALL);
            note.setSpacingBefore(12);
            pdf.add(note);
            pdf.close();
        } catch (DocumentException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ formatting

    static String money(Object v) {
        BigDecimal d = dec(v);
        DecimalFormat f = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));
        return (d.signum() < 0 ? "-" : "") + f.format(d.abs());
    }

    private static String cur(String currency) {
        return currency == null || currency.isBlank() ? "" : currency + " ";
    }

    private static BigDecimal dec(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        if (v instanceof BigDecimal b) {
            return b;
        }
        try {
            return new BigDecimal(String.valueOf(v));
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    /** A row under an opening balance: a part of it, with its amount in small print so that nobody adds it up again. */
    private static void ofWhich(PdfPTable t, String what, Object amount) {
        PdfPCell c = cell("of which " + what, SMALL, Element.ALIGN_LEFT, null);
        c.setColspan(t.getNumberOfColumns() - 1);
        t.addCell(c);
        t.addCell(cell(money(amount), SMALL, Element.ALIGN_RIGHT, null));
    }

    private static String oldInvoice(Map<String, Object> l, boolean ar, ZoneId zone) {
        String what = l.get("oldNumber") == null ? "old balance " + str(l.get("reference"))
                : (ar ? "old invoice " : "old bill ") + l.get("oldNumber");
        return what + (l.get("oldDate") == null ? "" : " of " + day(l.get("oldDate"), zone))
                + (l.get("dueDate") == null ? "" : ", due " + day(l.get("dueDate"), zone));
    }

    private static String blankZero(Object v) {
        return dec(v).signum() == 0 ? "" : money(v);
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String day(Object v, ZoneId zone) {
        if (v instanceof Instant i) {
            return DAY.format(BusinessZone.day(i, zone));
        }
        if (v instanceof LocalDate d) {
            return DAY.format(d);
        }
        if (v instanceof String s && s.length() >= 10) {
            try {
                return DAY.format(BusinessZone.date(s));
            } catch (RuntimeException e) {
                return s;
            }
        }
        return "";
    }

    private static String period(Map<String, Object> st) {
        Object from = st.get("from");
        Object to = st.get("to");
        String f = from == null ? "Beginning" : day(from, ZoneId.of("UTC"));
        String t = to == null ? "Today" : day(to, ZoneId.of("UTC"));
        return f + " – " + t;
    }

    private static String label(Object type) {
        String s = str(type).replace('_', ' ');
        return s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static boolean hasDeposits(Map<String, Object> deposits) {
        return !((List<?>) deposits.get("lines")).isEmpty() || dec(deposits.get("openingBalance")).signum() != 0
                || dec(deposits.get("closingBalance")).signum() != 0;
    }

    // ------------------------------------------------------------------ building blocks

    private static PdfPCell plain() {
        PdfPCell c = new PdfPCell();
        c.setBorder(Rectangle.NO_BORDER);
        c.setPadding(0);
        return c;
    }

    private static Paragraph fact(String label, String value) {
        Paragraph p = new Paragraph();
        p.add(new Phrase(label + (value.isEmpty() ? "" : ": "), SMALL));
        p.add(new Phrase(value, BOLD));
        p.setAlignment(Element.ALIGN_RIGHT);
        return p;
    }

    private static void addLine(PdfPCell c, String prefix, Object value) {
        if (value != null && !String.valueOf(value).isBlank()) {
            c.addElement(new Paragraph(prefix + String.valueOf(value).trim(), BODY));
        }
    }

    private static void summary(PdfPTable t, String label, String value, boolean grand) {
        Font lf = grand ? FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9.5f, Color.WHITE) : SMALL;
        Font vf = grand ? lf : BODY;
        PdfPCell a = new PdfPCell(new Phrase(label, lf));
        PdfPCell b = new PdfPCell(new Phrase(value, vf));
        b.setHorizontalAlignment(Element.ALIGN_RIGHT);
        for (PdfPCell c : List.of(a, b)) {
            c.setBorder(grand ? Rectangle.NO_BORDER : Rectangle.BOTTOM);
            c.setBorderColor(RULE);
            c.setPadding(grand ? 6 : 3.5f);
            if (grand) {
                c.setBackgroundColor(ACCENT);
            }
            t.addCell(c);
        }
    }

    private static PdfPTable table(float[] widths) {
        PdfPTable t = new PdfPTable(widths);
        t.setWidthPercentage(100);
        t.setHeaderRows(1);
        return t;
    }

    /** Column labels; columns from {@code rightFrom} on hold amounts and align right. */
    private static void header(PdfPTable t, int rightFrom, String... labels) {
        for (int i = 0; i < labels.length; i++) {
            PdfPCell c = new PdfPCell(new Phrase(labels[i], HEAD));
            c.setBackgroundColor(ACCENT);
            c.setBorderColor(ACCENT);
            c.setPadding(4);
            c.setHorizontalAlignment(i >= rightFrom ? Element.ALIGN_RIGHT : Element.ALIGN_LEFT);
            t.addCell(c);
        }
    }

    private static PdfPCell cell(String text, Font font, int align, Color bg) {
        PdfPCell c = new PdfPCell(new Phrase(text, font));
        c.setHorizontalAlignment(align);
        c.setPadding(3.5f);
        c.setBorder(Rectangle.BOTTOM);
        c.setBorderColor(RULE);
        if (bg != null) {
            c.setBackgroundColor(bg);
        }
        return c;
    }

    private static Paragraph section(String title) {
        Paragraph p = new Paragraph(title, FontFactory.getFont(FontFactory.HELVETICA_BOLD, 9.5f, ACCENT));
        p.setSpacingBefore(12);
        p.setSpacingAfter(4);
        return p;
    }

    private static Paragraph spacer(float h) {
        Paragraph p = new Paragraph(" ", SMALL);
        p.setLeading(h);
        return p;
    }

    private static Paragraph rule(Color color, float width, float after) {
        PdfPTable line = new PdfPTable(1);
        line.setWidthPercentage(100);
        PdfPCell c = new PdfPCell(new Phrase(" "));
        c.setBorder(Rectangle.BOTTOM);
        c.setBorderColor(color);
        c.setBorderWidth(width);
        c.setFixedHeight(6);
        line.addCell(c);
        Paragraph p = new Paragraph();
        p.add(line);
        p.setSpacingAfter(after);
        return p;
    }

    /** Accent band at the top of every page; footer text and page number at the bottom. */
    private static final class Frame extends PdfPageEventHelper {
        private final String text;

        Frame(String text) {
            this.text = text;
        }

        @Override
        public void onEndPage(PdfWriter writer, Document document) {
            Rectangle page = document.getPageSize();
            var cb = writer.getDirectContentUnder();
            cb.saveState();
            cb.setColorFill(ACCENT);
            cb.rectangle(0, page.getHeight() - 6, page.getWidth(), 6);
            cb.fill();
            cb.restoreState();
            float y = document.bottom() - 18;
            ColumnText.showTextAligned(writer.getDirectContent(), Element.ALIGN_LEFT, new Phrase(text, SMALL),
                    document.left(), y, 0);
            ColumnText.showTextAligned(writer.getDirectContent(), Element.ALIGN_RIGHT,
                    new Phrase("Page " + writer.getPageNumber(), SMALL), document.right(), y, 0);
        }
    }
}
