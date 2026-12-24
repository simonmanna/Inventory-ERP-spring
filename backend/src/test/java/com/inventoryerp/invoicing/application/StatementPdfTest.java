package com.inventoryerp.invoicing.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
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

    /**
     * ADR-S108: old balances entered in the period are part of the balance brought forward, each with its old number.
     */
    @Test
    @SuppressWarnings("unchecked")
    void oldBalancesAreNamedUnderTheBalanceBroughtForward() throws Exception {
        Map<String, Object> st = statement("ar", 1, true, null);
        Map<String, Object> dated = new LinkedHashMap<>(Map.of("reference", "OB-2026-00007-1", "oldNumber", "OLD-001",
                "oldDate", LocalDate.of(2026, 9, 12), "dueDate", Instant.parse("2026-10-11T21:00:00Z"), "amount",
                "150000"));
        st.put("oldBalances", Map.of("total", "250000", "lines", List.of(dated, Map.of("reference", "OB-2026-00007-2",
                "amount", "100000"))));
        Map<String, Object> deposits = new LinkedHashMap<>((Map<String, Object>) st.get("deposits"));
        deposits.put("oldBalances", List.of(Map.of("reference", "DEP-9", "description", "Advance from the old books",
                "amount", "70000")));
        st.put("deposits", deposits);
        Map<String, Object> aging = new LinkedHashMap<>((Map<String, Object>) st.get("aging"));
        aging.put("documents", List.of(new LinkedHashMap<>(Map.of("documentNumber", "OB-2026-00007-1", "oldNumber",
                "OLD-001", "oldDate", LocalDate.of(2026, 9, 12), "issueDate", Instant.parse("2026-11-30T21:00:00Z"),
                "total", "150000", "residual", "150000", "daysOverdue", 50L))));
        st.put("aging", aging);

        String p1 = text(StatementPdf.render(st, "Abiliz Cafe", List.of(), null, ZoneId.of("Africa/Kampala")), 1);
        assertThat(p1).contains("Balance brought forward",
                "of which old invoice OLD-001 of 12 Sep 2026, due 12 Oct 2026", "150,000.00",
                "of which old balance OB-2026-00007-2", "100,000.00", "of which DEP-9, Advance from the old books",
                "70,000.00", "OLD-001 (OB-2026-00007-1)", "12 Sep 2026");

        st.put("side", "ap");
        st.remove("deposits");
        assertThat(text(StatementPdf.render(st, "Abiliz Cafe", List.of(), null, ZoneId.of("Africa/Kampala")), 1))
                .contains( "of which old bill OLD-001 of 12 Sep 2026");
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
