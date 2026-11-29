package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.kernel.common.BusinessZone;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer copies of a sales order: a PDF in the quotation layout (titled "SALES ORDER") and an Excel workbook with the
 * header facts and the lines. Only orders the caller can see are rendered; internal notes never appear.
 */
@Service
public class SalesOrderDocumentService {

    private final SalesOrderService orders;
    private final SalesSettingsService settings;
    private final SalesLetterhead letterhead;

    public SalesOrderDocumentService(SalesOrderService orders, SalesSettingsService settings,
            SalesLetterhead letterhead) {
        this.orders = orders;
        this.settings = settings;
        this.letterhead = letterhead;
    }

    /** The order number (for the download file name); 404 when the caller cannot see the order. */
    @Transactional(readOnly = true)
    public String number(String id) {
        return str(orders.require(id).get("number"));
    }

    /** Customer PDF of the order, in the quotation layout from Sales settings with the title "SALES ORDER". */
    @Transactional(readOnly = true)
    public byte[] pdf(String id) {
        Map<String, Object> o = orders.require(id);
        QuoteLayout q = settings.quoteLayout();
        QuoteLayout layout = new QuoteLayout("SALES ORDER", q.companyName(), q.showLogo(), q.showCompanyDetails(),
                q.accentColor(), q.paperSize(), q.orientation(), q.showUnit(), q.showDiscount(), q.showTax(),
                q.showSize(), q.showSections(), q.showSalesperson(), q.showNotes(), q.showTerms(), q.showSignature(),
                q.headerText(), q.footerText());
        SalesLetterhead.Head head = letterhead.company(layout.companyName());
        List<SalesQuotationPdf.Fact> facts = new ArrayList<>();
        for (String[] f : facts(o, layout.showSalesperson())) {
            facts.add(new SalesQuotationPdf.Fact(f[0], f[1]));
        }
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> l : orders.lines(id)) {
            Map<String, Object> p = new HashMap<>();
            p.put("description", description(l));
            p.put("quantity", l.get("quantity"));
            p.put("unit", l.get("uomCode"));
            p.put("unitPrice", l.get("unitPrice"));
            p.put("discountPercent", l.get("discountPercent"));
            p.put("tax", l.get("taxName"));
            p.put("total", l.get("lineTotal"));
            for (String k : new String[] {"pieces", "length", "width", "height", "sizingUnit"}) {
                p.put(k, l.get(k));
            }
            lines.add(p);
        }
        return SalesQuotationPdf.render(new SalesQuotationPdf.Quote(new SalesQuotationPdf.Company(head.name(),
                head.lines(), head.logo()), str(o.get("number")), facts, lines, str(o.get("currencyCode")), totals(o),
                null, str(o.get("terms")), false), layout);
    }

    /** Excel copy of the order: the header facts, then one row per line and the totals. */
    @Transactional(readOnly = true)
    public byte[] xlsx(String id) {
        Map<String, Object> o = orders.require(id);
        List<Map<String, Object>> lines = orders.lines(id);
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Font boldFont = wb.createFont();
            boldFont.setBold(true);
            CellStyle bold = wb.createCellStyle();
            bold.setFont(boldFont);
            CellStyle num = wb.createCellStyle();
            num.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));
            CellStyle boldNum = wb.createCellStyle();
            boldNum.cloneStyleFrom(num);
            boldNum.setFont(boldFont);
            Sheet sheet = wb.createSheet("Sales order");
            int r = 0;
            Cell title = sheet.createRow(r++).createCell(0);
            title.setCellValue("Sales order " + str(o.get("number")));
            title.setCellStyle(bold);
            for (String[] f : facts(o, true)) {
                if (f[1] == null || f[1].isBlank()) {
                    continue;
                }
                Row row = sheet.createRow(r++);
                Cell k = row.createCell(0);
                k.setCellValue(f[0]);
                k.setCellStyle(bold);
                row.createCell(1).setCellValue(f[1]);
            }
            Row cur = sheet.createRow(r++);
            cur.createCell(0).setCellValue("Currency");
            cur.getCell(0).setCellStyle(bold);
            cur.createCell(1).setCellValue(str(o.get("currencyCode")));
            r++;
            String[] heads = {"#", "Code", "Description", "Quantity", "Unit", "Unit price", "Discount %", "Tax",
                "Subtotal", "Total", "Delivered", "Invoiced"};
            Row h = sheet.createRow(r++);
            for (int i = 0; i < heads.length; i++) {
                Cell c = h.createCell(i);
                c.setCellValue(heads[i]);
                c.setCellStyle(bold);
            }
            int n = 1;
            for (Map<String, Object> l : lines) {
                Row row = sheet.createRow(r++);
                row.createCell(0).setCellValue(n++);
                row.createCell(1).setCellValue(nz(str(l.get("productCode"))));
                row.createCell(2).setCellValue(description(l));
                number(row, 3, l.get("quantity"), num);
                row.createCell(4).setCellValue(nz(str(l.get("uomCode"))));
                number(row, 5, l.get("unitPrice"), num);
                number(row, 6, l.get("discountPercent"), num);
                row.createCell(7).setCellValue(nz(str(l.get("taxName"))));
                number(row, 8, l.get("lineSubtotal"), num);
                number(row, 9, l.get("lineTotal"), num);
                number(row, 10, l.get("qtyDelivered"), num);
                number(row, 11, l.get("qtyInvoiced"), num);
            }
            r++;
            for (SalesDocumentPdf.Total t : totals(o)) {
                Row row = sheet.createRow(r++);
                Cell k = row.createCell(8);
                k.setCellValue(t.label());
                k.setCellStyle(bold);
                number(row, 9, t.amount(), boldNum);
            }
            for (int i = 0; i < heads.length; i++) {
                sheet.autoSizeColumn(i);
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String[]> facts(Map<String, Object> o, boolean salesperson) {
        List<String[]> out = new ArrayList<>();
        out.add(new String[] {"Customer", str(o.get("partnerName"))});
        out.add(new String[] {"Date", day(o.get("confirmedAt") != null ? o.get("confirmedAt") : o.get("createdAt"))});
        out.add(new String[] {"Customer ref", str(o.get("customerRef"))});
        out.add(new String[] {"Quotation", str(o.get("quotationNumber"))});
        if (o.get("deliveryAddress") != null) {
            out.add(new String[] {"Delivery address", str(o.get("deliveryAddress"))});
        }
        if (salesperson) {
            out.add(new String[] {"Salesperson", str(o.get("ownerName"))});
        }
        return out;
    }

    private static List<SalesDocumentPdf.Total> totals(Map<String, Object> o) {
        List<SalesDocumentPdf.Total> out = new ArrayList<>();
        out.add(new SalesDocumentPdf.Total("Untaxed", dec(o.get("subtotal"))));
        BigDecimal discount = o.get("discountTotal") == null ? BigDecimal.ZERO : dec(o.get("discountTotal"));
        if (discount.signum() != 0) {
            out.add(new SalesDocumentPdf.Total("Discount", discount));
        }
        out.add(new SalesDocumentPdf.Total("Tax", dec(o.get("taxAmount"))));
        out.add(new SalesDocumentPdf.Total("Total", dec(o.get("total"))));
        return out;
    }

    private static String description(Map<String, Object> l) {
        String d = str(l.get("description"));
        if (d == null || d.isBlank()) {
            d = nz(str(l.get("productName")));
        }
        String v = str(l.get("variantName"));
        return v != null && !v.isBlank() && !d.contains(v) ? d + " (" + v + ")" : d;
    }

    private static void number(Row row, int col, Object v, CellStyle style) {
        Cell c = row.createCell(col);
        if (v != null) {
            c.setCellValue(new BigDecimal(String.valueOf(v)).doubleValue());
        }
        c.setCellStyle(style);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** Business date (org timezone) of a timestamp column. */
    private static String day(Object v) {
        if (v == null) {
            return null;
        }
        Instant at = v instanceof Timestamp t ? t.toInstant() : v instanceof OffsetDateTime odt ? odt.toInstant()
                : v instanceof Instant i ? i : null;
        if (at == null) {
            String s = String.valueOf(v);
            return s.length() >= 10 ? s.substring(0, 10) : s;
        }
        return LocalDate.ofInstant(at, BusinessZone.get()).toString();
    }
}
