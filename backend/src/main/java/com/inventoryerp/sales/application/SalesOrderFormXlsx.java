package com.inventoryerp.sales.application;

import com.inventoryerp.core.application.ProductSizingService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.ClientAnchor;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFFormulaEvaluator;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/**
 * A sales order as the printable "SALES ORDER FORM" workbook, in the layout of the former cash sales form
 * ({@code reference/excel-file/cash-sale.xlsx}): company logo and name, date band, A. customer details, C. order items
 * with live line / order total formulas, tax and the order total.
 */
final class SalesOrderFormXlsx {

    /** The order header the form prints. */
    record Header(String company, byte[] logo, LocalDate date, String customer, String branch, String number,
            String customerRef, String salesperson, String currency, BigDecimal subtotal, BigDecimal tax,
            BigDecimal total) {}

    private static final String ORANGE = "F79646";
    private static final String ORANGE_DARK = "E26B0A";
    private static final String ORANGE_LIGHT = "FCD5B4";
    private static final String ORANGE_MID = "FABF8F";
    private static final String HEADER_FILL = "F2E1D9";
    private static final String GOLD = "D9A641";
    private static final String YELLOW = "FFFF00";
    private static final String GRID = "D9D9D9";
    private static final String NAVY = "1F3B57";
    private static final String MONEY = "#,##0.00";
    private static final String QTY = "#,##0.###";

    private SalesOrderFormXlsx() {}

    static byte[] render(Header h, List<Map<String, Object>> lines) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Styles st = new Styles(wb);
            XSSFSheet sh = wb.createSheet("Sales Order");
            double[] widths = {18.66, 25, 22.22, 14.22, 23.44, 21.22, 16.44, 17.44};
            for (int i = 0; i < widths.length; i++) {
                sh.setColumnWidth(i, (int) Math.round(widths[i] * 256));
            }

            band(sh, 2, text(h.company()).toUpperCase(), st.title);
            sh.getRow(2).setHeightInPoints(20);
            band(sh, 3, "SALES ORDER  FORM", st.subtitle);
            band(sh, 4, "Amounts and order total calculate automatically.", st.note);

            Row dr = row(sh, 6);
            fill(dr, 0, 2, st.dateLabel);
            dr.getCell(0).setCellValue("DATE");
            sh.addMergedRegion(new CellRangeAddress(6, 6, 0, 2));
            fill(dr, 4, 7, st.dateValue);
            if (h.date() != null) {
                dr.getCell(4).setCellValue(h.date());
            }
            sh.addMergedRegion(new CellRangeAddress(6, 6, 4, 7));

            band(sh, 9, "A. CUSTOMER DETAILS", st.section);
            int r = 10;
            detail(sh, r++, "Customer Name", h.customer(), st);
            detail(sh, r++, "SALES BRANCH", text(h.branch()).toUpperCase(), st);
            detail(sh, r++, "ORDER NUMBER", h.number(), st);
            if (!text(h.customerRef()).isEmpty()) {
                detail(sh, r++, "CUSTOMER PO", h.customerRef(), st);
            }
            if (!text(h.salesperson()).isEmpty()) {
                detail(sh, r++, "SALESPERSON", h.salesperson(), st);
            }
            if (!text(h.currency()).isEmpty()) {
                detail(sh, r++, "CURRENCY", h.currency(), st);
            }

            r++;
            band(sh, r++, "C. ORDER ITEMS", st.section);
            Row hr = row(sh, r++);
            String[] heads = {"Product", "Specification / Grade", "Unit", "Quantity", "Unit Price", "Q. IN METERS",
                "Line Total"};
            for (int i = 0; i < heads.length; i++) {
                Cell c = hr.createCell(i);
                c.setCellValue(heads[i]);
                c.setCellStyle(st.colHead);
            }
            hr.createCell(7).setCellStyle(st.boldGrid);

