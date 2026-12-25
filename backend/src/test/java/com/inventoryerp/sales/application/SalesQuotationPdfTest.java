package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;

/** Quotation layout (Sales settings): stored JSON with defaults, strict validation, and the PDF following it. */
class SalesQuotationPdfTest {

    static SalesQuotationPdf.Quote quote() {
        Map<String, Object> section = new HashMap<>(Map.of("displayType", "line_section", "description", "Kitchen"));
        Map<String, Object> sized = new HashMap<>(Map.of("description", "Granite tile", "quantity", new BigDecimal("4.32"),
                "unit", "m²", "unitPrice", new BigDecimal("170000"), "discountPercent", new BigDecimal("5"), "tax",
                "VAT 18%", "total", new BigDecimal("697680"), "pieces", new BigDecimal("12"), "length",
                new BigDecimal("0.6"), "width", new BigDecimal("0.6")));
        sized.put("sizingUnit", "m");
        return new SalesQuotationPdf.Quote(new SalesQuotationPdf.Company("Mena Stone Works", List.of("Plot 5, Kampala",
                "Tel: 0700 000000"), null), "QT-2026-00009", List.of(new SalesQuotationPdf.Fact("Customer", "Acme Ltd"),
                        new SalesQuotationPdf.Fact("Salesperson", "Sarah")), List.of(section, sized), "UGX", List.of(
                                new SalesDocumentPdf.Total("Untaxed", new BigDecimal("697680")),
                                new SalesDocumentPdf.Total("Total", new BigDecimal("697680"))), "Deliver to site",
                "50% advance", false);
    }

    static String text(byte[] pdf) throws Exception {
        PdfReader r = new PdfReader(pdf);
        try {
            return new PdfTextExtractor(r).getTextFromPage(1);
        } finally {
            r.close();
        }
    }

    @Test
    void storedLayoutFillsDefaultsAndIgnoresBadValues() {
        assertThat(QuoteLayout.of(null)).isEqualTo(QuoteLayout.DEFAULT);
        assertThat(QuoteLayout.of(Map.of())).isEqualTo(QuoteLayout.DEFAULT);
        QuoteLayout l = QuoteLayout.of(Map.of("title", "PRO FORMA QUOTE", "showTax", true, "accentColor", "red",
                "paperSize", "A3", "unknown", 1));
        assertThat(l.title()).isEqualTo("PRO FORMA QUOTE");
        assertThat(l.showTax()).isTrue();
        assertThat(l.accentColor()).isEqualTo("#1F2937");
        assertThat(l.paperSize()).isEqualTo("A4");
        assertThat(QuoteLayout.of(l.toMap())).isEqualTo(l);
        // A JSONB column is read back as a Jackson tree or as JSON text.
        tools.jackson.databind.json.JsonMapper mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        assertThat(QuoteLayout.of(mapper.valueToTree(l.toMap()))).isEqualTo(l);
        assertThat(QuoteLayout.of(mapper.writeValueAsString(l.toMap()))).isEqualTo(l);
    }

