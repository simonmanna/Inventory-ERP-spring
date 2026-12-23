package com.inventoryerp.decision.application;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-ADV-8, the monthly executive brief (ADR-S107): one PDF of the advisor's deterministic cards (health, profit,
 * cash, forecast, what to do, decisions), built from the same tools as the pages and never from a model. Audited.
 */
@Service
public class DcBriefService {

    static final List<String> SECTIONS = List.of("health", "profit", "cash", "forecast", "actions", "decisions");
    static final Map<String, String> TITLES = Map.of("health", "Business health", "profit", "Profit", "cash",
            "Cash", "forecast", "Forecast", "actions", "What to do next", "decisions", "Decisions");

    private final DcAdvisorService advisor;
    private final DcAudit audit;
    private final DcDb db;

    DcBriefService(DcAdvisorService advisor, DcAudit audit, DcDb db) {
        this.advisor = advisor;
        this.audit = audit;
        this.db = db;
    }

    /** The cards of the brief, in order; a section the caller may not see says so and shows no figures. */
    @Transactional(readOnly = true)
    public List<DcAdvisorService.Card> cards() {
        List<DcAdvisorService.Card> out = new ArrayList<>();
        for (String s : SECTIONS) {
            out.add(advisor.card(s));
        }
        return out;
    }

    /** The brief as a PDF. */
    @Transactional
    public byte[] pdf() {
        List<DcAdvisorService.Card> cards = cards();
        Map<String, Object> org = db.row("SELECT name, \"currencyCode\" FROM \"Organization\" WHERE id = ?", DcDb.org());
        String company = org == null ? "" : String.valueOf(org.get("name"));
        String currency = org == null ? null : DcDb.str(org.get("currencyCode"));
        LocalDate today = cards.stream().map(
                DcAdvisorService.Card::asOf).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        byte[] bytes = render(company, today, currency, cards);
        audit.record("DcBrief", DcDb.org(), "export", Map.of("sections", SECTIONS.size(), "bytes", bytes.length,
                "engineVersion", DcAdvisorService.VERSION));
        return bytes;
    }

    static byte[] render(String company, LocalDate asOf, String currency, List<DcAdvisorService.Card> cards) {
        Document pdf = new Document(PageSize.A4, 45, 45, 45, 45);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PdfWriter.getInstance(pdf, out);
        pdf.open();
        Font title = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 18);
        Font h2 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12);
        Font body = FontFactory.getFont(FontFactory.HELVETICA, 10);
        Font bold = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 10);
        Font gray = FontFactory.getFont(FontFactory.HELVETICA, 8, Color.GRAY);
        pdf.add(new Paragraph("Executive brief", title));
        pdf.add(new Paragraph(company + (asOf == null ? "" : " · as of " + asOf) + (currency == null ? ""
                : " · amounts in " + currency), gray));
        pdf.add(new Paragraph("Figures come from the books and the Decision Center's stored runs. Scores are"
                + " rule-based assessments; forecasts are estimates with ranges, not promises.", gray));
        for (DcAdvisorService.Card c : cards) {
            Paragraph h = new Paragraph(TITLES.getOrDefault(c.intent(), c.intent()), h2);
            h.setSpacingBefore(14);
            h.setSpacingAfter(4);
            pdf.add(h);
            pdf.add(new Paragraph(c.answer(), body));
            if (!c.data().isEmpty()) {
                PdfPTable t = new PdfPTable(new float[] {3.2f, 1.4f});
                t.setWidthPercentage(100);
                t.setSpacingBefore(6);
                for (DcAdvisorService.Fact f : c.data()) {
                    t.addCell(cell(f.label(), body, Element.ALIGN_LEFT));
                    t.addCell(cell(value(f), bold, Element.ALIGN_RIGHT));
                }
                pdf.add(t);
            }
            if (c.impact() != null) {
                pdf.add(new Paragraph("Effect: " + c.impact(), body));
            }
            if (c.recommendation() != null) {
                pdf.add(new Paragraph("Recommendation: " + c.recommendation(), bold));
            }
            for (String a : c.assumptions()) {
                pdf.add(new Paragraph("· " + a, gray));
            }
            pdf.add(new Paragraph("Confidence: " + c.confidence(), gray));
        }
        pdf.close();
        return out.toByteArray();
    }

    private static PdfPCell cell(String text, Font font, int align) {
        PdfPCell c = new PdfPCell(new Phrase(text, font));
        c.setBorder(Rectangle.BOTTOM);
        c.setBorderColor(new Color(225, 225, 225));
        c.setPadding(4);
        c.setHorizontalAlignment(align);
        return c;
    }

    static String value(DcAdvisorService.Fact f) {
        if (f.value() == null) {
            return "—";
        }
        BigDecimal v = f.value();
        String unit = f.unit() == null ? "" : f.unit();
        return switch (unit) {
            case "money" -> String.format(java.util.Locale.ROOT, "%,.2f", v.setScale(2, RoundingMode.HALF_UP));
            case "percent" -> v.setScale(1, RoundingMode.HALF_UP).toPlainString() + " %";
            case "count" -> v.setScale(0, RoundingMode.HALF_UP).toPlainString();
            default -> DcAdvisorService.plain(v) + (unit.isEmpty() ? "" : " " + unit);
        };
    }
}