            int first = r;
            BigDecimal linesTotal = BigDecimal.ZERO;
            for (Map<String, Object> l : lines) {
                Row x = row(sh, r);
                String product = text(l.get("productName"));
                if (product.isEmpty()) {
                    product = text(l.get("description"));
                }
                String spec = first(l.get("variantName"), product.equals(text(l.get("description"))) ? null
                        : l.get("description"));
                // ADR-S066: pieces and dimensions of a line sold by size
                String size = ProductSizingService.label(ProductSizingService.Sizing.stored(l),
                        l.get("sizingUnit") == null ? null : String.valueOf(l.get("sizingUnit")));
                if (size != null) {
                    spec = spec.isBlank() ? size : spec + " — " + size;
                }
                put(x, 0, product, st.product);
                put(x, 1, spec, st.grid);
                put(x, 2, text(l.get("uomCode")), st.grid);
                num(x, 3, l.get("quantity"), st.qty);
                num(x, 4, l.get("unitPrice"), st.money);
                num(x, 5, l.get("quantity"), st.qty);
                BigDecimal qty = dec(l.get("quantity"));
                BigDecimal price = dec(l.get("unitPrice"));
                BigDecimal disc = dec(l.get("discountPercent"));
                BigDecimal stored = l.get("lineSubtotal") == null ? null : dec(l.get("lineSubtotal"));
                BigDecimal computed = qty.multiply(price).multiply(BigDecimal.ONE.subtract(disc.movePointLeft(2)))
                        .setScale(2, RoundingMode.HALF_UP);
                Cell total = x.createCell(6);
                // a live formula while it gives the stored line amount; otherwise (tax-inclusive prices, rounding)
                // the stored amount, so the form always adds up to the order
                if (stored == null || stored.setScale(2, RoundingMode.HALF_UP).compareTo(computed) == 0) {
                    String ref = String.valueOf(r + 1);
                    total.setCellFormula(disc.signum() == 0 ? "D" + ref + "*E" + ref
                            : "D" + ref + "*E" + ref + "*(1-" + disc.toPlainString() + "/100)");
                    linesTotal = linesTotal.add(computed);
                } else {
                    total.setCellValue(stored.doubleValue());
                    linesTotal = linesTotal.add(stored);
                }
                total.setCellStyle(st.money);
                x.createCell(7).setCellStyle(st.grid);
                r++;
            }
            if (r == first) {
                fill(row(sh, r), 0, 7, st.grid);
                r++;
            }
            int last = r - 1;

            Row tr = row(sh, r);
            tr.setHeightInPoints(33);
            fill(tr, 0, 3, st.grid);
            fill(tr, 4, 5, st.totalLabel);
            tr.getCell(4).setCellValue("ORDER TOTAL");
            Cell sum = tr.createCell(6);
            sum.setCellFormula("SUM(G" + (first + 1) + ":G" + (last + 1) + ")");
            sum.setCellStyle(st.totalValue);
            tr.createCell(7).setCellStyle(st.totalValue);
            int totalRow = r + 1;
            r++;

            // an order-level discount the lines do not carry
            BigDecimal adjust = h.subtotal() == null ? BigDecimal.ZERO
                    : h.subtotal().setScale(2, RoundingMode.HALF_UP).subtract(linesTotal);
            int adjustRow = 0;
            if (adjust.signum() != 0) {
                Row ar = row(sh, r);
                ar.createCell(4).setCellValue("ORDER DISCOUNT");
                Cell c = ar.createCell(6);
                c.setCellValue(adjust.doubleValue());
                c.setCellStyle(st.plainMoney);
                adjustRow = r + 1;
                r++;
            }

            Row tax = row(sh, r);
            BigDecimal taxTotal = h.tax() == null ? BigDecimal.ZERO : h.tax();
            tax.createCell(4).setCellValue("TAX");
            tax.createCell(6).setCellValue(taxTotal.doubleValue());
            tax.getCell(6).setCellStyle(st.plainMoney);
            int taxRow = r + 1;

            Row fr = row(sh, r + 2);
            fr.setHeightInPoints(18);
            fill(fr, 4, 5, st.finalLabel);
            fr.getCell(4).setCellValue("TOTAL" + (text(h.currency()).isEmpty() ? "" : " (" + h.currency() + ")"));
            Cell fin = fr.createCell(6);
            fin.setCellFormula("G" + totalRow + (adjustRow > 0 ? "+G" + adjustRow : "") + "+G" + taxRow);
            fin.setCellStyle(st.finalValue);

