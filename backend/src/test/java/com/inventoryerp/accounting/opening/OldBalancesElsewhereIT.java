package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108: old balances in the places outside the reports of {@link OldBalancesAreOpeningIT}: what follows on an old
 * invoice, advances, documents, the reporting views, consolidations, petty cash, bank reconciliation and withholding
 * tax.
 */
class OldBalancesElsewhereIT extends SameBusinessFixtures {

    @Autowired
    private Flyway flyway;

    /** Moved with a cut-off date. */
    private Shop moved;
    /** Used the older Opening Balances page. */
    private Shop older;
    private String last;
    private String thisOne;

    @BeforeAll
    void companies() {
        moved = shopWithVatAccount();
        cutOff(moved.books, lastMonth());
        postOld(moved.books, with(with(debt(moved.partner("Buyer A"), 2_500_000, "OLD-001"), "dueDate",
                lastMonth().minusDays(20).toString()), "oldDate", lastMonth().minusDays(50).toString()),
                debt(moved.partner("Old debtor"), 750_000, "OLD-002"), advance(moved.partner("Old debtor"), 300_000,
                "not_declared"));
        oldBank(moved, start(lastMonth(), KAMPALA), 10_000_000);
        lastMonthsBusiness(moved);
        older = shopWithVatAccount();
        lastMonthsBusiness(older);
        olderPage(older, lastMonth().plusDays(2));
        last = "from=" + lastMonth() + "&to=" + thisMonth().minusDays(1);
        thisOne = "from=" + thisMonth() + "&to=" + today(moved.books);
    }

    /** The reconciliation of sales and ledger compares VAT only with the account named on the tax. */
    private Shop shopWithVatAccount() {
        Shop s = shop();
        String account = mapped(s.books.org(), "tax_payable");
        inTenant(s.books.org(), s.books.ownerId(), () -> jdbc.sql("UPDATE \"Tax\" SET \"accountId\" = ? WHERE id = ?")
                .params(account, s.tax).update());
        return s;
    }

    // ------------------------------------------------------------------ sales

    @Test
    @DisplayName("a credit note on an old invoice is an event of its own day and lowers the sales of that day")
    void creditNoteOnAnOldInvoice() {
        LocalDate today = LocalDate.parse(today(moved.books));
        for (Shop s : List.of(moved, older)) {
            BigDecimal before = billed(s, thisOne);
            credit(s, "Buyer A", oldInvoice(s, "OLD-001"), today, 100_000, "allowance on OLD-001");
            assertThat(before.subtract(billed(s, thisOne))).as("sales of this month").isEqualByComparingTo("100000");
            assertThat(billed(s, last)).as("sales of last month: only what was invoiced then")
                    .isEqualByComparingTo("1000000");
        }
    }

    /** Invoices less credit notes, in a report that also proves that sales, VAT, receipts and ledger agree. */
    private BigDecimal billed(Shop s, String period) {
        JsonNode r = get(s, "/sales/report-center/run/ledger-reconciliation?" + period);
        assertThat(kpi(r, "failed")).as("sales reports and ledger agree: " + r.get("rows")).isEqualTo("0");
        return new BigDecimal(kpi(r, "m3"));
    }

    @Test
    @DisplayName("an old advance is held, but was not received in the month it was entered")
    void oldAdvance() {
        JsonNode r = get(moved, "/sales/report-center/run/advance-payments?" + last);
        assertThat(kpi(r, "amount")).isEqualTo("0");
        assertThat(kpi(r, "old")).isEqualTo("300000");
        assertThat(kpi(r, "balance")).isEqualTo("300000");
        assertThat(r.get("rows").get(0).get("methodLabel").asString()).isEqualTo("Opening balance");
        assertThat(r.get("rows").get(0).has("old")).isFalse();
        for (JsonNode point : r.get("chartData")) {
            assertThat(point.get("amount").asString()).as("the chart shows receipts").isEqualTo("0");
        }
        assertThat(get(moved, "/sales/report-center/run/customer-payments?" + last).get("rows"))
                .as("receipts of the month").hasSize(1);
    }

    // ------------------------------------------------------------------ documents

