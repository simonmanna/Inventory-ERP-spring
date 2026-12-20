package com.inventoryerp.reporting.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.reporting.application.ReportEngine.Header;
import com.inventoryerp.reporting.application.ReportEngine.ReportResult;
import com.inventoryerp.reporting.spi.ReportBody;
import com.inventoryerp.shared.web.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openpdf.text.Document;
import org.openpdf.text.Element;
import org.openpdf.text.FontFactory;
import org.openpdf.text.PageSize;
import org.openpdf.text.Paragraph;
import org.openpdf.text.Phrase;
import org.openpdf.text.pdf.BaseFont;
import org.openpdf.text.pdf.PdfPCell;
import org.openpdf.text.pdf.PdfPTable;
import org.openpdf.text.pdf.PdfWriter;
import org.springframework.stereotype.Component;

/**
 * Renders any {@link ReportResult} as CSV, XLSX or PDF with the standard header (company, report, period, currency,
 * branches, generated at / by, run id). Negative amounts print in parentheses in PDF, as in a financial statement.
 */
@Component
public class ReportExporter {

    /** A rendered file. */
    public record Export(String filename, String contentType, byte[] content) {}

    public static final List<String> FORMATS = List.of("csv", "xlsx", "pdf");

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.ENGLISH);

    public Export render(ReportResult r, String format) {
        String base = r.header().reportId().replace('.', '-') + "-" + (r.header().asOf() != null ? r.header().asOf()
                : r.header().from() + "_" + r.header().to());
        return switch (format == null ? "" : format) {
            case "csv" -> new Export(base + ".csv", "text/csv; charset=utf-8", csv(r));
            case "xlsx" -> new Export(base + ".xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx(r));
            case "pdf" -> new Export(base + ".pdf", "application/pdf", pdf(r));
            default -> throw ApiException.badRequest("format must be one of: " + String.join(", ", FORMATS));
        };
    }

    static List<String> headerLines(Header h) {
        List<String> out = new ArrayList<>();
        out.add(h.company() == null ? "" : h.company());
        out.add(h.title());
        out.add((h.asOf() != null ? "As of " + h.asOf() : "Period " + h.from() + " to " + h.to()) + " · Amounts in "
                + h.currency() + (h.basis() == null ? "" : " · " + h.basis() + " basis · " + h.postingStatus() + " entries"));
        if (h.branches() != null) {
            out.add("Branches: " + (h.branches().isEmpty() ? "All" : String.join(", ", h.branches())));
        }
        out.add("Generated " + STAMP.format(h.generatedAt().atZone(BusinessZone.get())) + (h.generatedBy() == null ? "" : " by "
                + h.generatedBy()) + " · Run " + h.runId());
        return out;
    }

    /** A count has no empty decimals, "160" and not "160.00", as on the screen; an amount always has two. */
    private static String pattern(ReportBody.Column c, BigDecimal v) {
        return !"number".equals(c.type()) ? "#,##0.00" : v.stripTrailingZeros().scale() <= 0 ? "#,##0" : "#,##0.####";
    }

    private static boolean percent(ReportBody.Row row, ReportBody.Column c) {
        return "percent".equals(c.type()) || "percent".equals(row.values().get("_format"));
    }

    private static Object cell(ReportBody.Row row, ReportBody.Column c) {
        Object v = row.values().get(c.key());
        if ("label".equals(c.key()) && v != null && row.depth() > 0) {
            return "  ".repeat(row.depth()) + v;
        }
        return v;
    }

    // ---------------------------------------------------------------- CSV

    byte[] csv(ReportResult r) {
        StringBuilder out = new StringBuilder();
        for (String l : headerLines(r.header())) {
            out.append(field(l)).append('\n');
        }
        out.append('\n');
        out.append(String.join(",", r.columns().stream().map(c -> field(c.label())).toList())).append('\n');
        for (ReportBody.Row row : r.rows()) {
            List<String> cells = new ArrayList<>();
            for (ReportBody.Column c : r.columns()) {
                Object v = cell(row, c);
                cells.add(field(v instanceof BigDecimal b ? b.toPlainString() : v == null ? "" : v instanceof String s
                        ? typed(s) : v.toString()));
            }
            out.append(String.join(",", cells)).append('\n');
        }
        return ("﻿" + out).getBytes(StandardCharsets.UTF_8);
    }

    /** What somebody typed stays text: a spreadsheet calculates a cell that begins like a formula. */
    private static String typed(String s) {
        return !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 ? "'" + s : s;
    }

    private static String field(String s) {
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    // ---------------------------------------------------------------- XLSX

    byte[] xlsx(ReportResult r) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet(safeSheet(r.header().title()));
            Font bold = wb.createFont();
            bold.setBold(true);
            CellStyle title = wb.createCellStyle();
            Font big = wb.createFont();
            big.setBold(true);
            big.setFontHeightInPoints((short) 14);
            title.setFont(big);
            CellStyle head = wb.createCellStyle();
            head.setFont(bold);
            Map<String, CellStyle> figures = new HashMap<>();
            CellStyle textBold = wb.createCellStyle();
            textBold.setFont(bold);
            CellStyle pct = wb.createCellStyle();
            pct.setDataFormat(wb.createDataFormat().getFormat("0.00\"%\""));

            int rowNo = 0;
            List<String> lines = headerLines(r.header());
            for (int i = 0; i < lines.size(); i++) {
                Cell c = sheet.createRow(rowNo++).createCell(0);
                c.setCellValue(lines.get(i));
                if (i <= 1) {
                    c.setCellStyle(title);
                }
            }
            rowNo++;
            Row hr = sheet.createRow(rowNo++);
            for (int i = 0; i < r.columns().size(); i++) {
                Cell c = hr.createCell(i);
                c.setCellValue(r.columns().get(i).label());
                c.setCellStyle(head);
            }
            sheet.createFreezePane(0, rowNo);
            for (ReportBody.Row row : r.rows()) {
                Row xr = sheet.createRow(rowNo++);
                for (int i = 0; i < r.columns().size(); i++) {
                    ReportBody.Column col = r.columns().get(i);
                    Object v = cell(row, col);
                    Cell c = xr.createCell(i);
                    if (v instanceof BigDecimal b) {
                        c.setCellValue(b.doubleValue());
                        String plain = pattern(col, b);
                        c.setCellStyle(percent(row, col) ? pct : figures.computeIfAbsent(plain + row.bold(), k -> {
                            CellStyle style = wb.createCellStyle();
                            style.setDataFormat(wb.createDataFormat().getFormat(plain + ";(" + plain + ")"));
                            if (row.bold()) {
                                style.setFont(bold);
                            }
                            return style;
                        }));
                    } else if (v instanceof Number n) {
                        c.setCellValue(n.doubleValue());
                    } else if (v != null) {
                        c.setCellValue(v.toString());
                        if (row.bold()) {
                            c.setCellStyle(textBold);
                        }
                    }
                }
            }
            for (int i = 0; i < r.columns().size(); i++) {
                sheet.setColumnWidth(i, (i == 0 ? 50 : "note".equals(r.columns().get(i).type()) ? 60 : 18) * 256);
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String safeSheet(String s) {
        String clean = s.replaceAll("[\\\\/?*\\[\\]:]", " ");
        return clean.length() > 31 ? clean.substring(0, 31) : clean;
    }

    // ---------------------------------------------------------------- PDF

    private static final float SIZE = 8;

    /** What a cell needs beside its text, in points. */
    private static final float PADDING = 6;

    /** A longer word of a text, such as an address, may still be broken. */
    private static final float LONGEST_WORD = 90;

    private static String printed(ReportBody.Row row, ReportBody.Column c) {
        Object v = cell(row, c);
        if (!(v instanceof BigDecimal b)) {
            return v == null ? "" : v.toString();
        }
        if (percent(row, c)) {
            return format("#,##0.00", b) + "%";
        }
        String n = format(pattern(c, b), b.abs());
        return b.signum() < 0 ? "(" + n + ")" : n;
    }

    private static String format(String pattern, BigDecimal v) {
        return new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(Locale.ENGLISH)).format(v);
    }

    private static float[] widths(ReportResult r, float total) {
        List<ReportBody.Column> columns = r.columns();
        BaseFont bold = FontFactory.getFont(FontFactory.HELVETICA_BOLD, SIZE).getCalculatedBaseFont(false);
        float[] usual = new float[columns.size()];
        float[] needed = new float[columns.size()];
        float[] figures = new float[columns.size()];
        for (int i = 0; i < usual.length; i++) {
            ReportBody.Column c = columns.get(i);
            usual[i] = !c.isText() ? 1.2f : i == 0 || "note".equals(c.type()) ? 3f : 1.6f;
            needed[i] = longestWord(bold, c.label());
            for (ReportBody.Row row : r.rows()) {
                String text = printed(row, c);
                needed[i] = Math.max(needed[i], c.isText() ? Math.min(LONGEST_WORD, longestWord(bold, text)) : bold
                        .getWidthPoint(text, SIZE) + PADDING);
            }
            figures[i] = c.isText() ? 0 : needed[i];
        }
        float[] all = widths(total, usual, needed);
        return all == usual ? widths(total, usual, figures) : all;
    }

    private static float longestWord(BaseFont font, String text) {
        float out = 0;
        for (String word : text.split("\\s+")) {
            out = Math.max(out, font.getWidthPoint(word, SIZE) + PADDING);
        }
        return out;
    }

    /**
     * Every column keeps its usual share as long as nothing in it has to be broken. Otherwise it gets what it needs, and the
     * others divide the rest.
     *
     * @return {@code usual} itself when there is no room for everything that is needed
     */
    static float[] widths(float total, float[] usual, float[] needed) {
        float sum = 0;
        for (float n : needed) {
            sum += n;
        }
        if (sum >= total) {
            return usual;
        }
        float[] out = new float[usual.length];
        boolean[] fixed = new boolean[usual.length];
        for (boolean again = true; again;) {
            float left = total;
            float shares = 0;
            for (int i = 0; i < out.length; i++) {
                left -= fixed[i] ? needed[i] : 0;
                shares += fixed[i] ? 0 : usual[i];
            }
            again = false;
            for (int i = 0; i < out.length; i++) {
                if (!fixed[i]) {
                    out[i] = left * usual[i] / shares;
                    if (out[i] < needed[i]) {
                        out[i] = needed[i];
                        fixed[i] = true;
                        again = true;
                    }
                }
            }
        }
        return out;
    }

    byte[] pdf(ReportResult r) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean wide = r.columns().size() > 5;
        Document doc = new Document(wide ? PageSize.A4.rotate() : PageSize.A4, 30, 30, 30, 30);
        PdfWriter.getInstance(doc, out);
        doc.open();
        List<String> lines = headerLines(r.header());
        doc.add(new Paragraph(lines.get(0), FontFactory.getFont(FontFactory.HELVETICA_BOLD, 14)));
        doc.add(new Paragraph(lines.get(1), FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12)));
        for (String l : lines.subList(2, lines.size())) {
            doc.add(new Paragraph(l, FontFactory.getFont(FontFactory.HELVETICA, 8)));
        }
        doc.add(new Paragraph(" "));
        PdfPTable table = new PdfPTable(r.columns().size());
        table.setWidthPercentage(100);
        table.setWidths(widths(r, doc.right() - doc.left()));
        table.setHeaderRows(1);
        var headFont = FontFactory.getFont(FontFactory.HELVETICA_BOLD, SIZE);
        var bodyFont = FontFactory.getFont(FontFactory.HELVETICA, SIZE);
        var boldFont = FontFactory.getFont(FontFactory.HELVETICA_BOLD, SIZE);
        for (ReportBody.Column c : r.columns()) {
            PdfPCell cell = new PdfPCell(new Phrase(c.label(), headFont));
            cell.setHorizontalAlignment(c.isText() ? Element.ALIGN_LEFT : Element.ALIGN_RIGHT);
            table.addCell(cell);
        }
        for (ReportBody.Row row : r.rows()) {
            for (ReportBody.Column c : r.columns()) {
                PdfPCell cell = new PdfPCell(new Phrase(printed(row, c), row.bold() ? boldFont : bodyFont));
                cell.setHorizontalAlignment(c.isText() || "date".equals(c.type()) ? Element.ALIGN_LEFT
                        : Element.ALIGN_RIGHT);
                cell.setBorder(row.bold() ? PdfPCell.TOP : PdfPCell.NO_BORDER);
                table.addCell(cell);
            }
        }
        doc.add(table);
        if (!r.checks().isEmpty()) {
            doc.add(new Paragraph(" "));
            for (ReportBody.Check c : r.checks()) {
                doc.add(new Paragraph((c.ok() ? "[OK] " : "[FAIL] ") + c.label() + (c.detail() == null ? "" : " — "
                        + c.detail()), FontFactory.getFont(FontFactory.HELVETICA, 7)));
            }
        }
        doc.close();
        return out.toByteArray();
    }
}
