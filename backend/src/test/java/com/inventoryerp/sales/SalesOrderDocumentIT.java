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
            // the former cash sales form layout: title bands, A. customer details, C. order items, totals
            Sheet sheet = wb.getSheetAt(0);
            assertThat(sheet.getSheetName()).isEqualTo("Sales Order");
            assertThat(sheet.getRow(3).getCell(0).getStringCellValue()).isEqualTo("SALES ORDER  FORM");
            assertThat(sheet.getRow(6).getCell(0).getStringCellValue()).isEqualTo("DATE");
            assertThat(sheet.getRow(9).getCell(0).getStringCellValue()).isEqualTo("A. CUSTOMER DETAILS");
            Row numberRow = null;
            Row head = null;
            Row orderTotal = null;
            Row total = null;
            for (Row r : sheet) {
                String a0 = text(r, 0);
                String e = text(r, 4);
                if ("ORDER NUMBER".equals(a0)) {
                    numberRow = r;
                }
                if ("Product".equals(a0)) {
                    head = r;
                }
                if ("ORDER TOTAL".equals(e)) {
                    orderTotal = r;
                }
                if (e.startsWith("TOTAL")) {
                    total = r;
                }
            }
            assertThat(numberRow).isNotNull();
            assertThat(numberRow.getCell(1).getStringCellValue()).isEqualTo(created.get("number").asString());
            assertThat(head).isNotNull();
            assertThat(text(head, 6)).isEqualTo("Line Total");
            Row line = sheet.getRow(head.getRowNum() + 1);
            assertThat(line.getCell(3).getNumericCellValue()).isEqualTo(3.0);
            assertThat(orderTotal).isNotNull();
            assertThat(orderTotal.getCell(6).getCellFormula()).startsWith("SUM(G");
            assertThat(orderTotal.getCell(6).getNumericCellValue()).isEqualTo(created.get("subtotal").asDouble());
            assertThat(total).isNotNull();
            assertThat(total.getCell(6).getNumericCellValue()).isEqualTo(created.get("total").asDouble());
        }
    }

    private static String text(Row r, int col) {
        var c = r.getCell(col);
        return c != null && c.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING ? c.getStringCellValue() : "";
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
