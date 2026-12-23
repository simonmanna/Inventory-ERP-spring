package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.core.application.ProductImportService;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What the product import reads out of the cells of an Excel file: what they hold, however Excel shows it. */
class ProductImportSheetTest {

    private final ProductImportService service = new ProductImportService(null, null, null, null, null, null);

    @Test
    @DisplayName("numbers arrive as they are, not as Excel shows them")
    void numbers() throws Exception {
        try (var wb = new XSSFWorkbook()) {
            Row row = wb.createSheet().createRow(0);
            number(wb, row, 6001234567890d, "General");
            number(wb, row, 600123456789d, "@");
            number(wb, row, 16001234567897d, "0");
            number(wb, row, 1500.5, "#,##0");
            number(wb, row, 0.85, "0.0");
            number(wb, row, 1500.5, "0");
            number(wb, row, 2500, "\"UGX \"#,##0");
            number(wb, row, 0, "_-* #,##0.00_-;\\-* #,##0.00_-;_-* \"-\"??_-;_-@_-");
            number(wb, row, 0.1 + 0.2, "General");
            number(wb, row, 24, "General");
            number(wb, row, 0.000001, "General");
            assertThat(read(wb).getFirst()).containsExactly("6001234567890", "600123456789", "16001234567897", "1500.5",
                    "0.85", "1500.5", "2500", "0", "0.3", "24", "0.000001");
        }
    }

    @Test
    @DisplayName("a code keeps its leading zeros and its prefix, as text or by its format")
    void codes() throws Exception {
        try (var wb = new XSSFWorkbook()) {
            Row row = wb.createSheet().createRow(0);
            row.createCell(0).setCellValue(" 00123 ");
            number(wb, row, 123, "00000");
            number(wb, row, 12345678, "0000000000000");
            number(wb, row, 12, "\"SKU-\"000");
            assertThat(read(wb).getFirst()).containsExactly("00123", "00123", "0000012345678", "SKU-012");
        }
    }

    @Test
    @DisplayName("a formula gives the result stored in the file, and is worked out only when there is none")
    void formulas() throws Exception {
        try (var wb = new XSSFWorkbook()) {
            Row row = wb.createSheet().createRow(0);
            row.createCell(0).setCellValue(1000);
            row.createCell(1).setCellFormula("A1*1.25");
            stored(row, 2, "[1]Prices!B7", "1800.75", CellType.NUMERIC);
            stored(row, 3, "_xlfn.XLOOKUP(A1,A1,A1)", "Soda 500ml", CellType.STRING);
            row.createCell(4).setCellFormula("A1>1");
            row.createCell(5).setCellValue(true);
            assertThat(read(wb).getFirst()).containsExactly("1000", "1250", "1800.75", "Soda 500ml", "TRUE", "TRUE");
        }
    }

    private static void number(XSSFWorkbook wb, Row row, double value, String format) {
        Cell cell = row.createCell(Math.max(row.getLastCellNum(), 0));
        cell.setCellValue(value);
        var style = wb.createCellStyle();
        style.setDataFormat(wb.createDataFormat().getFormat(format));
        cell.setCellStyle(style);
    }

    /** A formula this server cannot work out, with the result Excel stored beside it. */
    private static void stored(Row row, int column, String formula, String value, CellType type) {
        var cell = ((XSSFCell) row.createCell(column)).getCTCell();
        cell.addNewF().setStringValue(formula);
        cell.setV(value);
        if (type == CellType.STRING) {
            cell.setT(org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType.STR);
        }
    }

    private List<List<String>> read(XSSFWorkbook wb) throws Exception {
        var out = new ByteArrayOutputStream();
        wb.write(out);
        return service.readSheet(out.toByteArray());
    }
}
