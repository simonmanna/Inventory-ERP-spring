package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.application.BankStatementParser;
import com.inventoryerp.accounting.application.BankStatementParser.Parsed;
import com.inventoryerp.accounting.application.BankStatementParser.ParsedLine;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/** INT-3: CSV, MT940 and camt.053 statements into signed lines. */
class BankStatementParserTest {

    private static Parsed parse(String text, String format) {
        return BankStatementParser.parse(text.getBytes(StandardCharsets.UTF_8), format);
    }

    @Test
    void csvWithAmountColumnAndPreamble() {
        Parsed p = parse("""
                Stanbic Bank statement
                Account,123456
                Date,Description,Reference,Amount
                01/10/2026,"Cement, sale",R1,"1,250,000.50"
                02/10/2026,Bank charge,R2,-3500
                Closing balance,,,
                """, null);
        assertThat(p.format()).isEqualTo(BankStatementParser.CSV);
        assertThat(p.lines()).hasSize(2);
        ParsedLine first = p.lines().get(0);
        assertThat(first.date()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(first.description()).isEqualTo("Cement, sale");
        assertThat(first.reference()).isEqualTo("R1");
        assertThat(first.amount()).isEqualByComparingTo("1250000.50");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("-3500");
        assertThat(p.warnings()).hasSize(2).anyMatch(w -> w.contains("Closing balance")).anyMatch(w -> w.contains("day first"));
    }

    @Test
    void csvWithDebitAndCreditColumnsAndSemicolons() {
        Parsed p = parse("""
                Value Date;Narration;Withdrawal;Deposit
                2026-10-03;Fuel;120.000,00;
                2026-10-04;Receipt;;4,50
                """, "csv");
        assertThat(p.lines().get(0).amount()).isEqualByComparingTo("-120000");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("4.50");
        assertThat(p.lines().get(0).reference()).isNull();
    }

    @Test
    void mt940() {
        Parsed p = parse("""
                :20:STMT1
                :25:123456/UGX
                :60F:C261001UGX1000,00
                :61:2610021002C500,50NTRFNONREF//BANK1
                :86:Customer payment
                 invoice 12
                :61:261003D25,NCHGREF2
                :86:Charges
                :62F:C261003UGX1475,50
                -
                """, null);
        assertThat(p.format()).isEqualTo(BankStatementParser.MT940);
        assertThat(p.lines()).hasSize(2);
        ParsedLine in = p.lines().get(0);
        assertThat(in.date()).isEqualTo(LocalDate.of(2026, 10, 2));
        assertThat(in.amount()).isEqualByComparingTo("500.50");
        assertThat(in.reference()).isEqualTo("BANK1");
        assertThat(in.description()).contains("Customer payment").contains("invoice 12");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("-25");
        assertThat(p.lines().get(1).reference()).isEqualTo("REF2");
    }

    @Test
    void camt053() {
        Parsed p = parse("""
                <?xml version="1.0" encoding="UTF-8"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.02"><BkToCstmrStmt><Stmt>
                  <Ntry><Amt Ccy="UGX">750.25</Amt><CdtDbtInd>CRDT</CdtDbtInd><BookgDt><Dt>2026-10-05</Dt></BookgDt>
                    <AcctSvcrRef>A1</AcctSvcrRef><AddtlNtryInf>Receipt</AddtlNtryInf></Ntry>
                  <Ntry><Amt Ccy="UGX">50</Amt><CdtDbtInd>DBIT</CdtDbtInd><BookgDt><DtTm>2026-10-06T09:00:00</DtTm></BookgDt>
                    <NtryDtls><TxDtls><Refs><EndToEndId>E2</EndToEndId></Refs><RmtInf><Ustrd>Fee</Ustrd></RmtInf></TxDtls></NtryDtls></Ntry>
                </Stmt></BkToCstmrStmt></Document>
                """, null);
        assertThat(p.format()).isEqualTo(BankStatementParser.CAMT053);
        assertThat(p.lines().get(0).amount()).isEqualByComparingTo("750.25");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("-50");
        assertThat(p.lines().get(1).date()).isEqualTo(LocalDate.of(2026, 10, 6));
        assertThat(p.lines().get(1).reference()).isEqualTo("E2");
        assertThat(p.lines().get(1).description()).isEqualTo("Fee");
    }

    /** ISO 20022: the indicator is the direction of the entry itself; a reversed charge is money in. */
    @Test
    void camt053ReversalKeepsItsOwnDirectionAndPendingIsLeftOut() {
        Parsed p = parse("""
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.02"><BkToCstmrStmt><Stmt>
                  <Ntry><Amt Ccy="UGX">50</Amt><CdtDbtInd>CRDT</CdtDbtInd><RvslInd>true</RvslInd>
                    <BookgDt><Dt>2026-10-05</Dt></BookgDt></Ntry>
                  <Ntry><Amt Ccy="UGX">70</Amt><CdtDbtInd>DBIT</CdtDbtInd><RvslInd>true</RvslInd><Sts>BOOK</Sts>
                    <BookgDt><Dt>2026-10-05</Dt></BookgDt></Ntry>
                  <Ntry><Amt Ccy="UGX">9</Amt><CdtDbtInd>DBIT</CdtDbtInd><Sts><Cd>PDNG</Cd></Sts>
                    <BookgDt><Dt>2026-10-05</Dt></BookgDt></Ntry>
                </Stmt></BkToCstmrStmt></Document>
                """, null);
        assertThat(p.lines()).extracting(l -> l.amount().toPlainString()).containsExactly("50", "-70");
        assertThat(p.warnings()).hasSize(1);
    }

    /** One amount column with a separate debit / credit marker, or the marker after the figure. */
    @Test
    void csvDebitCreditMarkers() {
        Parsed column = parse("Date,Narration,Amount,Dr/Cr\n2026-10-01,Fee,50.00,DR\n2026-10-02,Receipt,70.00,CR\n",
                null);
        assertThat(column.lines()).extracting(l -> l.amount().toPlainString()).containsExactly("-50.00", "70.00");
        Parsed suffix = parse("Date,Narration,Amount\n2026-10-01,Fee,50.00 Dr\n2026-10-02,Receipt,70.00Cr\n", null);
        assertThat(suffix.lines()).extracting(l -> l.amount().toPlainString()).containsExactly("-50.00", "70.00");
    }

    @Test
    void refusesExternalEntitiesAndFilesWithoutColumns() {
        assertThatThrownBy(() -> parse("""
                <?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]><Document>&x;</Document>
                """, "camt053")).hasMessageContaining("not valid camt.053");
        assertThatThrownBy(() -> parse("a,b\n1,2\n", null)).hasMessageContaining("No header row");
        assertThatThrownBy(() -> BankStatementParser.parse(new byte[0], null)).hasMessageContaining("empty");
    }

    private static List<String> amounts(Parsed p) {
        return p.lines().stream().map(l -> l.amount().stripTrailingZeros().toPlainString()).toList();
    }

    private static List<String> days(Parsed p) {
        return p.lines().stream().map(l -> l.date().toString()).toList();
    }

    /** One date that can only be read one way settles the whole file; a guess is said, a mixture refused. */
    @Test
    void csvDateOrderIsOnePerFile() {
        assertThat(days(parse("Date,Description,Amount\n08/04/2026,a,1\n08/17/2026,b,2\n", null)))
                .containsExactly("2026-08-04", "2026-08-17");
        Parsed dayFirst = parse("Date,Description,Amount\n08/04/2026,a,1\n17/04/2026,b,2\n", null);
        assertThat(days(dayFirst)).containsExactly("2026-04-08", "2026-04-17");
        assertThat(dayFirst.warnings()).isEmpty();
        Parsed open = parse("Date,Description,Amount\n08/04/2026,a,1\n", null);
        assertThat(days(open)).containsExactly("2026-04-08");
        assertThat(open.warnings()).singleElement().asString().contains("day first");
        assertThatThrownBy(() -> parse("Date,Description,Amount\n08/17/2026,a,1\n17/08/2026,b,2\n", null))
                .hasMessageContaining("mixed");
    }

    @Test
    void csvDateForms() {
        Parsed p = parse("""
                Tran Date,Narration,Amount
                05-Oct-2026,a,1
                5 October 2026 14:03,b,2
                "Mon, 05/10/2026",c,3
                "Oct 5, 2026",d,4
                20261005,e,5
                2026-10-05T14:03:00Z,f,6
                05.10.26,g,7
                31/02/2026,h,8
                """, null);
        assertThat(days(p)).hasSize(7).containsOnly("2026-10-05");
        assertThat(p.warnings()).anyMatch(w -> w.contains("31/02/2026"));
    }

    /** The heading row other than the first line, a preamble without separators, other separators, the currency in it. */
    @Test
    void csvHeadings() {
        Parsed p = parse("""
                Statement of account
                Account: 0123

                Transaction Date;Value Date;Transaction Details;Cheque No;Debit (UGX);Credit (UGX);Balance (UGX)
                13.09.2026;13.09.2026;Opening balance;;;;1.000.000
                03.10.2026;04.10.2026;Rent;000123;250.000;;750.000
                04.10.2026;04.10.2026;Sale;;;1.500,50;751.500,50
                """, null);
        assertThat(amounts(p)).containsExactly("-250000", "1500.5");
        assertThat(days(p)).containsExactly("2026-10-03", "2026-10-04");
        assertThat(p.lines().get(0).reference()).isEqualTo("000123");
        assertThat(p.currencies()).containsExactly("UGX");
        assertThat(p.warnings()).isEmpty();
    }

    /** M-Pesa style: paid in / withdrawn with signed withdrawals, and transactions that failed. */
    @Test
    void csvMobileMoney() {
        Parsed p = parse("""
                Receipt No.,Completion Time,Details,Transaction Status,Paid In,Withdrawn,Balance
                TJ3,2026-10-03 10:11:12,Pay supplier,Completed,,-300.00,1200.00
                TJ2,2026-10-02 09:00:00,Pay supplier,Failed,,-900.00,1500.00
                TJ1,2026-10-01 08:00:00,Received,Completed,1500.00,,1500.00
                """, null);
        assertThat(amounts(p)).containsExactly("-300", "1500");
        assertThat(p.lines().get(0).reference()).isEqualTo("TJ3");
        assertThat(p.warnings()).singleElement().asString().contains("failed");
    }

    @Test
    void csvAmountForms() {
        Parsed p = parse("""
                Date,Description,Amount
                2026-10-01,a,"$-49.25"
                2026-10-01,b,-$1.50
                2026-10-01,c,11'373.94
                2026-10-01,d,"UGX 1,000,000/="
                2026-10-01,e,(75.00)
                2026-10-01,f,\u22125.00
                2026-10-01,g,1.2E+07
                2026-10-01,h,0.00
                """, null);
        assertThat(amounts(p)).containsExactly("-49.25", "-1.5", "11373.94", "1000000", "-75", "-5");
        // a figure that lost its digits in Excel is never guessed
        assertThat(p.warnings()).singleElement().asString().contains("1.2E+07");
    }

    /** The bank's running balance proves the signs and that no row is missing, whichever way the file is sorted. */
    @Test
    void csvRunningBalance() {
        String head = "Date,Description,Debit,Credit,Balance\n";
        assertThat(parse(head + "2026-10-01,a,,100,100\n2026-10-02,b,30,,70\n2026-10-03,c,,5,75\n", null).warnings())
                .isEmpty();
        assertThat(parse(head + "2026-10-03,c,,5,75\n2026-10-02,b,30,,70\n2026-10-01,a,,100,100\n", null).warnings())
                .isEmpty();
        assertThat(parse(head + "2026-10-01,a,,100,100\n2026-10-03,c,,5,75\n2026-10-04,d,,5,80\n", null).warnings())
                .singleElement().asString().contains("running balance").contains("row 3");
    }

    @Test
    void csvBrokenRowsAndEncodings() {
        Parsed both = parse("Date,Description,Debit,Credit\n2026-10-01,a,5,7\n2026-10-02,b 5\" pipe,3,\n", null);
        assertThat(amounts(both)).containsExactly("-3");
        assertThat(both.lines().get(0).description()).isEqualTo("b 5\" pipe");
        assertThat(both.warnings()).singleElement().asString().contains("both a debit and a credit");
        String text = "Date,Description,Amount\n2026-10-01,Café,5\n";
        for (Charset c : List.of(Charset.forName("windows-1252"), StandardCharsets.UTF_16)) {
            assertThat(BankStatementParser.parse(text.getBytes(c), null).lines().get(0).description()).isEqualTo("Café");
        }
        assertThat(parse("Date,Description,Amount\n", null).warnings()).singleElement().asString()
                .contains("No transactions");
        assertThatThrownBy(() -> parse("%PDF-1.7 x", "csv")).hasMessageContaining("PDF");
    }

    /** An Excel download, new and old format: real date cells, numbers, a preamble and a formula. */
    @Test
    void excel() throws Exception {
        for (Workbook book : List.of(new XSSFWorkbook(), new HSSFWorkbook())) {
            try (book; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                book.createSheet("Cover").createRow(0).createCell(0).setCellValue("Statement");
                var sheet = book.createSheet("Transactions");
                CellStyle day = book.createCellStyle();
                day.setDataFormat(book.createDataFormat().getFormat("dd/mm/yyyy"));
                Row head = sheet.createRow(2);
                String[] names = {"Posting Date", "Narration", "Reference", "Debit", "Credit", "Balance"};
                for (int i = 0; i < names.length; i++) {
                    head.createCell(i).setCellValue(names[i]);
                }
                Row a = sheet.createRow(3);
                a.createCell(0).setCellValue(LocalDate.of(2026, 10, 5));
                a.getCell(0).setCellStyle(day);
                a.createCell(1).setCellValue("Sale");
                a.createCell(2).setCellValue(12345678);
                a.createCell(4).setCellValue(1250000.1);
                a.createCell(5).setCellValue(1250000.1);
                Row b = sheet.createRow(4);
                b.createCell(0).setCellValue("06/10/2026");
                b.createCell(1).setCellValue("Fee");
                b.createCell(3).setCellFormula("0.1+0.2");
                b.createCell(5).setCellValue(1249999.8);
                book.getCreationHelper().createFormulaEvaluator().evaluateAll();
                book.write(out);
                Parsed p = BankStatementParser.parse(out.toByteArray(), "csv");
                assertThat(p.format()).isEqualTo(BankStatementParser.EXCEL);
                assertThat(amounts(p)).containsExactly("1250000.1", "-0.3");
                assertThat(days(p)).containsExactly("2026-10-05", "2026-10-06");
                assertThat(p.lines().get(0).reference()).isEqualTo("12345678");
                assertThat(p.warnings()).noneMatch(w -> w.contains("balance"));
            }
        }
        byte[] broken = {0x50, 0x4B, 0x03, 0x04, 1, 2, 3};
        assertThatThrownBy(() -> BankStatementParser.parse(broken, null)).hasMessageContaining("cannot be read");
        assertThatThrownBy(() -> parse("Date,Amount\n", "excel")).hasMessageContaining("not an Excel");
    }

    /** Blank entry dates, a currency letter after the mark, no decimal comma, a booking date, an impossible date. */
    @Test
    void mt940BankVariants() {
        Parsed p = parse("""
                {1:F01BANK}{4:
                :20:S1
                :25:123456789
                :60F:C261001USD1000,00
                :61:261002    DD212,39NMSCNONREF//
                :86:Fee
                :61:261002    CD0,00NDEFNONREF//
                :61:2701021231C500NTRF29-07-2014 10:05//B4
                :62F:C261231USD1287,61
                -}
                """, null);
        assertThat(amounts(p)).containsExactly("-212.39", "500");
        assertThat(days(p)).containsExactly("2026-10-02", "2026-12-31");
        assertThat(p.currencies()).containsExactly("USD");
        assertThat(p.accounts()).containsExactly("123456789");
        assertThat(p.warnings()).isEmpty();
        Parsed bad = parse(":20:S1\n:60F:C261001USD10,00\n:61:260230C5,00NTRFX\n:62F:C261001USD15,00\n", null);
        assertThat(bad.lines()).isEmpty();
        assertThat(bad.warnings()).anyMatch(w -> w.contains("skipped")).anyMatch(w -> w.contains("closing balance is 15.00"));
        assertThatThrownBy(() -> parse(":20:A\n:25:1111\n:60F:C261001USD1,\n:20:B\n:25:2222\n:60F:C261001USD1,\n", null))
                .hasMessageContaining("2 bank accounts");
    }

    @Test
    void camt053BalancesNamesAndOtherMessages() {
        String doc = """
                <?xml version="1.0" encoding="ISO-8859-1"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.08"><BkToCstmrStmt><Stmt>
                  <Acct><Id><Othr><Id>778899</Id></Othr></Id></Acct>
                  <Bal><Tp><CdOrPrtry><Cd>OPBD</Cd></CdOrPrtry></Tp><Amt Ccy="KES">10.000</Amt><CdtDbtInd>DBIT</CdtDbtInd></Bal>
                  <Bal><Tp><CdOrPrtry><Cd>CLBD</Cd></CdOrPrtry></Tp><Amt Ccy="KES">%s</Amt><CdtDbtInd>CRDT</CdtDbtInd></Bal>
                  <Ntry><Amt Ccy="KES">100.000</Amt><CdtDbtInd>CRDT</CdtDbtInd><BookgDt><Dt>2026-10-05</Dt></BookgDt>
                    <NtryDtls><TxDtls><RltdPties><Dbtr><Nm>Café Ltd</Nm></Dbtr></RltdPties></TxDtls></NtryDtls></Ntry>
                </Stmt></BkToCstmrStmt></Document>
                """;
        Parsed p = BankStatementParser.parse(doc.formatted("90").getBytes(StandardCharsets.ISO_8859_1), null);
        assertThat(p.lines().get(0).amount()).isEqualByComparingTo(new BigDecimal("100"));
        assertThat(p.lines().get(0).description()).isEqualTo("Café Ltd");
        assertThat(p.accounts()).containsExactly("778899");
        assertThat(p.warnings()).isEmpty();
        assertThat(BankStatementParser.parse(doc.formatted("95").getBytes(StandardCharsets.ISO_8859_1), null).warnings())
                .singleElement().asString().contains("closing balance is 95");
        assertThatThrownBy(() -> parse("<html><table></table></html>", null)).hasMessageContaining("not a camt.053");
    }
}
