package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.http.HttpResponse;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The sales order's customer PDF and Excel copy (sales order detail, Actions menu). */
class SalesOrderDocumentIT extends SaleTestBase {

    @Test
    @DisplayName("an order downloads as a PDF and as an Excel workbook with its lines and total")
    void pdfAndXlsx() throws Exception {
        var created = ok(201, "POST", "/sales/orders", orderBody(branch, customer(), goods, 3));
        String id = created.get("id").asString();
        String number = created.get("number").asString();

        HttpResponse<byte[]> pdf = downloadBytes("/sales/orders/" + id + "/pdf");
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.headers().firstValue("Content-Type").orElse("")).startsWith("application/pdf");
        assertThat(pdf.headers().firstValue("Content-Disposition").orElse("")).contains(number + ".pdf");
        assertThat(new String(pdf.body(), 0, 4)).isEqualTo("%PDF");

        HttpResponse<byte[]> xlsx = downloadBytes("/sales/orders/" + id + "/xlsx");
        assertThat(xlsx.statusCode()).isEqualTo(200);
        assertThat(xlsx.headers().firstValue("Content-Disposition").orElse("")).contains(number + ".xlsx");
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsx.body()))) {
            Sheet sheet = wb.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("Sales order " + number);
            Row line = null;
            Row total = null;
            for (Row r : sheet) {
                if (r.getCell(0) != null && r.getCell(0).getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC
                        && r.getCell(0).getNumericCellValue() == 1) {
                    line = r;
                }
                if (r.getCell(8) != null && r.getCell(8).getCellType() == org.apache.poi.ss.usermodel.CellType.STRING
                        && "Total".equals(r.getCell(8).getStringCellValue())) {
                    total = r;
                }
            }
            assertThat(line).isNotNull();
            assertThat(line.getCell(3).getNumericCellValue()).isEqualTo(3.0);
            assertThat(total).isNotNull();
            assertThat(total.getCell(9).getNumericCellValue()).isEqualTo(created.get("total").asDouble());
        }
    }

    @Test
    @DisplayName("the downloads need sales:order:read and only cover orders the caller can see")
    void authorization() {
        String id = ok(201, "POST", "/sales/orders", orderBody(branch, customer(), goods, 1)).get("id").asString();
        String noRead = user("nodocs", branch, "partner:read");
        assertThat(call("GET", "/sales/orders/" + id + "/pdf", null, noRead).status()).isEqualTo(403);
        assertThat(call("GET", "/sales/orders/" + id + "/xlsx", null, noRead).status()).isEqualTo(403);
        assertThat(as("GET", "/sales/orders/00000000-0000-0000-0000-000000000000/pdf", null).status())
                .isEqualTo(404);
    }
}