    @Test
    @DisplayName("invoice list, invoice, ageing and PDF name the old invoice; no due date means not overdue")
    void documents() throws Exception {
        JsonNode dated = row(get(moved, "/invoices").get("data"), "reference", "OLD-001");
        assertThat(dated.get("oldNumber").asString()).isEqualTo("OLD-001");
        assertThat(dated.get("oldDate").asString()).isEqualTo(lastMonth().minusDays(50).toString());
        JsonNode open = row(get(moved, "/invoices").get("data"), "reference", "OLD-002");
        assertThat(open.get("oldNumber").asString()).isEqualTo("OLD-002");
        assertThat(open.get("oldDate").isNull()).isTrue();
        for (JsonNode d : get(moved, "/invoices").get("data")) {
            assertThat(d.has("oldNumber")).as(d.get("documentNumber").asString()).isEqualTo(d.get("reference")
                    .asString().startsWith("OLD"));
        }
        assertThat(get(moved, "/invoices/" + dated.get("id").asString()).get("oldNumber").asString())
                .isEqualTo("OLD-001");

        JsonNode aging = get(moved, "/reports/ar/aging");
        assertThat(row(aging.get("rows"), "oldNumber", "OLD-002").get("daysOverdue").asInt()).isZero();
        assertThat(row(aging.get("rows"), "oldNumber", "OLD-002").get("bucket").asString()).isEqualTo("current");
        assertThat(row(aging.get("rows"), "oldNumber", "OLD-001").get("daysOverdue").asInt()).isGreaterThan(20);
        String csv = new String(file(moved, "/reports/export/ar-aging.csv"), StandardCharsets.UTF_8);
        assertThat(csv.lines().findFirst().orElse("")).contains("oldNumber", "oldDate");
        assertThat(csv).contains("OLD-001", "OLD-002");

        assertThat(columns(get(moved, "/sales/report-center/run/outstanding-invoices?" + last))).contains("oldNumber",
                "billedOn");
        assertThat(columns(get(older, "/sales/report-center/run/outstanding-invoices?" + last)))
                .as("the older page knows no" + " date of the old invoice").contains("oldNumber")
                .doesNotContain("billedOn");

        String pdf = pdf(moved, "/reports/export/invoice/old.pdf?id=" + dated.get("id").asString());
        assertThat(pdf).contains("OPENING BALANCE", "OLD-001").doesNotContain("TAX INVOICE");
        String statement = pdf(moved, "/reports/ar/customers/" + moved.partner("Buyer A") + "/statement.pdf?" + last);
        assertThat(statement).contains("Balance brought forward", "of which old invoice OLD-001");
    }

    @Test
    @DisplayName("customer portal: the customer finds the old invoice by the number they know")
    void portal() {
        String email = "buyer-a-" + moved.books.code().toLowerCase() + "@customer.test";
        okAs(moved.books, 201, "POST", "/portal-accounts", Map.of("partnerId", moved.partner("Buyer A"), "email", email,
                "password", "Portal@12345", "firstName", "Cora"));
        String customer = login(moved.books.code(), email, "Portal@12345");
        JsonNode mine = good(call("GET", "/portal/invoices", null, customer)).get("data");
        assertThat(mine).hasSize(2);
        JsonNode old = row(mine, "oldNumber", "OLD-001");
        assertThat(old.get("oldDate").asString()).isEqualTo(lastMonth().minusDays(50).toString());
        JsonNode one = good(call("GET", "/portal/invoices/" + old.get("id").asString(), null, customer));
        assertThat(one.get("oldNumber").asString()).isEqualTo("OLD-001");
        assertThat(one.get("oldDate").asString()).isEqualTo(old.get("oldDate").asString());
        for (JsonNode i : mine) {
            if (i != old) {
                assertThat(i.has("oldNumber") || i.has("oldDate")).as("an ordinary invoice: " + i).isFalse();
            }
        }
        JsonNode statement = good(call("GET", "/portal/statement?" + last, null, customer));
        assertThat(statement.get("oldBalances").get("lines").get(0).get("oldNumber").asString()).isEqualTo("OLD-001");
    }

