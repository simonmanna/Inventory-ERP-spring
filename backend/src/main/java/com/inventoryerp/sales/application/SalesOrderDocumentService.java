package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.kernel.common.BusinessZone;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final SalesDb db;

    public SalesOrderDocumentService(SalesOrderService orders, SalesSettingsService settings,
            SalesLetterhead letterhead, SalesDb db) {
        this.db = db;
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
                q.headerText(), q.footerText(), QuoteLayout.DEFAULT.template(), "", q.titleColor());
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

    /**
     * Excel copy of the order as the "SALES ORDER FORM" (layout of the former cash sales form): date band, customer
     * details, order items with live line / order total formulas, tax and the order total.
     */
    @Transactional(readOnly = true)
    public byte[] xlsx(String id) {
        Map<String, Object> o = orders.require(id);
        SalesLetterhead.Head head = letterhead.company(null);
        Map<String, Object> b = o.get("branchId") == null ? null : db.row("SELECT name FROM \"Branch\" WHERE id = ?"
                + " AND \"organizationId\" = ?", o.get("branchId"), org());
        String branch = b == null ? null : str(b.get("name"));
        String date = day(o.get("confirmedAt") != null ? o.get("confirmedAt") : o.get("createdAt"));
        return SalesOrderFormXlsx.render(new SalesOrderFormXlsx.Header(head.name(), head.logo(),
                date == null ? null : LocalDate.parse(date), str(o.get("partnerName")), branch, str(o.get("number")),
                str(o.get("customerRef")), str(o.get("ownerName")), str(o.get("currencyCode")),
                o.get("subtotal") == null ? null : dec(o.get("subtotal")), o.get("taxAmount") == null ? null
                        : dec(o.get("taxAmount")), dec(o.get("total"))), orders.lines(id));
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
            return s.length() >= 10 ? BusinessZone.date(s).toString() : s;
        }
        return BusinessZone.day(at).toString();
    }
}
