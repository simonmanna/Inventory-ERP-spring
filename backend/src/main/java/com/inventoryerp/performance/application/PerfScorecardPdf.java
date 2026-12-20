package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;

import com.inventoryerp.kernel.common.BusinessZone;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.openpdf.text.Document;
import org.openpdf.text.Element;
import org.openpdf.text.Font;
import org.openpdf.text.FontFactory;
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
 * One scorecard on paper (REP-6): goals with their results, the reasons for missed targets, corrective actions, and who
 * approved what. It prints what {@link PerfScorecards#detail} tells its reader, so nothing is on paper that the screen hides.
 */
final class PerfScorecardPdf {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm", Locale.ENGLISH);

    private static final Map<String, String> DOCUMENTS = Map.of(PerfApprovals.TARGETS, "Targets", PerfApprovals.TARGET_CHANGE,
            "Change of targets", PerfApprovals.EVALUATION, "Evaluation");
    private static final Map<String, String> EVALUATIONS = Map.of("open", "being written", "submitted", "waits for approval",
            "approved", "approved", "reopened", "opened again");
    private static final Map<String, String> ACTIONS = Map.of("open", "Open", "done", "Done", "cancelled", "Cancelled");
    private static final Map<String, String> DECISIONS = Map.of("approved", "Approved", "rejected", "Sent back", "cancelled",
            "Withdrawn", "pending", "Waits");

    private static final Font TITLE = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 16);
    private static final Font HEADING = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 11);
    private static final Font BOLD = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 8.5f);
    private static final Font TEXT = FontFactory.getFont(FontFactory.HELVETICA, 8.5f);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 7.5f, Color.GRAY);
    private static final Color LINE = new Color(203, 213, 225);
    private static final Color HEAD = new Color(241, 245, 249);

    private final Map<String, Object> card;
    private final String currency;
    private final Document pdf = new Document(PageSize.A4, 36, 36, 36, 40);

    private PerfScorecardPdf(Map<String, Object> card, String currency) {
        this.card = card;
        this.currency = currency;
    }

    static byte[] of(Map<String, Object> card, String company, String currency, String printedBy) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PerfScorecardPdf page = new PerfScorecardPdf(card, currency);
        PdfWriter writer = PdfWriter.getInstance(page.pdf, out);
        writer.setPageEvent(new Footer(Stream.of(page.name(), page.period(), "printed " + time(Instant.now()), printedBy)
                .filter(Objects::nonNull).toList()));
        page.pdf.addTitle("Scorecard " + page.name() + " " + page.period());
        page.pdf.open();
        page.head(company);
        page.goals();
        page.evaluation();
        page.actions("Corrective actions", list(card.get("correctiveActions")), false);
        page.actions("Still open from earlier periods", list(card.get("earlierActions")), true);
        page.targets();
        page.approvals();
        page.pdf.close();
        return out.toByteArray();
    }

    /** For the file name: owner and first day of the period, in letters every system can store. */
    static String filename(Map<String, Object> card) {
        Object name = map(card.get("owner")).get("name");
        String owner = java.text.Normalizer.normalize(String.valueOf(name), java.text.Normalizer.Form.NFD).replaceAll(
                "[^A-Za-z0-9]+", "-").replaceAll("^-+|-+$", "");
        return "scorecard-" + (owner.isEmpty() ? "" : owner + "-") + card.get("periodType") + "-" + card.get("startDate")
                + ".pdf";
    }

    private String name() {
        return String.valueOf(map(card.get("owner")).get("name"));
    }

    private String period() {
        return PerfPeriod.from(PerfPeriod.Type.of((String) card.get("periodType")), (LocalDate) card.get("startDate")).label();
    }

    // ---- parts -----------------------------------------------------------------------------------------------------

    private void head(String company) {
        pdf.add(new Paragraph(company == null ? "" : company, SMALL));
        pdf.add(new Paragraph("Scorecard: " + name(), TITLE));
        pdf.add(new Paragraph(period() + " (" + day(card.get("startDate")) + " to " + day(card.get("endDate")) + ")", TEXT));
        PdfPTable facts = table(1.1f, 2.4f, 1.1f, 2.4f);
        Object overall = card.get("overall");
        BigDecimal basis = dec(card.get("basis"));
        Map<?, ?> responsible = map(card.get("responsible"));
        String[][] all = {{"Level", PerfWords.LEVELS.get((String) card.get("level"))}, {"State", PerfWords.STATES.get(
                (String) card.get("status"))}, {"Department", text(card.get("department"))}, {"Overall result", overall == null
                        ? "No data" : percent(overall) + (basis == null || basis.compareTo(BigDecimal.valueOf(100)) == 0 ? ""
                                : ", from " + number(basis, false) + "% of the weight")}, {"Responsible", text(responsible
                                        .get("name"))}, {"Rating", text(card.get("rating"))}, {"Figures until", day(card.get(
                                                "figuresTo"))}, {"Cancelled because", text(card.get("cancelReason"))}};
        int cells = 0;
        for (String[] f : all) {
            if (f[1] != null && !f[1].isBlank()) {
                facts.addCell(cell(f[0], SMALL, Element.ALIGN_LEFT));
                facts.addCell(cell(f[1], BOLD, Element.ALIGN_LEFT));
                cells++;
            }
        }
        if (cells % 2 == 1) {
            facts.addCell(cell("", TEXT, Element.ALIGN_LEFT));
            facts.addCell(cell("", TEXT, Element.ALIGN_LEFT));
        }
        pdf.add(facts);
        paragraph("What is expected", card.get("expectations"));
    }

    private void goals() {
        heading("Goals");
        PdfPTable t = table(3.2f, 0.9f, 1.5f, 1.5f, 1.5f, 1.4f, 1.1f);
        header(t, 1, "Goal", "Weight", "Target", "Actual", "Variance", "Achievement", "Status");
        for (Map<String, Object> g : list(card.get("goals"))) {
            PdfPCell name = cell(goalName(g), BOLD, Element.ALIGN_LEFT);
            if (g.get("expectation") != null) {
                Phrase p = new Phrase(goalName(g) + "\n", BOLD);
                p.add(new org.openpdf.text.Chunk(text(g.get("expectation")), SMALL));
                name.setPhrase(p);
            }
            t.addCell(name);
            right(t, percent(g.get("weight")));
            right(t, figure(g, g.get("target")));
            right(t, figure(g, g.get("actual")));
            right(t, figure(g, g.get("variance")));
            right(t, percent(g.get("achievement")));
            t.addCell(cell(PerfWords.status(card.get("status"), g.get("progress"), dec(g.get("achievement"))), TEXT,
                    Element.ALIGN_LEFT));
        }
        pdf.add(t);
        if ("active".equals(card.get("status"))) {
            note("The actual is compared with the whole target of the period, the status with what could be expected by now.");
        }
    }

    /** The evaluation in force as its reader may see it, without the figures, which are those of the goals above. */
    private void evaluation() {
        Map<String, Object> e = list(card.get("evaluations")).stream().findFirst().orElse(null);
        if (e == null) {
            return;
        }
        heading("Evaluation (" + EVALUATIONS.get((String) e.get("state")) + ")");
        paragraph("Summary", e.get("summary"));
        paragraph("Comment" + (e.get("ownerCommentBy") == null ? "" : " by " + e.get("ownerCommentBy")), e.get("ownerComment"));
        List<Map<String, Object>> told = list(e.get("goals")).stream().filter(g -> g.get("reason") != null || g.get(
                "explanation") != null || g.get("noActionNote") != null || g.get("now") != null).toList();
        if (told.isEmpty()) {
            return;
        }
        PdfPTable t = table(2.2f, 1.6f, 4f, 3f);
        header(t, 9, "Goal", "Reason", "Explanation", "Without an action because");
        for (Map<String, Object> g : told) {
            t.addCell(cell(text(g.get("name")), BOLD, Element.ALIGN_LEFT));
            t.addCell(cell(text(g.get("reason")), TEXT, Element.ALIGN_LEFT));
            Map<?, ?> now = map(g.get("now"));
            String late = now.isEmpty() ? null : "Recalculated on " + day(now.get("at")) + ", after the evaluation: " + figure(g,
                    now.get("actual")) + ", " + percent(now.get("achievement")) + ".";
            t.addCell(cell(String.join("\n", Stream.of(text(g.get("explanation")), late).filter(v -> v != null && !v.isBlank())
                    .toList()), TEXT, Element.ALIGN_LEFT));
            t.addCell(cell(text(g.get("noActionNote")), TEXT, Element.ALIGN_LEFT));
        }
        pdf.add(t);
    }

    private void actions(String title, List<Map<String, Object>> actions, boolean earlier) {
        if (actions.isEmpty()) {
            return;
        }
        heading(title);
        PdfPTable t = table(3.2f, 2f, 1.7f, 1.2f, 1f, 2.6f);
        header(t, 9, "Action", earlier ? "Period" : "Goal", "Responsible", "Due", "State", "Result");
        for (Map<String, Object> a : actions) {
            t.addCell(cell(text(a.get("title")), BOLD, Element.ALIGN_LEFT));
            Map<?, ?> of = map(a.get(earlier ? "scorecard" : "goal"));
            t.addCell(cell(of.isEmpty() ? "" : earlier ? PerfPeriod.from(PerfPeriod.Type.of((String) of.get("periodType")),
                    (LocalDate) of.get("startDate")).label() : text(of.get("name")), TEXT, Element.ALIGN_LEFT));
            t.addCell(cell(text(map(a.get("owner")).get("name")), TEXT, Element.ALIGN_LEFT));
            t.addCell(cell(day(a.get("dueDate")), TEXT, Element.ALIGN_LEFT));
            t.addCell(cell(Boolean.TRUE.equals(a.get("overdue")) ? "Overdue" : ACTIONS.get((String) a.get("status")), TEXT,
                    Element.ALIGN_LEFT));
            t.addCell(cell(text(a.get("note")), TEXT, Element.ALIGN_LEFT));
        }
        pdf.add(t);
    }

    /** LIF-3: what the targets were before they were changed, and why; nothing when they never were. */
    private void targets() {
        List<Map<String, Object>> versions = list(card.get("targets")).stream().filter(v -> List.of("in_force", "replaced")
                .contains(v.get("state"))).toList();
        if (versions.size() < 2) {
            return;
        }
        heading("Changes of the targets");
        PdfPTable t = table(1.5f, 1.8f, 4f, 3f);
        header(t, 9, "In force since", "Proposed by", "Targets", "Reason");
        for (Map<String, Object> v : versions) {
            t.addCell(cell(time(v.get("decidedAt")), TEXT, Element.ALIGN_LEFT));
            t.addCell(cell(text(v.get("proposedBy")), TEXT, Element.ALIGN_LEFT));
            t.addCell(cell(String.join("\n", list(v.get("goals")).stream().map(g -> g.get("name") + ": " + (g.get("target") == null
                    ? "removed" : figure(g, g.get("target")) + ", weight " + percent(g.get("weight")))).toList()), TEXT,
                    Element.ALIGN_LEFT));
            t.addCell(cell(text(v.get("reason")), TEXT, Element.ALIGN_LEFT));
        }
        pdf.add(t);
    }

    private void approvals() {
        List<Map<String, Object>> requests = list(card.get("approvals"));
        if (requests.isEmpty()) {
            return;
        }
        heading("Approvals");
        PdfPTable t = table(1.6f, 1.3f, 2.5f, 1.8f, 3.2f);
        header(t, 9, "Document", "Step", "Who", "When", "Comment");
        for (Map<String, Object> r : requests) {
            row(t, DOCUMENTS.get((String) r.get("entityType")), "Submitted", text(r.get("submittedBy")), time(r.get(
                    "submittedAt")), "");
            for (Map<String, Object> d : list(r.get("decisions"))) {
                row(t, "", DECISIONS.getOrDefault((String) d.get("decision"), text(d.get("decision"))), text(d.get("decidedBy"))
                        + (d.get("onBehalfOf") == null ? "" : " for " + d.get("onBehalfOf")), time(d.get("decidedAt")), text(d
                                .get("comment")));
            }
            if ("cancelled".equals(r.get("status"))) {
                row(t, "", "Withdrawn", "", time(r.get("decidedAt")), "");
            }
        }
        pdf.add(t);
    }

    // ---- cells -----------------------------------------------------------------------------------------------------

    private String goalName(Map<String, Object> g) {
        return PerfWords.kpi(g.get("name"), list(g.get("filters")).stream().map(f -> text(f.get("name"))).toList(), g.get(
                "scope"), card.get("level"));
    }

    private String figure(Map<String, Object> goal, Object value) {
        if (value == null) {
            return "";
        }
        String unit = PerfWords.unit(goal.get("unit"), goal.get("unitLabel"), currency);
        return number(dec(value), "money".equals(goal.get("unit"))) + ("%".equals(unit) ? unit : unit.isEmpty() ? "" : " " + unit);
    }

    private static String percent(Object v) {
        return v == null ? "" : number(dec(v), false) + "%";
    }

    /** Up to two decimals; money has two or none. */
    private static String number(BigDecimal v, boolean money) {
        BigDecimal n = v.setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
        return new DecimalFormat(n.scale() > 0 && money ? "#,##0.00" : "#,##0.##", DecimalFormatSymbols.getInstance(
                Locale.ENGLISH)).format(n);
    }

    private static String day(Object v) {
        return switch (v) {
            case null -> "";
            case LocalDate d -> DAY.format(d);
            case Instant i -> DAY.format(BusinessZone.day(i));
            default -> v.toString();
        };
    }

    private static String time(Object v) {
        return v instanceof Instant i ? TIME.format(i.atZone(BusinessZone.get())) : "";
    }

    private static String text(Object v) {
        return v == null ? "" : v.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object v) {
        return v == null ? Map.of() : (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object v) {
        return v == null ? List.of() : new ArrayList<>((List<Map<String, Object>>) v);
    }

    private void heading(String title) {
        Paragraph p = new Paragraph(title, HEADING);
        p.setSpacingBefore(12);
        p.setSpacingAfter(4);
        pdf.add(p);
    }

    private void paragraph(String title, Object body) {
        if (body != null && !body.toString().isBlank()) {
            Paragraph p = new Paragraph();
            p.add(new Phrase(title + ": ", BOLD));
            p.add(new Phrase(body.toString(), TEXT));
            p.setSpacingBefore(4);
            p.setSpacingAfter(4);
            pdf.add(p);
        }
    }

    private void note(String body) {
        Paragraph p = new Paragraph(body, SMALL);
        p.setSpacingBefore(3);
        pdf.add(p);
    }

    private static PdfPTable table(float... widths) {
        PdfPTable t = new PdfPTable(widths);
        t.setWidthPercentage(100);
        t.setSpacingBefore(4);
        return t;
    }

    /** Repeated on every page; from column {@code right} on the numbers stand on the right, up to the last one. */
    private static void header(PdfPTable t, int right, String... titles) {
        for (int i = 0; i < titles.length; i++) {
            PdfPCell c = cell(titles[i], BOLD, i >= right && i < titles.length - 1 ? Element.ALIGN_RIGHT : Element.ALIGN_LEFT);
            c.setBackgroundColor(HEAD);
            t.addCell(c);
        }
        t.setHeaderRows(1);
    }

    private static void row(PdfPTable t, String... texts) {
        for (String v : texts) {
            t.addCell(cell(v, TEXT, Element.ALIGN_LEFT));
        }
    }

    private static void right(PdfPTable t, String v) {
        t.addCell(cell(v, TEXT, Element.ALIGN_RIGHT));
    }

    private static PdfPCell cell(String v, Font font, int align) {
        PdfPCell c = new PdfPCell(new Phrase(v == null ? "" : v, font));
        c.setHorizontalAlignment(align);
        c.setBorder(Rectangle.BOTTOM);
        c.setBorderColor(LINE);
        c.setPadding(4);
        return c;
    }

    /** Whose scorecard a loose sheet belongs to. */
    private static final class Footer extends PdfPageEventHelper {
        private final String text;

        Footer(List<String> parts) {
            this.text = String.join(" · ", parts);
        }

        @Override
        public void onEndPage(PdfWriter writer, Document document) {
            ColumnText.showTextAligned(writer.getDirectContent(), Element.ALIGN_LEFT, new Phrase(text + " · page " + writer
                    .getPageNumber(), SMALL), document.left(), document.bottom() - 16, 0);
        }
    }
}