    @Test
    @DisplayName("an old supplier bill without a due date is planned for no day and comes last")
    void payments() {
        JsonNode rows = get(older, "/vendor-bills/payment-schedule").get("rows");
        JsonNode dated = row(rows, "documentNumber", number(older, "BILL-7"));
        JsonNode undated = row(rows, "documentNumber", number(older, "BILL-8"));
        assertThat(dated.get("paymentDate").isNull()).isFalse();
        assertThat(undated.get("paymentDate").isNull()).isTrue();
        assertThat(undated.get("bucket").asString()).isEqualTo("later");
        assertThat(rows.get(rows.size() - 1).get("documentNumber")).isEqualTo(undated.get("documentNumber"));

        // the same in the report center: due on no day, so in no list of payments due and in no week of a forecast
        JsonNode upcoming = run(older, "ap.upcoming-payments", "days", "60");
        assertThat(upcoming.toString()).contains(number(older, "BILL-7")).doesNotContain(number(older, "BILL-8"));
        for (String forecast : List.of("ap.payment-forecast", "cash.forecast")) {
            JsonNode weeks = run(older, forecast, "weeks", "4");
            assertThat(weeks).as("this week, four more and what is due on no day").hasSize(6);
            JsonNode apart = weeks.get(5);
            assertThat(apart.get("id").asString()).isEqualTo("UNDATED");
            assertThat(figure(apart, "payments")).isEqualByComparingTo("640000");
            assertThat(apart.get("values").path("closing").isNumber()).as("it moves no cash balance").isFalse();
            // the old bill of 900,000 and 390,000 of the ordinary one, both overdue
            assertThat(figure(weeks.get(0), "payments")).isEqualByComparingTo("1290000");
        }
        JsonNode noDay = run(older, "cash.forecast", "weeks", "4").get(5);
        assertThat(figure(noDay, "receipts")).as("the old debt without a due date").isEqualByComparingTo("750000");
        Shop none = shop();
        assertThat(run(none, "cash.forecast", "weeks", "4")).as("without old balances only the weeks").hasSize(5);
    }

    /** An amount in a row of a report; the forecasts send theirs as text. */
    private static BigDecimal figure(JsonNode row, String column) {
        return new BigDecimal(row.get("values").get(column).asString());
    }

    @Test
    @DisplayName("aged by document date, an old debt counts from the old invoice, or not at all without that date")
    void agedByDocumentDate() {
        LocalDate today = LocalDate.parse(today(moved.books));
        JsonNode dated = aged(moved, "OLD-001");
        assertThat(dated.get("days").asLong()).isEqualTo(ChronoUnit.DAYS.between(lastMonth().minusDays(50), today));
        for (JsonNode unknown : List.of(aged(moved, "OLD-002"), aged(older, "OLD-001"), aged(older, "OLD-002"))) {
            assertThat(unknown.get("days").asLong()).as(unknown.toString()).isZero();
            assertThat(unknown.get("status").asString()).isEqualTo("not due");
        }
        assertThat(aged(older, "OLD-001").get("issueDate").asString()).as("the day it was entered for is still shown")
                .isEqualTo(lastMonth().plusDays(2).toString());
    }

    private JsonNode aged(Shop s, String oldNumber) {
        for (JsonNode r : run(s, "ar.aging-detail", "basis", "DOCUMENT_DATE")) {
            if (oldNumber.equals(r.get("values").path("oldNumber").asString(""))) {
                return r.get("values");
            }
        }
        throw new AssertionError("no " + oldNumber);
    }

    /** The rows of a report as of today with one option. */
    private JsonNode run(Shop s, String report, String option, String value) {
        return okAs(s.books, 200, "POST", "/reports/run/" + report, Map.of("asOf", today(s.books), "options",
                Map.of(option, value))).get("rows");
    }

