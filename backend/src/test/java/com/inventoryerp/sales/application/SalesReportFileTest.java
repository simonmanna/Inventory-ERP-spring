package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.util.TempFile;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What a downloaded report holds: figures a spreadsheet can add up, days it can sort, the words of the screen. */
class SalesReportFileTest {

    private static final Def DEF = new Def("sales-by-branch", "performance", "Sales by Branch", "", "sales:report:read",
            List.of(), Map.of(), f -> null);

    private static Map<String, Object> row(String day, Object branch, String net) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day", day);
        m.put("branch", branch);
        m.put("net", SalesReportKit.money(new BigDecimal(net)));
        return m;
    }

    private static Report report() {
        Report r = new Report().col("day", "Day", "date").col("branch", "Branch", "text").col("net", "Net sales", "money");
        return r.rows(List.of(row("2026-12-21", "(none)", "42348265.33"), row("2026-12-22", "=cmd()", "-41827032.35"),
                row("2026-12-22", null, "100"))).total("day", "Total")
                .total("net", SalesReportKit.money(new BigDecimal("521332.98")));
    }

    @Test
    @DisplayName("a large amount is written in plain digits, a negative one stays a number, a name never becomes a formula")
    void csv() {
        List<String> lines = new String(SalesReportingService.csv(DEF, List.of("Period 2026-12-21 – 2026-12-22"), report()),
                StandardCharsets.UTF_8).lines().toList();
        assertThat(lines).containsExactly("\uFEFFSales by Branch", "Period 2026-12-21 – 2026-12-22", "",
                "Day,Branch,Net sales", "2026-12-21,Not assigned,42348265.33", "2026-12-22,'=cmd(),-41827032.35",
                "2026-12-22,,100", "Total,,521332.98");
    }

    @Test
    @DisplayName("Excel gets real days and numbers, in columns wide enough to read them")
    void xlsx() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(
                SalesReportingService.xlsx(DEF, List.of("Period 2026-12-21 – 2026-12-22"), report())))) {
            Sheet sh = wb.getSheetAt(0);
            Row first = sh.getRow(4);
            assertThat(DateUtil.isCellDateFormatted(first.getCell(0))).isTrue();
            assertThat(first.getCell(0).getLocalDateTimeCellValue()).isEqualTo(LocalDateTime.of(2026, 12, 21, 0, 0));
            assertThat(first.getCell(1).getStringCellValue()).isEqualTo("Not assigned");
            assertThat(first.getCell(2).getNumericCellValue()).isEqualTo(42348265.33);
            assertThat(sh.getRow(5).getCell(1).getCellType()).as("text, no formula").isEqualTo(CellType.STRING);
            assertThat(sh.getRow(7).getCell(0).getStringCellValue()).isEqualTo("Total");
            assertThat(sh.getColumnWidth(2) / 256).isGreaterThanOrEqualTo("-41,827,032.35".length());
        }
    }

    @Test
    @DisplayName("an export needs no folder shared with the other programs of the machine")
    void ownTemporaryFiles() throws Exception {
        assertThat(SalesReportingService.xlsx(DEF, List.of(), report())).isNotEmpty();
        File file = TempFile.createTempFile("export", ".xml");
        File folder = TempFile.createTempDirectory("export");
        try {
            assertThat(List.of(file.getParentFile(), folder.getParentFile())).as("not in /tmp/poifiles").containsOnly(
                    new File(System.getProperty("java.io.tmpdir")));
        } finally {
            assertThat(file.delete() && folder.delete()).isTrue();
        }
    }

    @Test
    @DisplayName("a title a sheet cannot be called still gives a file")
    void anyTitle() throws Exception {
        Def def = new Def("delivery-by-route", "deliveries", "Delivery by Route / Site of a very long name", "", "sales:report:read",
                List.of(), Map.of(), f -> null);
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(SalesReportingService.xlsx(def, List.of(), report())))) {
            assertThat(wb.getSheetName(0)).startsWith("Delivery by Route").doesNotContain("/").hasSizeLessThanOrEqualTo(31);
            assertThat(wb.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo(def.title());
        }
    }
}