            if (h.logo() != null) {
                addLogo(wb, sh, h.logo());
            }
            sh.getPrintSetup().setLandscape(false);
            sh.getPrintSetup().setScale((short) 62);
            sh.setFitToPage(false);
            wb.setPrintArea(0, 0, 7, 0, r + 3);
            XSSFFormulaEvaluator.evaluateAllFormulaCells(wb);
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Could not render the sales order form", e);
        }
    }

    private static void addLogo(XSSFWorkbook wb, XSSFSheet sh, byte[] logo) {
        int type = logo.length > 3 && (logo[0] & 0xFF) == 0xFF && (logo[1] & 0xFF) == 0xD8 ? Workbook.PICTURE_TYPE_JPEG
                : logo.length > 3 && (logo[0] & 0xFF) == 0x89 && logo[1] == 'P' ? Workbook.PICTURE_TYPE_PNG : -1;
        if (type < 0) {
            return; // only PNG / JPEG embed reliably in XLSX
        }
        int pic = wb.addPicture(logo, type);
        XSSFDrawing drawing = sh.createDrawingPatriarch();
        XSSFClientAnchor a = new XSSFClientAnchor(0, 76200, 1036320, 19882, 0, 1, 0, 6);
        a.setAnchorType(ClientAnchor.AnchorType.MOVE_DONT_RESIZE);
        drawing.createPicture(a, pic);
    }

    private static Row row(XSSFSheet sh, int r) {
        Row x = sh.getRow(r);
        return x == null ? sh.createRow(r) : x;
    }

    private static void band(XSSFSheet sh, int r, String value, XSSFCellStyle style) {
        Row x = row(sh, r);
        fill(x, 0, 7, style);
        x.getCell(0).setCellValue(value);
        sh.addMergedRegion(new CellRangeAddress(r, r, 0, 7));
    }

    private static void detail(XSSFSheet sh, int r, String label, String value, Styles st) {
        Row x = row(sh, r);
        put(x, 0, label, st.detailLabel);
        put(x, 1, value, st.detailValue);
        x.createCell(2).setCellStyle(st.detailValue);
        x.createCell(3).setCellStyle(st.boldShade);
        fill(x, 4, 7, st.detailBlank);
    }

    private static void fill(Row x, int from, int to, XSSFCellStyle style) {
        for (int i = from; i <= to; i++) {
            Cell c = x.getCell(i);
            (c == null ? x.createCell(i) : c).setCellStyle(style);
        }
    }

    private static void put(Row x, int col, String value, XSSFCellStyle style) {
        Cell c = x.createCell(col);
        if (value != null && !value.isEmpty()) {
            c.setCellValue(value);
        }
        c.setCellStyle(style);
    }

    private static void num(Row x, int col, Object value, XSSFCellStyle style) {
        Cell c = x.createCell(col);
        if (value != null) {
            c.setCellValue(dec(value).doubleValue());
        }
        c.setCellStyle(style);
    }

    static String text(Object v) {
        return v == null ? "" : v.toString().trim();
    }

    private static String first(Object a, Object b) {
        String x = text(a);
        return x.isEmpty() ? text(b) : x;
    }

    private static BigDecimal dec(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        if (v instanceof BigDecimal b) {
            return b;
        }
        try {
            return new BigDecimal(v.toString());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    /** The former cash sales form's cell styles (Calibri 11, light-grey grid, orange accent bands). */
    private static final class Styles {
        final XSSFCellStyle title;
        final XSSFCellStyle subtitle;
        final XSSFCellStyle note;
        final XSSFCellStyle dateLabel;
        final XSSFCellStyle dateValue;
        final XSSFCellStyle section;
        final XSSFCellStyle detailLabel;
        final XSSFCellStyle detailValue;
        final XSSFCellStyle detailBlank;
        final XSSFCellStyle boldShade;
        final XSSFCellStyle colHead;
        final XSSFCellStyle boldGrid;
        final XSSFCellStyle grid;
        final XSSFCellStyle product;
        final XSSFCellStyle qty;
        final XSSFCellStyle money;
        final XSSFCellStyle totalLabel;
        final XSSFCellStyle totalValue;
        final XSSFCellStyle plainMoney;
        final XSSFCellStyle finalLabel;
        final XSSFCellStyle finalValue;

        Styles(XSSFWorkbook wb) {
            XSSFFont regular = font(wb, false, false, 11, null);
            XSSFFont bold = font(wb, true, false, 11, null);
            XSSFFont white = font(wb, true, false, 11, "FFFFFF");
            short moneyFmt = wb.createDataFormat().getFormat(MONEY);
            short qtyFmt = wb.createDataFormat().getFormat(QTY);
            short dateFmt = wb.createDataFormat().getFormat("dd/mm/yyyy");

            title = style(wb, font(wb, true, false, 16, NAVY), null, true, HorizontalAlignment.CENTER);
            subtitle = style(wb, font(wb, true, false, 13, null), null, true, HorizontalAlignment.CENTER);
            note = style(wb, font(wb, false, true, 11, null), null, true, HorizontalAlignment.CENTER);
            dateLabel = style(wb, white, ORANGE_DARK, true, HorizontalAlignment.CENTER);
            dateValue = style(wb, white, ORANGE_DARK, true, HorizontalAlignment.CENTER);
            dateValue.setDataFormat(dateFmt);
            section = style(wb, white, ORANGE, true, HorizontalAlignment.CENTER);
            detailLabel = style(wb, bold, ORANGE_LIGHT, true, null);
            detailValue = style(wb, regular, ORANGE_LIGHT, true, null);
            detailBlank = style(wb, regular, ORANGE_LIGHT, true, HorizontalAlignment.CENTER);
            boldShade = style(wb, bold, "EEF3F6", true, null);
            colHead = style(wb, bold, HEADER_FILL, true, null);
            boldGrid = style(wb, bold, null, true, null);
            grid = style(wb, regular, null, true, null);
            product = style(wb, regular, ORANGE_LIGHT, true, null);
            qty = style(wb, regular, null, true, null);
            qty.setDataFormat(qtyFmt);
            money = style(wb, regular, null, true, null);
            money.setDataFormat(moneyFmt);
            totalLabel = style(wb, bold, GOLD, true, null);
            totalValue = style(wb, bold, ORANGE_MID, true, null);
            totalValue.setDataFormat(moneyFmt);
            plainMoney = style(wb, regular, null, false, null);
            plainMoney.setDataFormat(moneyFmt);
            XSSFFont big = font(wb, true, false, 14, null);
            finalLabel = style(wb, big, YELLOW, false, null);
            finalValue = style(wb, big, YELLOW, false, null);
            finalValue.setDataFormat(moneyFmt);
        }

        private static XSSFFont font(XSSFWorkbook wb, boolean bold, boolean italic, int size, String rgb) {
            XSSFFont f = wb.createFont();
            f.setFontName("Calibri");
            f.setFontHeightInPoints((short) size);
            f.setBold(bold);
            f.setItalic(italic);
            if (rgb != null) {
                f.setColor(color(rgb));
            }
            return f;
        }

        private static XSSFCellStyle style(XSSFWorkbook wb, XSSFFont font, String fillRgb, boolean border,
                HorizontalAlignment align) {
            XSSFCellStyle s = wb.createCellStyle();
            s.setFont(font);
            s.setWrapText(true);
            s.setVerticalAlignment(VerticalAlignment.CENTER);
            if (align != null) {
                s.setAlignment(align);
            }
            if (fillRgb != null) {
                s.setFillForegroundColor(color(fillRgb));
                s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            }
            if (border) {
                s.setBorderTop(BorderStyle.THIN);
                s.setBorderBottom(BorderStyle.THIN);
                s.setBorderLeft(BorderStyle.THIN);
                s.setBorderRight(BorderStyle.THIN);
                XSSFColor g = color(GRID);
                s.setTopBorderColor(g);
                s.setBottomBorderColor(g);
                s.setLeftBorderColor(g);
                s.setRightBorderColor(g);
            }
            return s;
        }

        private static XSSFColor color(String rgb) {
            int v = Integer.parseInt(rgb, 16);
            return new XSSFColor(new byte[] {(byte) (v >> 16), (byte) (v >> 8), (byte) v}, null);
        }
    }
}