    @Test
    void validationMergesAndRejects() {
        QuoteLayout l = QuoteLayout.validate(Map.of("showDiscount", false, "title", "  ", "accentColor", "#0a7"),
                QuoteLayout.DEFAULT);
        assertThat(l.showDiscount()).isFalse();
        assertThat(l.title()).isEqualTo("QUOTATION");
        assertThat(l.accentColor()).isEqualTo("#0a7");
        assertThat(l.showUnit()).isTrue();
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("colour", "#000"), QuoteLayout.DEFAULT))
                .isInstanceOf(ApiException.class).hasMessage("quoteLayout.colour should not exist");
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("accentColor", "blue"), QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout.accentColor must be a hex colour like #1F2937");
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("paperSize", "A3"), QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout.paperSize must be one of: A4, A5, Letter");
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("showLogo", "yes"), QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout.showLogo must be a boolean value");
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("title", "x".repeat(61)), QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout.title must be at most 60 characters");
        assertThatThrownBy(() -> QuoteLayout.validate("x", QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout must be an object");
    }

    @Test
    void defaultLayoutPrintsCompanySectionsSizeUnitAndDiscount() throws Exception {
        String t = text(SalesQuotationPdf.render(quote(), QuoteLayout.DEFAULT));
        assertThat(t).contains("Mena Stone Works", "Plot 5, Kampala", "QUOTATION", "QT-2026-00009", "Acme Ltd",
                "Salesperson", "Kitchen", "Granite tile", "12 pcs", "Unit", "m²", "Disc %", "5%", "697,680.00",
                "Deliver to site", "50% advance", "Page 1");
        assertThat(t).doesNotContain("VAT 18%", "Accepted by");
    }

    @Test
    void layoutHidesAndShowsParts() throws Exception {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("title", "PRICE OFFER");
        in.put("showCompanyDetails", false);
        in.put("showUnit", false);
        in.put("showDiscount", false);
        in.put("showTax", true);
        in.put("showSections", false);
        in.put("showSize", false);
        in.put("showNotes", false);
        in.put("showTerms", false);
        in.put("showSignature", true);
        in.put("headerText", "Thank you for your enquiry.");
        in.put("footerText", "Prices valid while stock lasts");
        in.put("paperSize", "A5");
        in.put("orientation", "landscape");
        String t = text(SalesQuotationPdf.render(quote(), QuoteLayout.validate(in, QuoteLayout.DEFAULT)));
        assertThat(t).contains("PRICE OFFER", "Mena Stone Works", "Thank you for your enquiry.", "Tax", "VAT 18%",
                "Prepared by", "Accepted by (customer)", "Prices valid while stock lasts");
        assertThat(t).doesNotContain("Plot 5, Kampala", "Disc %", "Kitchen", "12 pcs", "Deliver to site",
                "50% advance", "QUOTATION");
    }

    static Map<String, Object> item(String name, String type, String unit, String qty, String price, String total) {
        return new HashMap<>(Map.of("description", name, "type", type, "unit", unit, "quantity", qty, "unitPrice", price,
                "discountPercent", 0, "total", total));
    }

    static byte[] form(List<Map<String, Object>> lines, byte[] banner, Map<String, Object> layout) {
        Map<String, Object> in = new LinkedHashMap<>(Map.of("template", "letterhead", "accentColor", "#1F4E79"));
        in.putAll(layout);
        return SalesQuotationFormPdf.render(new SalesQuotationFormPdf.Form(quote().company(), banner, List.of(
                new SalesQuotationPdf.Fact("Customer Name", "SAMPLE BUILDERS"), new SalesQuotationPdf.Fact("TIN", null)),
                List.of(new SalesQuotationPdf.Fact("Delivery Location", "SITE 12")), List.of(
                        new SalesQuotationPdf.Fact("Date", "Dec-16-26"), new SalesQuotationPdf.Fact("Valid Until", null)),
                lines, "UGX", new BigDecimal("4440000"), "VAT 18%", new BigDecimal("799200"), new BigDecimal("5239200"),
                "", "1. No cancellations allowed", false), QuoteLayout.validate(in, QuoteLayout.DEFAULT));
    }

    @Test
    void letterheadPrintsTheFormWithTypeColumnAndTaxTotals() throws Exception {
        Map<String, Object> section = new HashMap<>(Map.of("displayType", "line_section", "description", "CONCRETE"));
        List<Map<String, Object>> lines = List.of(item("AGGREGATE", "", "TON", "40", "27000", "1080000"), section,
                item("RMC", "C-20", "M3", "8", "420000", "3360000"));
        byte[] pdf = form(lines, null, Map.of());
        String t = text(pdf);
        assertThat(t).contains("Mena Stone Works", "QUOTATION", "BILL TO:", "SAMPLE BUILDERS", "TIN:", "SITE 12",
                "Dec-16-26", "S/N", "Item Description", "Type", "UOM", "(UGX)", "CONCRETE", "C-20", "3,360,000",
                "SUBTOTAL:", "4,440,000", "VAT 18%", "799,200", "TOTAL:", "5,239,200", "TERMS & CONDITIONS",
                "1. No cancellations allowed");
        assertThat(t).doesNotContain("Valid Until", "Disc %", "4,440,000.00", "NOTES");
        assertThat(new PdfReader(pdf).getNumberOfPages()).isEqualTo(1);
    }

    @Test
    void letterheadShowsDiscountAndCentsWhenALineHasThemAndSurvivesABadBanner() throws Exception {
        Map<String, Object> l = item("Tile", "", "pc", "1", "100.50", "90.45");
        l.put("discountPercent", 10);
        String t = text(form(List.of(l), new byte[] {1, 2, 3}, Map.of("paperSize", "A5")));
        assertThat(t).contains("Mena Stone Works", "Disc %", "10%", "90.45", "4,440,000.00");
    }

    @Test
    void letterheadPutsTheBannerInPlaceOfTheCompanyDetailsAndRunsOverPages() throws Exception {
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(94, 17, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png", png);
        byte[] pdf = form(java.util.Collections.nCopies(80, item("Sand", "", "TON", "1", "1", "1")), png.toByteArray(),
                Map.of());
        assertThat(text(pdf)).doesNotContain("Mena Stone Works").contains("QUOTATION");
        assertThat(new PdfReader(pdf).getNumberOfPages()).isGreaterThan(1);
    }

    @Test
    void letterheadChoicesAreValidated() {
        assertThat(QuoteLayout.DEFAULT.letterhead()).isFalse();
        assertThat(QuoteLayout.of(Map.of("template", "x", "bannerFileId", "../x", "titleColor", "red")))
                .isEqualTo(QuoteLayout.DEFAULT);
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("template", "x"), QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout.template must be one of: classic, letterhead");
        assertThatThrownBy(() -> QuoteLayout.validate(Map.of("bannerFileId", "x"), QuoteLayout.DEFAULT))
                .hasMessage("quoteLayout.bannerFileId must be the id of an uploaded file");
    }
}
