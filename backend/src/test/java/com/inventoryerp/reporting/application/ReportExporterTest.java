package com.inventoryerp.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.reporting.application.ReportEngine.Header;
import com.inventoryerp.reporting.application.ReportEngine.ReportResult;
import com.inventoryerp.reporting.spi.ReportBody.Column;
import com.inventoryerp.reporting.spi.ReportBody.Row;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;

/** Files of the report centre: figures stay on one line, and a count looks as it does on the screen. */
class ReportExporterTest {

    private static final List<Column> COLUMNS = List.of(new Column("owner", "Owner", "text"), new Column("level", "Level", "text"),
            new Column("period", "Period", "text"), new Column("kpi", "KPI", "text"), new Column("unit", "Unit", "text"),
            new Column("target", "Target", "number"), new Column("actual", "Actual", "number"), new Column("variance",
                    "Variance", "number"), new Column("price", "Amount", "money"), new Column("achievement", "Achievement",
                            "percent"), new Column("reason", "Reason", "text"), new Column("explanation", "Explanation", "note"),
            new Column("action", "Corrective action", "note"));

    private final ReportExporter exporter = new ReportExporter();

    private static Row row(Object... keyValues) {
        Map<String, Object> values = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            values.put((String) keyValues[i], keyValues[i + 1] instanceof Integer || keyValues[i + 1] instanceof Double
                    ? new BigDecimal(keyValues[i + 1].toString()) : keyValues[i + 1]);
        }
        return new Row("r", "line", 0, false, values, Map.of());
    }

    private static ReportResult result(List<Column> columns, Row... rows) {
        return new ReportResult(new Header("Company", "t.wide", "Wide report", "16", "OPERATIONAL", "Nov 2026", "2026-11-01",
                "2026-11-30", null, "UGX", null, null, null, Instant.parse("2026-12-01T08:00:00Z"), "Somebody", "run", "hash"),
                columns, List.of(rows), Map.of(), List.of(), Map.of(), List.of());
    }

    private String pdf(ReportResult r) throws IOException {
        return new PdfTextExtractor(new PdfReader(exporter.render(r, "pdf").content())).getTextFromPage(1);
    }

    @Test
    @DisplayName("PDF: thirteen columns break neither an amount nor a head nor a word")
    void wideReport() throws IOException {
        String text = pdf(result(COLUMNS, row("owner", "Demo Organization", "level", "Department", "period", "November 2026",
                "kpi", "Accounts reconciled on time", "unit", "UGX", "target", 31_000_000, "actual", 832_880_000, "variance",
                -801_880_000, "price", 832_880_000, "achievement", 86.9, "reason", "Price or competition", "explanation",
                "Two competitors offered delivery free of charge.", "action", "Plan the visits for the week every Monday")));
        assertThat(text).contains("31,000,000", "(801,880,000)", "832,880,000.00", "86.90%", "Achievement", "Organization",
                "reconciled", "competition");
    }

    @Test
    @DisplayName("PDF: the last twelve months side by side, with whole heads")
    void twelveMonths() throws IOException {
        List<Column> columns = new ArrayList<>(COLUMNS.subList(0, 4));
        List<Object> values = new ArrayList<>(List.of("owner", "Demo Organization", "level", "Department", "kpi",
                "Accounts reconciled on time"));
        for (int m = 1; m <= 12; m++) {
            columns.add(new Column("p" + m, "Sep 20" + (10 + m), "percent"));
            values.addAll(List.of("p" + m, 100 + m));
        }
        columns.add(new Column("trend", "Trend", "text"));
        values.addAll(List.of("trend", "Declining, Consistently under target"));
        String text = pdf(result(columns, row(values.toArray())));
        for (int m = 1; m <= 12; m++) {
            assertThat(text).contains((100 + m) + ".00%", "20" + (10 + m));
        }
        assertThat(text).contains("Consistently", "Department");
    }

    @Test
    @DisplayName("a count has no empty decimals, an amount always has two")
    void counts() throws IOException {
        List<Column> columns = List.of(new Column("name", "Name", "text"), new Column("n", "Number", "number"), new Column("m",
                "Money", "money"));
        ReportResult r = result(columns, row("name", "whole", "n", 160, "m", 160), row("name", "part", "n", 12.5, "m", 12.5),
                row("name", "fine", "n", 0.1235, "m", -3));
        assertThat(pdf(r).split("\\s+")).contains("160", "160.00", "12.5", "12.50", "0.1235", "(3.00)");
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(exporter.render(r, "xlsx").content()))) {
            List<String> formats = new ArrayList<>();
            for (var line : book.getSheetAt(0)) {
                Cell n = line.getCell(1);
                if (n != null && n.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC) {
                    formats.add(n.getCellStyle().getDataFormatString() + " | " + line.getCell(2).getCellStyle()
                            .getDataFormatString());
                }
            }
            assertThat(formats).containsExactly("#,##0;(#,##0) | #,##0.00;(#,##0.00)",
                    "#,##0.####;(#,##0.####) | #,##0.00;(#,##0.00)", "#,##0.####;(#,##0.####) | #,##0.00;(#,##0.00)");
        }
    }

    @Test
    @DisplayName("column widths change only where something would be broken")
    void widths() {
        float[] usual = {3, 1, 1};
        assertThat(ReportExporter.widths(500, usual, new float[] {100, 100, 60})).containsExactly(300, 100, 100);
        assertThat(ReportExporter.widths(500, usual, new float[] {100, 140, 60})).containsExactly(270, 140, 90);
        // the second column takes so much that the third is too narrow as well
        assertThat(ReportExporter.widths(500, usual, new float[] {100, 200, 90})).containsExactly(210, 200, 90);
        assertThat(ReportExporter.widths(500, usual, new float[] {300, 200, 90})).isSameAs(usual);
    }
}