    @Test
    @DisplayName("customer receivables: money for old balances is collected, but is no part of the collection rate")
    void collectionRate() {
        Shop s = shop();
        cutOff(s.books, lastMonth());
        postOld(s.books, debt(s.partner("Buyer A"), 2_500_000, "OLD-001"));
        LocalDate day = LocalDate.parse(today(s.books));
        String bought = sale(s, "/invoices", "Buyer A", day, day.plusDays(30), s.service, 1, 1_000_000, "invoice 1");
        pay(s, "/payments", "Buyer A", bought, day, 590_000);
        String route = "/sales/report-center/run/customer-receivables?from=" + day + "&to=" + day;
        assertThat(columns(get(s, route))).as("no old balance was paid yet").doesNotContain("collectedOld");
        assertThat(get(s, route).get("rows").get(0).has("collectedOld")).isFalse();

        pay(s, "/payments", "Buyer A", oldInvoice(s, "OLD-001"), day, 2_000_000);
        JsonNode r = get(s, route);
        assertThat(columns(r)).containsSubsequence("collected", "collectedOld", "collectionRate");
        for (JsonNode figures : List.of(row(r.get("rows"), "partnerId", s.partner("Buyer A")), r.get("totals"))) {
            assertThat(figures.get("invoiced").decimalValue()).isEqualByComparingTo("1180000");
            assertThat(figures.get("collected").decimalValue()).isEqualByComparingTo("2590000");
            assertThat(figures.get("collectedOld").decimalValue()).isEqualByComparingTo("2000000");
            assertThat(figures.get("collectionRate").decimalValue()).isEqualByComparingTo("50");
        }
    }

    // ------------------------------------------------------------------ views for BI tools and dashboards

    @Test
    @DisplayName("the reporting views leave old invoices out of sales and mark them where money is owed")
    void views() throws Exception {
        for (Shop s : List.of(moved, older)) {
            String org = s.books.org();
            List<String> old = jdbc.sql("SELECT \"documentNumber\" FROM \"Document\" WHERE \"organizationId\" = ? AND"
                    + " \"sourceType\" = 'opening_balance' ORDER BY 1").param(org).query(String.class).list();
            assertThat(old).hasSize(s == moved ? 2 : 4);
            try (Connection c = flyway.getConfiguration().getDataSource()
                    .getConnection(); Statement st = c.createStatement()) {
                st.execute("SELECT set_config('app.org_id', '" + org + "', false)");
                for (String view : List.of("reporting.sales_lines", "reporting.sales_register", "bi.sales_lines")) {
                    List<String> numbers = column(st, "SELECT DISTINCT \"documentNumber\" FROM " + view
                            + " WHERE \"organizationId\" = '" + org + "'");
                    assertThat(numbers).as(view).isNotEmpty().doesNotContainAnyElementsOf(old);
                }
                assertThat(column(st, "SELECT \"documentNumber\" FROM bi.sales_invoices WHERE \"isOpeningBalance\" AND"
                        + " \"organizationId\" = '" + org
                        + "' UNION ALL SELECT \"documentNumber\" FROM bi.vendor_bills WHERE"
                        + " \"isOpeningBalance\" AND \"organizationId\" = '" + org + "' ORDER BY 1")).isEqualTo(old);
                assertThat(column(st, "SELECT count(*) FROM bi.sales_invoices WHERE \"isOpeningBalance\" IS NULL"))
                        .isEqualTo(List.of("0"));
                assertThat(column(st,
                        "SELECT DISTINCT \"agingBucket\" FROM bi.sales_invoices WHERE \"isOpeningBalance\" AND"
                        + " \"dueDate\" IS NULL AND \"organizationId\" = '" + org + "'")).isEqualTo(List.of("current"));
                String dated = "SELECT DISTINCT \"entryNumber\", \"balanceDate\" FROM %s WHERE \"balanceDate\" IS NOT"
                        + " NULL AND \"organizationId\" = '" + org + "' ORDER BY 1";
                List<String> entries = column(st, dated.formatted("\"JournalEntry\""));
                assertThat(entries).hasSizeGreaterThanOrEqualTo(s == moved ? 4 : 0);
                for (String view : List.of("reporting.journal_lines", "bi.journal_lines")) {
                    assertThat(column(st, dated.formatted(view))).as(view).isEqualTo(entries);
                }
            }
        }
        String csv = new String(file(moved, "/bi/datasets/sales-lines/export.csv?" + last), StandardCharsets.UTF_8);
        assertThat(csv).contains("INV-").doesNotContain("OB-2");
    }

