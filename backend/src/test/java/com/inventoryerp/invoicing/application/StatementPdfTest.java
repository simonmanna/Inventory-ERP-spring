package com.inventoryerp.invoicing.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;

/** STMT-1: the statement PDF layout, without a database. */
class StatementPdfTest {

    private static Map<String, Object> statement(String side, int lines, boolean deposits, String unapplied) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < lines; i++) {
            rows.add(new LinkedHashMap<>(Map.of("date", Instant.parse("2026-11-20T09:00:00Z"), "type", "invoice",
                    "reference", "INV-" + i, "description", "Line " + i, "debit", "1000", "credit", "0", "balance",
                    String.valueOf(1000 * (i + 1)))));
        }
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("side", side);
        st.put("partner", new LinkedHashMap<>(Map.of("name", "Acme Retail", "code", "C-001", "address",
                "Plot 1, Kampala", "taxNumber", "1000123456")));
        st.put("currency", "UGX");
        st.put("statementDate", Instant.parse("2026-12-01T08:00:00Z"));
        st.put("from", "2026-11-01");
        st.put("to", "2026-11-30");
        st.put("openingBalance", "250000");
        st.put("totalDebit", "1234567.5");
        st.put("totalCredit", "0");
        st.put("closingBalance", "1484567.5");
        st.put("lines", rows);
        Map<String, Object> aging = new LinkedHashMap<>();
        aging.put("buckets", Map.of("current", "1484567.5", "d1_30", "0", "d31_60", "0", "d61_90", "0", "d90_plus",
                "0"));
        aging.put("totalOpen", "1484567.5");
        aging.put("documents", List.of(Map.of("documentNumber", "INV-0", "dueDate",
                Instant.parse("2026-10-01T00:00:00Z"), "total", "1000", "residual", "1000", "daysOverdue", 61L)));
        if (unapplied != null) {
            aging.put("unapplied", unapplied);
        }
        st.put("aging", aging);
        if (deposits) {
            st.put("deposits", Map.of("openingBalance", "0", "closingBalance", "500000", "totalReceived", "500000",
                    "totalUsed", "0", "lines", List.of(Map.of("date", Instant.parse("2026-11-05T00:00:00Z"),
                            "reference", "DEP-1", "description", "Advance received", "received", "500000", "used", "0",
                            "balance", "500000"))));
            st.put("netBalance", "984567.5");
        }
        return st;
    }

    private static String text(byte[] pdf, int page) throws Exception {
        return new PdfTextExtractor(new PdfReader(pdf)).getTextFromPage(page);
    }

    @Test
    void customerStatementShowsLetterheadSummaryDepositsAndFormattedAmounts() throws Exception {
        byte[] pdf = StatementPdf.render(statement("ar", 3, true, null), "Abiliz Cafe",
                List.of("AFEE COMPLEX, KASANGA", "Tel: +256 700 000000"), null, ZoneId.of("Africa/Kampala"));
        String p1 = text(pdf, 1);
        assertThat(p1).contains("Abiliz Cafe", "AFEE COMPLEX, KASANGA", "STATEMENT OF ACCOUNT", "Customer statement",
                "01 Dec 2026", "Acme Retail", "Account C-001", "Plot 1, Kampala", "TIN: 1000123456",
                "Balance brought forward", "250,000.00", "1,234,567.50", "Closing balance: 1,484,567.50",
                "Deposits held: 500,000.00", "Net amount due after deposits: 984,567.50", "UGX 984,567.50",
                "Open invoices", "61", "Aging of open items", "Page 1");
    }

    @Test
    void supplierStatementWordingAndUnappliedColumn() throws Exception {
        byte[] pdf = StatementPdf.render(statement("ap", 2, false, "300"), "Abiliz Cafe", List.of(), null,
                ZoneId.of("UTC"));
        String p1 = text(pdf, 1);
        assertThat(p1).contains("Supplier statement", "Billed by supplier", "Paid and debited", "Balance we owe",
                "Open bills and unbilled receipts", "Unapplied", "-300.00", "send us any invoice");
        assertThat(p1).doesNotContain("Deposits held");
    }

    @Test
    void longStatementsRunOverPagesWithAFooterOnEach() throws Exception {
        byte[] pdf = StatementPdf.render(statement("ar", 120, false, null), "Abiliz Cafe", List.of(), null,
                ZoneId.of("UTC"));
        PdfReader reader = new PdfReader(pdf);
        assertThat(reader.getNumberOfPages()).isGreaterThan(1);
        assertThat(text(pdf, 2)).contains("Page 2", "Date", "Balance");
    }
}