    private static List<String> column(Statement st, String sql) throws Exception {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ trial balances without an opening column

    @Test
    @DisplayName("analytic, branch and group trial balance show old balances apart from the movement")
    void trialBalances() {
        String movement = "110000"; // 380,000 received, 200,000 and 70,000 paid
        String old = "10000000";
        JsonNode analytic = get(moved, "/analytic-dimensions/reports/trial-balance?" + last);
        assertThat(cash(analytic.get("accounts"), "balance")).isEqualByComparingTo(movement);
        assertThat(cash(analytic.get("oldBalances").get("accounts"), "balance")).isEqualByComparingTo(old);
        JsonNode branches = get(moved, "/reports/accounting/consolidated?statement=tb&" + last);
        assertThat(cash(branches.get("rows"), "total")).isEqualByComparingTo(movement);
        assertThat(cash(branches.get("oldBalances"), "total")).isEqualByComparingTo(old);
        okAs(moved.books, 201, "POST", "/intercompany/group", Map.of("name", "Group of " + moved.books.code()));
        JsonNode group = get(moved, "/intercompany/consolidation?statement=tb&" + last);
        assertThat(cash(group.get("rows"), "byCompany", moved.books.org())).isEqualByComparingTo(movement);
        assertThat(cash(group.get("oldBalances"), "byCompany", moved.books.org())).isEqualByComparingTo(old);
        String day = "to=" + thisMonth().minusDays(1);
        for (String asOf : List.of("/analytic-dimensions/reports/trial-balance?" + day,
                "/reports/accounting/consolidated?statement=tb&" + day, "/intercompany/consolidation?statement=tb&"
                + day)) {
            assertThat(get(moved, asOf).has("oldBalances")).as(asOf).isFalse();
        }
        JsonNode atTheEnd = get(moved, "/reports/accounting/consolidated?statement=tb&" + day);
        assertThat(cash(atTheEnd.get("rows"), "total")).as("up to a day everything counts")
                .isEqualByComparingTo("10110000");
        // the older page posts without a balance date: a movement of its day, as before
        assertThat(get(older, "/analytic-dimensions/reports/trial-balance?" + last).has("oldBalances")).isFalse();
    }

    /** The figure at {@code path} on the row of the cash account 1100. */
    private static BigDecimal cash(JsonNode rows, String... path) {
        JsonNode n = row(rows, "code", "1100");
        for (String p : path) {
            n = n.get(p);
        }
        return new BigDecimal(n.asString());
    }

    // ------------------------------------------------------------------ cash, bank, tax

    @Test
    @DisplayName("petty cash: what was in the box at the cut-off is the opening balance, not money put in")
    void pettyCash() {
        String category = jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = 'petty_cash'").query(String.class)
                .single();
        String box = okAs(moved.books, 201, "POST", "/accounts", Map.of("code", "1199", "name", "Box", "categoryId",
                category)).get("id").asString();
        String fund = okAs(moved.books, 201, "POST", "/petty-cash-funds", Map.of("name", "Box", "accountId", box,
                "custodianId", moved.books.ownerId(), "floatAmount", 500_000)).get("id").asString();
        old(moved, start(lastMonth(), KAMPALA), box, 120_000);
        JsonNode st = get(moved, "/petty-cash-funds/" + fund + "/statement?" + last);
        assertThat(st.get("openingBalance").asString()).isEqualTo("120000");
        assertThat(st.get("oldBalances").asString()).isEqualTo("120000");
        assertThat(st.get("lines")).isEmpty();
        assertThat(st.get("closingBalance").asString()).isEqualTo("120000");
        assertThat(get(moved, "/petty-cash-funds/" + fund + "/statement?" + thisOne).has("oldBalances")).as(
                "it was entered last month").isFalse();
    }

    @Test
    @DisplayName("bank reconciliation: the balance at the cut-off is no line that the bank still has to show")
    void bank() {
        String bank = account(moved.books.org(), "1100");
        // receipts and payments are matched as such; of the ledger only the expense paid by journal is left to match
        assertThat(get(moved, "/bank-reconciliation/ledger-items?bankAccountId=" + bank).toString())
                .contains("\"-70000\"").doesNotContain("10000000");
        okAs(moved.books, 200, "POST", "/bank-reconciliation/import", Map.of("bankAccountId", bank, "currencyCode",
                "UGX", "lines", List.of(Map.of("postedAt", lastMonth().toString(), "externalRef", "TRF-1",
                "description", "Transfer in", "amount", 10_000_000))));
        JsonNode matched = okAs(moved.books, 200, "POST", "/bank-reconciliation/match?bankAccountId=" + bank,
                Map.of("signed", true));
        assertThat(matched.get("matched").asInt()).as("same day, same amount, but no movement: " + matched).isZero();
    }

    @Test
    @DisplayName("withholding tax still owed for the old books does not disturb the comparison with the certificates")
    void withholding() {
        String payable = mapped(moved.books.org(), "withholding_payable");
        old(moved, start(lastMonth(), KAMPALA), payable, -60_000);
        JsonNode r = get(moved, "/withholding-certificates/report?direction=issued&" + last);
        assertThat(r.get("glMovement").asString()).isEqualTo("0");
        assertThat(r.get("glDifference").asString()).isEqualTo("0");
    }

    // ------------------------------------------------------------------ audit

    @Test
    @DisplayName("suspicious entries: a large balance from the old books does not hide what is unusual in the business")
    void unusualEntries() {
        Shop s = shop();
        cutOff(s.books, lastMonth());
        for (int i = 0; i < 24; i++) {
            expense(s, lastMonth().plusDays(1 + i % 20), 1_000 + i);
        }
        expense(s, lastMonth().plusDays(6), 90_000);
        JsonNode before = suspicious(s);
        assertThat(large(before)).containsExactly("90000");
        oldBank(s, start(lastMonth(), KAMPALA), 10_000_000);
        JsonNode after = suspicious(s);
        assertThat(after.get("meta").get("largeThreshold")).as("the usual size of an entry")
                .isEqualTo(before.get("meta").get("largeThreshold"));
        assertThat(large(after)).as("still found, and the old balance is listed too").containsExactlyInAnyOrder("90000",
                "10000000");
    }

    private void expense(Shop s, LocalDate day, int amount) {
        postManualJe(s.books, day.toString(), List.of(JeLine.dr("5200", amount), JeLine.cr("1100", amount)));
    }

    private JsonNode suspicious(Shop s) {
        return okAs(s.books, 200, "POST", "/reports/run/audit.anomalies", Map.of("from", lastMonth().toString(), "to",
                thisMonth().minusDays(1).toString(), "limit", 500));
    }

    private static List<String> large(JsonNode report) {
        List<String> out = new ArrayList<>();
        for (JsonNode r : report.get("rows")) {
            if (r.get("values").path("flags").asString("").contains("unusually large")) {
                out.add(r.get("values").get("amount").asString());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode get(Shop s, String path) {
        return okAs(s.books, 200, "GET", path, null);
    }

    private String oldInvoice(Shop s, String reference) {
        return jdbc.sql("SELECT id FROM \"Document\" WHERE \"organizationId\" = ? AND reference = ? AND"
                + " \"sourceType\" = 'opening_balance'").params(s.books.org(), reference).query(String.class).single();
    }

    private String number(Shop s, String reference) {
        return jdbc.sql("SELECT \"documentNumber\" FROM \"Document\" WHERE \"organizationId\" = ? AND reference = ? AND"
                + " \"sourceType\" = 'opening_balance'").params(s.books.org(), reference).query(String.class).single();
    }

    private static JsonNode row(JsonNode list, String field, String value) {
        List<String> have = new ArrayList<>();
        for (JsonNode r : list) {
            if (value.equals(r.path(field).asString(""))) {
                return r;
            }
            have.add(r.path(field).asString(""));
        }
        throw new AssertionError("no " + field + " " + value + " in " + have);
    }

    private static List<String> columns(JsonNode report) {
        List<String> out = new ArrayList<>();
        report.get("columns").forEach(c -> out.add(c.get("key").asString()));
        return out;
    }

    private static String kpi(JsonNode report, String key) {
        return row(report.get("kpis"), "key", key).get("value").asString();
    }

    private String pdf(Shop s, String path) throws Exception {
        return new PdfTextExtractor(new PdfReader(file(s, path))).getTextFromPage(1);
    }

    private byte[] file(Shop s, String path) throws Exception {
        HttpResponse<byte[]> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1"
                + path)).header("Authorization", "Bearer " + s.books.token()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(res.statusCode()).as(path).isEqualTo(200);
        return res.body();
    }
}
