package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108, step 6a: old balances of suppliers, bank, cash, taxes and other accounts, with exact figures. Customers are
 * in OpeningBalanceEntryIT.
 */
class OpeningBalanceAreasIT extends OpeningMigrationFixtures {

    // ------------------------------------------------------------------ everything together

    @Test
    @DisplayName("a whole company in one entry: equity is what it has less what it owes, and nothing moved this month")
    void wholeCompany() {
        Books b = migrating();
        String debtor = customer(b, "Debtor Ltd");
        String creditor = supplier(b, "Creditor Ltd");
        String loan = newAccount(b, "2550", "Bank loan", "non_current_liability");
        String tax = mapped(b.org(), "tax_payable");
        List<Map<String, Object>> all = List.of(debt(debtor, 5_000_000, "OLD-1"),
                advance(customer(b, "Prepaid Ltd"), 1_000_000, "not_declared"), owed(creditor, 3_000_000, "B-1"),
                paidAhead(supplier(b, "Paid Ahead Ltd"), 500_000), on(b, "bank", "1200", "debit", 10_000_000),
                on(b, "cash", "1100", "debit", 800_000), on("account", loan, "credit", 6_000_000),
                on("tax", tax, "credit", 900_000));
        Map<String, Object> body = new LinkedHashMap<>(Map.of("lines", all));

        JsonNode preview = good(as(b, "POST", "/opening-balances/preview", body));
        assertThat(preview.get("valid").asBoolean()).as(preview.toString()).isTrue();
        Map<String, String> shown = new TreeMap<>();
        preview.get("journal").forEach(row -> {
            boolean debit = row.hasNonNull("debit");
            shown.put((debit ? "Dr " : "Cr ") + row.get("code").asString(), number(row.get(debit ? "debit"
                    : "credit")));
        });
        JsonNode totals = preview.get("totals");
        assertThat(List.of(number(totals.get("assets")), number(totals.get("liabilities")))).containsExactly("16300000",
                "10900000");

        JsonNode posted = approve(b, good(moneyAs(b, "POST", ENTRIES, body)));
        assertThat(posted.get("status").asString()).isEqualTo("posted");
        Map<String, BigDecimal> sums = new TreeMap<>();
        posted.get("lines").forEach(line -> journal(journalId(line)).forEach(text -> {
            int cut = text.lastIndexOf(' ');
            sums.merge(text.substring(0, cut), new BigDecimal(text.substring(cut + 1)), BigDecimal::add);
        }));
        Map<String, String> written = new TreeMap<>();
        sums.forEach((account, amount) -> written.put(account, plain(amount)));
        assertThat(shown).as("what the preview shows is what is posted").isEqualTo(written);
        posted.get("lines").forEach(line -> {
            Map<String, Object> entry = header(journalId(line));
            assertThat(at(entry.get("balanceDate"))).isEqualTo(start(cutOffDay(), KAMPALA));
            assertThat(at(entry.get("postingDate"))).isEqualTo(start(cutOffDay(), KAMPALA));
            assertThat(entry.get("journal")).isEqualTo("OPENING");
        });

        assertThat(Map.of("1300", balance(b, "1300"), depositCode(b), balance(b, depositCode(b)), "2100", balance(b,
                "2100"), "1200", balance(b, "1200"), "1100", balance(b, "1100"), "2550", balance(b, "2550"),
                codeOf(tax), balance(b, codeOf(tax)))).containsExactlyInAnyOrderEntriesOf(Map.of("1300", "5000000",
                        depositCode(b), "-1000000", "2100", "-2500000", "1200", "10000000", "1100", "800000", "2550",
                        "-6000000", codeOf(tax), "-900000"));
        assertThat(balance(b, "3900")).as("16,300,000 less 10,900,000").isEqualTo("-5400000");
        ledgerIsSound(b);

        okAs(b, 201, "POST", "/reports/accounting/rebuild-snapshots", null);
        JsonNode tie = okAs(b, 200, "GET", "/reports/accounting/tieout", null);
        assertThat(tie.get("arBalanced").asBoolean() && tie.get("apBalanced").asBoolean()).as(tie.toString()).isTrue();
        assertThat(number(tie.get("apDetails").get("glBalance"))).isEqualTo("2500000");

        String month = "from=" + cutOffDay() + "&to=" + today(b);
        JsonNode trial = okAs(b, 200, "GET", "/reports/accounting/trial-balance?" + month, null);
        assertThat(trial.get("rows")).as("nothing moved this month").allSatisfy(r -> assertThat(number(r.get("debit"))
                + number(r.get("credit"))).as(r.toString()).isEqualTo("00"));
        assertThat(trial.get("oldBalances").get("balanced").asBoolean()).isTrue();
        assertThat(trial.get("oldBalances").get("rows").size()).isEqualTo(8);
    }

    @Test
    @DisplayName("the VAT of the first month is settled without the VAT still owed from before")
    void oldTax() {
        Books b = migrating();
        String vat = vat(b);
        String tax = mapped(b.org(), "tax_payable");
        postOld(b, on("tax", tax, "credit", 900_000));
        String c = customer(b, "Taxed Ltd");
        String id = good(moneyAs(b, "POST", "/invoices", Map.of("partnerId", c, "issueDate", today(b), "lines",
                List.of(Map.of("description", "Sale", "quantity", 1, "unitPrice", 1_000_000, "taxId", vat)))))
                .get("id").asString();
        good(moneyAs(b, "POST", "/invoices/" + id + "/post", Map.of()));

        assertThat(balance(b, codeOf(tax))).as("both are owed").isEqualTo("-1080000");
        assertThat(number(okAs(b, 200, "GET", "/tax-settlements/preview?from=" + cutOffDay() + "&to=" + today(b), null)
                .get("outputTax"))).isEqualTo("180000");
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ what a supplier is owed

    @Test
    @DisplayName("an old bill is an open bill, may be due before the cut-off date, and is paid like any other")
    void supplierDebt() {
        Books b = migrating();
        String s = supplier(b, "Old Bills Ltd");
        LocalDate due = cutOffDay().minusDays(12);
        JsonNode posted = postOld(b, with(with(owed(s, 800_000, "B-17"), "oldDate", due.minusDays(30)), "dueDate", due),
                owed(s, 200_000, "B-18"));
        JsonNode line = line(posted, 1);
        String number = posted.get("number").asString() + "-1";
        assertThat(line.get("document").get("number").asString()).isEqualTo(number);
        assertThat(line.get("document").get("type").asString()).isEqualTo("vendor_bill");
        assertThat(journal(journalId(line))).containsExactly("Dr 3900 800000", "Cr 2100 800000");

        String bill = document(posted, 1);
        JsonNode d = okAs(b, 200, "GET", "/vendor-bills/" + bill, null);
        assertThat(d.get("status").asString()).isEqualTo("posted");
        assertThat(d.get("reference").asString()).isEqualTo("B-17");
        assertThat(d.get("dueDate").asString()).startsWith(due.toString());

        good(paySupplier(b, s, 300_000, bill));
        assertThat(open(b, bill)).isEqualTo("500000");
        assertThat(refused(400, tryReverse(b, posted, id(line)))).contains(number);
        assertThat(balance(b, "2100")).isEqualTo("-700000");
        ledgerIsSound(b);

        JsonNode page = okAs(b, 200, "GET", "/opening-balances/suppliers/" + s, null);
        assertThat(figures(page.get("debt"), "total", "paid", "credited", "left")).containsExactly("1000000", "300000",
                "0", "700000");
        assertThat(figures(page.get("debt").get("overdue"), "amount")).containsExactly("500000");
        assertThat(page.get("advance").isNull()).isTrue();
        assertThat(kinds(page)).containsExactly("opened", "opened", "payment");
    }

    @Test
    @DisplayName("what became of an old bill in dollars: paid, raised by a debit note, written off; it adds up to the"
            + " cent")
    void stepsOfABill() {
        Books b = migrating();
        String s = supplier(b, "Cents Ltd");
        BigDecimal rate = new BigDecimal("3712.35");
        JsonNode posted = postOld(b, with(with(owed(s, new BigDecimal("1250.75"), "B-USD"), "currencyCode", "USD"),
                "exchangeRate", rate));
        String bill = document(posted, 1);
        good(moneyAs(b, "POST", "/supplier-payments", Map.of("partnerId", s, "paymentDate", today(b), "amount",
                new BigDecimal("600.25"), "paymentMethod", "cash", "currencyCode", "USD", "exchangeRate", rate,
                "allocations", List.of(Map.of("documentId", bill, "amount", new BigDecimal("600.25"))))));
        good(moneyAs(b, "POST", "/vendor-bills/" + bill + "/write-off", Map.of("amount", new BigDecimal("0.55"),
                "reason", "Not worth asking")));
        JsonNode page = okAs(b, 200, "GET", "/opening-balances/suppliers/" + s, null);
        // The payment counts from noon of its day, the write-off from its own moment: before noon the write-off comes first,
        // and the rounded cent falls on the other step. The total and what is left are the same.
        boolean paidFirst = kinds(page).equals(List.of("opened", "payment", "write_off"));
        assertThat(kinds(page)).containsExactlyInAnyOrder("opened", "payment", "write_off").startsWith("opened");
        // 1,250.75, then 650.50, then 649.95 x 3,712.35 = 2,412,841.8825
        assertThat(figures(page.get("debt"), "total", "paid", "credited", "left")).containsExactly("4643221.76",
                paidFirst ? "2228338.08" : "2228338.09", paidFirst ? "2041.8" : "2041.79", "2412841.88");
        assertThat(page.get("debt").has("other") || page.get("debt").has("added")).isFalse();

        String local = supplier(b, "Raised Ltd");
        JsonNode second = postOld(b, owed(local, 1_000_000, "B-2"));
        JsonNode note = okAs(b, 201, "POST", "/procurement/debit-notes", Map.of("direction", "inbound", "partnerId",
                local, "documentId", document(second, 1), "reason", "price_adjustment", "lines", List.of(Map.of(
                        "description", "Price raised", "quantity", 1, "unitPrice", 40_000))));
        good(moneyAs(b, "PATCH", "/procurement/debit-notes/" + note.get("id").asString() + "/post", null));
        page = okAs(b, 200, "GET", "/opening-balances/suppliers/" + local, null);
        assertThat(figures(page.get("debt"), "total", "added", "paid", "credited", "left")).containsExactly("1000000",
                "40000", "0", "0", "1040000");
        assertThat(kinds(page)).containsExactly("opened", "debit_note");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an old bill and an old advance in dollars, used at another rate: the difference is of today, and what"
            + " came from the old books stays as it was")
    void anotherRate() {
        Books b = migrating();
        String s = supplier(b, "Rates Ltd");
        JsonNode posted = postOld(b, usd(owed(s, 1_000, "B-1"), 3_700), usd(paidAhead(s, 400), 3_700));
        assertThat(balance(b, "2100")).as("600 dollars at 3,700").isEqualTo("-2220000");
        good(moneyAs(b, "POST", "/supplier-payments", Map.of("partnerId", s, "paymentDate", today(b), "amount", 1_000,
                "paymentMethod", "cash", "currencyCode", "USD", "exchangeRate", 3_800, "allowOverpayment", true,
                "allocations", List.of(Map.of("documentId", document(posted, 1), "amount", 1_000)))));
        assertThat(open(b, document(posted, 1))).isEqualTo("0");
        assertThat(balance(b, "2100")).as("only the advance is left").isEqualTo("1480000");
        JsonNode page = okAs(b, 200, "GET", "/opening-balances/suppliers/" + s, null);
        assertThat(figures(page.get("debt"), "total", "paid", "left")).as("at the rate of the old bill")
                .containsExactly("3700000", "3700000", "0");

        good(rate(b, "USD", "UGX", today(b), "3800"));
        String later = good(moneyAs(b, "POST", "/vendor-bills", Map.of("partnerId", s, "issueDate", today(b),
                "currencyId", "USD", "lines", List.of(Map.of("accountId", account(b.org(), "5200"), "description",
                        "New purchase", "quantity", 1, "unitPrice", 400))))).get("id").asString();
        good(moneyAs(b, "POST", "/vendor-bills/" + later + "/post", Map.of()));
        String advance = id(line(posted, 2).get("payment"));
        good(moneyAs(b, "POST", "/payments/" + advance + "/allocations", Map.of("allocations", List.of(Map.of(
                "documentId", later, "amount", 400)))));
        assertThat(List.of(open(b, later), balance(b, "2100"))).containsExactly("0", "0");
        assertThat(balance(b, "3900")).as("600 dollars at 3,700, as on the first day").isEqualTo("2220000");
        ledgerIsSound(b);

        good(moneyAs(b, "POST", "/payments/" + advance + "/void", Map.of("reason", "Never paid")));
        assertThat(List.of(open(b, later), balance(b, "2100"), balance(b, "3900"))).as("the new bill is open again, at"
                + " its own rate").containsExactly("400", "-1520000", "3700000");
        assertThat(line(entry(b, id(posted)), 2).get("status").asString()).isEqualTo("reversed");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("records that were merged are one supplier in the figures; somebody who is both counts on both sides")
    void mergedSuppliers() {
        Books b = migrating();
        List<String> records = List.of(supplier(b, "Kintu"), supplier(b, "Kintu Ltd"), supplier(b, "Kintu & Co"));
        records.forEach(s -> postOld(b, owed(s, 100, "B-1")));
        String both = supplier(b, "Buys And Sells Ltd");
        jdbc.sql("UPDATE \"Partner\" SET \"isCustomer\" = true WHERE id = ?").param(both).update();
        postOld(b, owed(both, 10, "B-1"), debt(both, 7, "OLD-1"));
        for (int i = 0; i < 2; i++) {
            jdbc.sql("UPDATE \"Partner\" SET \"mergedIntoPartnerId\" = ? WHERE id = ?").params(records.get(i + 1),
                    records.get(i)).update();
        }
        assertThat(figures(okAs(b, 200, "GET", "/opening-balances/summary", null), "customers", "receivables",
                "suppliers", "payables")).containsExactly("1", "7", "2", "310");
        assertThat(figures(okAs(b, 200, "GET", "/opening-balances/suppliers/" + records.get(2), null).get("debt"),
                "count", "total")).containsExactly("3", "300");
        assertThat(figures(okAs(b, 200, "GET", "/opening-balances/customers/" + both, null).get("debt"), "total"))
                .containsExactly("7");
    }

    @Test
    @DisplayName("the approval of supplier bills does not hold an old bill up")
    void billApproval() {
        Books b = migrating();
        okAs(b, 201, "POST", "/approval-workflows", Map.of("name", "Bills", "entityType", "supplier_bill_approval",
                "steps", List.of(Map.of("stepOrder", 1, "name", "Step 1", "approverPermissions",
                        List.of("opening_balance:close"), "requiredCount", 1))));
        JsonNode posted = postOld(b, owed(supplier(b, "Approved Ltd"), 100_000, "B-1"));
        assertThat(okAs(b, 200, "GET", "/vendor-bills/" + document(posted, 1), null).get("status").asString())
                .isEqualTo("posted");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("voiding an old bill on its own page reverses its line, and its number is free again")
    void voidedAsABill() {
        Books b = migrating();
        String s = supplier(b, "Voided Ltd");
        JsonNode posted = postOld(b, owed(s, 100_000, "B-1"), owed(s, 50_000, "B-2"));
        good(moneyAs(b, "POST", "/vendor-bills/" + document(posted, 1) + "/cancel", Map.of("reason", "Paid long ago")));

        JsonNode now = entry(b, id(posted));
        assertThat(now.get("status").asString()).as("the other line stands").isEqualTo("posted");
        assertThat(line(now, 1).get("status").asString()).isEqualTo("reversed");
        assertThat(line(now, 1).get("reversal").get("reason").asString()).isEqualTo("Voided as a bill");
        assertThat(line(now, 2).get("status").asString()).isEqualTo("posted");
        assertThat(balance(b, "2100")).isEqualTo("-50000");
        postOld(b, owed(s, 90_000, "B-1"));
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("the same old bill is taken once per supplier, whatever way it was entered")
    void sameBill() {
        Books b = company(KAMPALA);
        String s = supplier(b, "Same Bill Ltd");
        // the older page, before the cut-off date is set
        good(moneyAs(b, "POST", "/opening-balances", Map.of("date", cutOffDay().minusDays(1).toString(), "suppliers",
                List.of(Map.of("partnerId", s, "amount", 70_000, "reference", "B-9")))));
        cutOff(b, cutOffDay());

        assertThat(refused(400, tryEnter(b, owed(s, 70_000, "b - 9")))).contains("The old bill b - 9 of Same Bill Ltd"
                + " was entered already");
        JsonNode first = enter(b, owed(s, 10_000, "B-1"));
        assertThat(refused(400, tryEnter(b, owed(s, 10_000, "B-1")))).contains(first.get("number").asString());
        enter(b, owed(supplier(b, "Another Ltd"), 10_000, "B-1"));
        assertThat(refused(400, tryEnter(b, owed(s, 5_000, null)))).contains("Same Bill Ltd has an old debt already");
        JsonNode onTop = enter(b, with(owed(s, 5_000, null), "addToExisting", true));
        approve(b, onTop);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a customer is no supplier, and an account of theirs is not asked for")
    void whoseBalance() {
        Books b = migrating();
        assertThat(refused(400, tryEnter(b, owed(customer(b, "Only Buys Ltd"), 10, "B-1")))).contains(
                "Only Buys Ltd is not a supplier");
        assertThat(refused(400, tryEnter(b, with(owed(supplier(b, "Named Account Ltd"), 10, "B-1"), "accountId",
                account(b.org(), "2100"))))).contains("names no account");
        assertThat(refused(400, tryEnter(b, with(paidAhead(supplier(b, "Asked VAT Ltd"), 10), "vat", Map.of("status",
                "unknown"))))).contains("Only an advance of a customer");
    }

    // ------------------------------------------------------------------ what a supplier got in advance

    @Test
    @DisplayName("an old advance pays a later bill; it is no payment of this month, and is given back when voided")
    void supplierAdvance() {
        Books b = migrating();
        String s = supplier(b, "Advance Ltd");
        JsonNode posted = postOld(b, with(paidAhead(s, 1_000_000), "reference", "PV-3"));
        JsonNode line = line(posted, 1);
        assertThat(journal(journalId(line))).containsExactly("Dr 2100 1000000", "Cr 3900 1000000");
        assertThat(number(line.get("payment").get("available"))).isEqualTo("1000000");
        String payment = line.get("payment").get("id").asString();
        ledgerIsSound(b);
        for (String report : List.of("cash.payments", "cash.payment-methods", "ap.payment-history")) {
            assertThat(amounts(b, report)).as(report + ": nothing was paid").isEmpty();
        }

        String bill = bill(b, s, 1_500_000);
        good(moneyAs(b, "POST", "/payments/" + payment + "/allocations", Map.of("allocations", List.of(Map.of(
                "documentId", bill, "amount", 600_000)))));
        assertThat(open(b, bill)).isEqualTo("900000");
        assertThat(balance(b, "2100")).isEqualTo("-500000");
        ledgerIsSound(b);
        JsonNode page = okAs(b, 200, "GET", "/opening-balances/suppliers/" + s, null);
        assertThat(figures(page.get("advance"), "total", "used", "refunded", "left")).containsExactly("1000000",
                "600000", "0", "400000");
        assertThat(page.get("debt").isNull()).as("the new bill is no old debt").isTrue();
        assertThat(kinds(page)).containsExactly("opened", "used");

        assertThat(refused(400, tryReverse(b, posted))).contains("600,000 of it was used on");
        good(moneyAs(b, "POST", "/payments/" + payment + "/void", Map.of("reason", "Never paid")));
        assertThat(open(b, bill)).isEqualTo("1500000");
        JsonNode now = entry(b, id(posted));
        assertThat(now.get("status").asString()).isEqualTo("reversed");
        assertThat(line(now, 1).get("reversal").get("reason").asString()).isEqualTo("Voided as a payment");
        assertThat(balance(b, "3900")).isEqualTo("0");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("nothing of it was bought or paid now, and equal old amounts do not look like duplicates; the number"
            + " of an old bill still does")
    void neitherBoughtNorPaid() {
        Books b = migrating();
        String s = supplier(b, "Equal Amounts Ltd");
        postOld(b, paidAhead(s, 500), with(paidAhead(s, 500), "addToExisting", true), owed(s, 700, "B-1"), owed(s, 700,
                "B-2"));
        assertThat(figures(okAs(b, 200, "GET", "/procurement/analytics/dashboard", null).get("kpis"), "billed",
                "paid")).containsExactly("0", "0");
        assertThat(okAs(b, 200, "GET", "/reports/dashboard-activity", null).get("data")).extracting(i -> i.get("type")
                .asString()).containsOnly("journal_entry");
        assertThat(paymentsForBi(b)).isEmpty();
        for (String report : List.of("audit.duplicate-bills", "audit.duplicate-payments")) {
            assertThat(okAs(b, 200, "POST", "/reports/run/" + report, Map.of("from", cutOffDay().toString(), "to",
                    today(b))).get("rows")).as(report).isEmpty();
        }

        assertThat(good(newBill(b, s, 700, "N-1")).has("warnings")).as("the same amount says nothing").isFalse();
        assertThat(refused(409, newBill(b, s, 900, "b 1"))).contains("Duplicate bill").contains("(ref B-1)");
        good(moneyAs(b, "POST", "/supplier-payments", Map.of("partnerId", s, "paymentDate", today(b), "amount", 30,
                "paymentMethod", "cash")));
        assertThat(paymentsForBi(b)).as("only what was paid now").containsExactly("30");
        ledgerIsSound(b);
    }

    /** What the BI tool sees of the payments; it reads as the owner of the database, not as the application. */
    private List<String> paymentsForBi(Books b) {
        try (Connection c = flyway.getConfiguration().getDataSource().getConnection(); PreparedStatement st = c
                .prepareStatement("SELECT amount FROM bi.payments WHERE \"organizationId\" = ? ORDER BY amount")) {
            st.setString(1, b.org());
            List<String> out = new ArrayList<>();
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    out.add(plain(rs.getBigDecimal(1)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Write a bill of today and post it. */
    private Res newBill(Books b, String supplier, Object amount, String reference) {
        String id = good(moneyAs(b, "POST", "/vendor-bills", Map.of("partnerId", supplier, "issueDate", today(b),
                "reference", reference, "lines", List.of(Map.of("accountId", account(b.org(), "5200"), "description",
                        "New purchase", "quantity", 1, "unitPrice", amount))))).get("id").asString();
        return moneyAs(b, "POST", "/vendor-bills/" + id + "/post", Map.of());
    }

    @Test
    @DisplayName("an old bill paid from an old advance: one step in the supplier's history, and no money")
    void advanceOnOldBill() {
        Books b = migrating();
        String s = supplier(b, "Both Ltd");
        JsonNode posted = postOld(b, owed(s, 400_000, "B-1"), paidAhead(s, 150_000));
        good(moneyAs(b, "POST", "/payments/" + line(posted, 2).get("payment").get("id").asString() + "/allocations",
                Map.of("allocations", List.of(Map.of("documentId", document(posted, 1), "amount", 150_000)))));
        JsonNode page = okAs(b, 200, "GET", "/opening-balances/suppliers/" + s, null);
        assertThat(figures(page.get("debt"), "total", "paid", "left")).containsExactly("400000", "150000", "250000");
        assertThat(figures(page.get("advance"), "total", "used", "left")).containsExactly("150000", "150000", "0");
        assertThat(kinds(page)).containsExactlyInAnyOrder("opened", "opened", "advance", "used");
        assertThat(refused(400, tryReverse(b, posted, id(line(posted, 1))))).contains(posted.get("number").asString());
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ bank, cash and other accounts

    @Test
    @DisplayName("an account stands on the side the user says; money is never less than nothing in cash")
    void sides() {
        Books b = migrating();
        JsonNode posted = postOld(b, on(b, "bank", "1200", "credit", 250_000), on(b, "cash", "1100", "debit", 40_000));
        assertThat(journal(journalId(line(posted, 1)))).containsExactly("Cr 1200 250000", "Dr 3900 250000");
        assertThat(line(posted, 1).get("side").asString()).isEqualTo("credit");
        assertThat(line(posted, 1).get("accountCode").asString()).isEqualTo("1200");
        assertThat(balance(b, "3900")).isEqualTo("210000");
        assertThat(refused(400, tryEnter(b, on(b, "cash", "1100", "credit", 5)))).contains("less than nothing");
        assertThat(refused(400, tryEnter(b, with(on(b, "bank", "1200", "debit", 5), "side", null)))).contains(
                "Say whether the company has this or owes it");
        assertThat(refused(400, tryEnter(b, on(b, "account", "1200", "debit", 5)))).contains("is entered as a bank"
                + " account");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("accounts whose amounts are kept one by one, equity and profit and loss take no old total")
    void refusedAccounts() {
        Books b = migrating();
        String org = b.org();
        Map<String, String> why = new LinkedHashMap<>();
        why.put("1300", "enter it for each customer");
        why.put("2100", "enter it for each supplier");
        why.put("1400", "holds the stock");
        why.put("1600", "holds the fixed assets");
        why.put(codeOf(mapped(org, "gift_card_liability")), "is for gift cards");
        why.put("3100", "is equity");
        why.put("3900", "is equity");
        why.put("2400", "is for sales that are not earned yet");
        why.put("1500", "is for stock that is on its way");
        why.put("1460", "is for projects");
        why.put("2486", "is for contracts of projects");
        Map.of("project_wip", newAccount(b, "1460", "Project Work in Progress", "current_asset"),
                "subcontract_clearing", newAccount(b, "2486", "Subcontract Valuation Clearing",
                        "current_liability")).forEach((key, id) ->
                jdbc.sql("INSERT INTO \"AccountMapping\" (id, \"organizationId\", key, \"accountId\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?, now())").params(UUID.randomUUID().toString(), org, key, id).update());
        why.put("5200", "is not a balance sheet account");
        String asks = newAccount(b, "1850", "Prepaid rent of the branches", "current_asset");
        jdbc.sql("INSERT INTO \"AccountDimensionRule\" (id, \"organizationId\", \"accountId\", dimension, rule) VALUES"
                + " (?, ?, ?, 'costCenter', 'required')").params(UUID.randomUUID().toString(), org, asks).update();
        why.put("1850", "asks for a cost center with every entry");
        for (Map.Entry<String, String> e : why.entrySet()) {
            assertThat(refused(400, tryEnter(b, on(b, "account", e.getKey(), "debit", 100)))).as(e.getKey())
                    .contains(e.getValue());
        }
        List<String> offered = new ArrayList<>();
        okAs(b, 200, "GET", "/opening-balances/accounts", null).forEach(a -> offered.add(a.get("code").asString() + " "
                + a.get("area").asString() + " " + a.get("side").asString()));
        assertThat(offered).contains("1100 cash debit", "1200 bank debit", codeOf(mapped(org, "tax_payable"))
                + " tax credit");
        assertThat(offered.stream().map(o -> o.substring(0, o.indexOf(' ')))).doesNotContainAnyElementsOf(why.keySet());
        assertThat(rows(b).get("OpeningBalanceLine")).isZero();
    }

    @Test
    @DisplayName("a second balance on an account needs a tick, and the older page counts")
    void sameAccount() {
        Books b = company(KAMPALA);
        good(moneyAs(b, "POST", "/opening-balances", Map.of("date", cutOffDay().minusDays(1).toString(), "accounts",
                List.of(Map.of("accountId", account(b.org(), "1200"), "debit", 90_000)))));
        cutOff(b, cutOffDay());
        assertThat(refused(400, tryEnter(b, on(b, "bank", "1200", "debit", 10_000)))).contains("has an old balance"
                + " already: 90,000 UGX");
        JsonNode preview = good(as(b, "POST", "/opening-balances/preview", lines(with(on(b, "bank", "1200", "debit",
                10_000), "addToExisting", true))));
        assertThat(preview.get("valid").asBoolean()).as(preview.toString()).isTrue();
        assertThat(preview.get("warnings").toString()).contains("90,000 UGX already");
        enter(b, on(b, "cash", "1100", "debit", 10_000));
        assertThat(refused(400, tryEnter(b, on(b, "cash", "1100", "debit", 20_000)))).contains("has an old balance"
                + " already");
    }

    @Test
    @DisplayName("a dollar account is entered in dollars, and its journal keeps them")
    void dollars() {
        Books b = migrating();
        String usd = newAccount(b, "1210", "Bank USD", "bank");
        jdbc.sql("UPDATE \"Account\" SET \"currencyId\" = 'USD' WHERE id = ?").param(usd).update();
        assertThat(refused(400, tryEnter(b, on("bank", usd, "debit", 1_000)))).contains("is kept in USD");
        Map<String, Object> line = with(with(on("bank", usd, "debit", 1_000), "currencyCode", "USD"), "exchangeRate",
                3_700);
        JsonNode posted = postOld(b, line);
        assertThat(journal(journalId(line(posted, 1)))).containsExactly("Dr 1210 3700000", "Cr 3900 3700000");
        assertThat(jdbc.sql("SELECT l.debit FROM \"JournalLine\" l WHERE l.\"journalEntryId\" = ? AND l.\"accountId\""
                + " = ? AND l.\"currencyId\" = 'USD'").params(journalId(line(posted, 1)), usd).query(BigDecimal.class)
                .single()).isEqualByComparingTo("1000");
        assertThat(refused(400, tryEnter(b, with(with(on(b, "bank", "1200", "debit", 10), "currencyCode", "USD"),
                "exchangeRate", 3_700)))).contains("is kept in UGX");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a day that is closed for one account only: a settled VAT period, a reconciled bank")
    void closedForOneAccount() {
        Books b = company(KAMPALA);
        LocalDate moved = cutOffDay().minusMonths(1);
        LocalDate last = cutOffDay().minusDays(1);
        monthlyPeriods(b, moved, cutOffDay());
        cutOff(b, moved);
        String tax = mapped(b.org(), "tax_payable");
        String sale = good(moneyAs(b, "POST", "/invoices", Map.of("partnerId", customer(b, "Taxed Ltd"), "issueDate",
                moved.plusDays(3).toString(), "lines", List.of(Map.of("description", "Sale", "quantity", 1, "unitPrice",
                        1_000_000, "taxId", vat(b)))))).get("id").asString();
        good(moneyAs(b, "POST", "/invoices/" + sale + "/post", Map.of()));
        JsonNode settled = okAs(b, 200, "POST", "/tax-settlements", Map.of("from", moved.toString(), "to",
                last.toString()));
        assertThat(number(settled.get("outputTax"))).isEqualTo("180000");
        String usual = account(b.org(), "1200");
        good(moneyAs(b, "POST", "/bank-reconciliation/statement", Map.of("bankAccountId", usual, "asOf",
                last.toString(), "closingBalance", 0)));

        String debtor = customer(b, "Not Closed Ltd");
        assertThat(posted(b, moved, debt(debtor, 10_000, "OLD-1"))).as("receivables are open").isEqualTo(moved);
        assertThat(posted(b, moved, on(b, "cash", "1100", "debit", 20_000))).isEqualTo(moved);
        LocalDate today = LocalDate.parse(today(b));
        assertThat(posted(b, moved, on("tax", tax, "credit", 900_000))).as("VAT was settled").isEqualTo(today);
        assertThat(posted(b, moved, on("bank", usual, "debit", 5_000_000))).as("bank was reconciled").isEqualTo(today);
        assertThat(balance(b, codeOf(tax))).as("the old debt beside the settled VAT, which is not paid yet").isEqualTo(
                "-1080000");
        assertThat(number(okAs(b, 200, "GET", "/tax-settlements/preview?from=" + cutOffDay() + "&to=" + today, null)
                .get("outputTax"))).as("nor is it VAT of the month it was entered in").isEqualTo("0");
        ledgerIsSound(b);
    }

    /** Preview and post one balance: both name the same posting day, and the balance date is the day of the move. */
    private LocalDate posted(Books b, LocalDate moved, Map<String, Object> line) {
        JsonNode preview = good(as(b, "POST", "/opening-balances/preview", lines(line)));
        assertThat(preview.get("valid").asBoolean()).as(preview.toString()).isTrue();
        Map<String, Object> entry = header(journalId(line(postOld(b, line), 1)));
        assertThat(at(entry.get("balanceDate"))).isEqualTo(start(moved, KAMPALA));
        LocalDate day = at(entry.get("postingDate")).atZone(ZoneId.of(KAMPALA)).toLocalDate();
        assertThat(preview.get("postingDate").asString()).as("the preview says so").isEqualTo(day.toString());
        return day;
    }

    @Test
    @DisplayName("the journal of an old balance is reversed with its line, not on its own")
    void onlyWithItsLine() {
        Books b = migrating();
        JsonNode posted = postOld(b, on(b, "bank", "1200", "debit", 70_000), on(b, "cash", "1100", "debit", 30_000));
        String journal = journalId(line(posted, 1));
        assertThat(refused(400, moneyAs(b, "POST", "/journal-entries/" + journal + "/reverse", Map.of("description",
                "Wrong")))).contains(posted.get("number").asString()).contains(id(posted));
        assertThat(okAs(b, 200, "GET", "/journal-entries/" + journal, null).get("sourceDocument").get("path")
                .asString()).isEqualTo("/opening-balances/" + id(posted));
        String bank = id(line(posted, 1));
        assertThat(refused(409, moneyAs(b, "POST", "/opening-balances/" + bank + "/reverse", Map.of("reason",
                "Wrong")))).as("the route of the older page").contains(posted.get("number").asString()
                        + " is reversed in its own entry");
        ledgerIsSound(b);

        JsonNode now = good(tryReverse(b, posted, bank));
        assertThat(line(now, 1).get("status").asString()).isEqualTo("reversed");
        assertThat(line(now, 2).get("status").asString()).isEqualTo("posted");
        assertThat(balance(b, "1200")).isEqualTo("0");
        assertThat(balance(b, "3900")).isEqualTo("-30000");
        postOld(b, on(b, "bank", "1200", "debit", 75_000));
        ledgerIsSound(b);

        jdbc.sql("UPDATE \"OpeningBalanceLine\" SET status = 'reversed' WHERE id = ?").param(id(line(posted, 2)))
                .update();
        assertThat(check(b, LedgerIntegrityService.OPENING_BALANCES).toString()).as("the nightly check")
                .contains("the line of the entry says something else");
    }

    // ------------------------------------------------------------------ the cash of a till

    @Test
    @DisplayName("the cash of a till is posted and taken back between two shifts, never while one is open")
    void cashOfATill() {
        Books b = migrating();
        JsonNode till = okAs(b, 201, "POST", "/cash-registers", Map.of("code", "T1", "name", "Till 1"));
        String drawer = till.get("defaultAccountId").asString();
        Map<String, Object> cash = on("cash", drawer, "debit", 300_000);
        assertThat(warnings(b, null, cash)).as("no shift so far").isEmpty();
        JsonNode waiting = enter(b, cash);

        String shift = openShift(b, id(till), 50_000);
        String open = "A shift is open on till T1, and it counts everything that goes through " + codeOf(drawer);
        assertThat(warnings(b, waiting, cash)).singleElement().asString().startsWith(open).endsWith("It can be posted"
                + " once that shift is closed.");
        assertThat(refused(409, tryApprove(b, waiting))).startsWith(open).endsWith("Close that shift first.");
        assertThat(entry(b, id(waiting)).get("status").asString()).isEqualTo("waiting_approval");
        closeShift(b, shift, 50_000);

        assertThat(warnings(b, waiting, cash)).singleElement().asString().contains("came from 1900 ").endsWith("enter"
                + " it there instead, or it counts twice.");
        JsonNode posted = approve(b, waiting);
        shift = openShift(b, id(till), 350_000);
        assertThat(refused(409, tryReverse(b, posted))).endsWith("Close that shift first.");
        closeShift(b, shift, 350_000);
        good(tryReverse(b, posted));
        assertThat(balance(b, codeOf(drawer))).as("what was counted at the first shift").isEqualTo("50000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("the drawer a till has for dollars is one too, and the next shift opens with the old dollars in it")
    void dollarsOfATill() {
        Books b = migrating();
        okAs(b, 200, "PUT", "/pos/till-rates/policy", Map.of("requireApproval", false));
        okAs(b, 200, "PUT", "/pos/till-currencies/USD", Map.of());
        okAs(b, 201, "POST", "/pos/till-rates", Map.of("currencyCode", "USD", "buyRate", 3_650, "sellRate", 3_750,
                "reason", "Rate of the day"));
        String till = okAs(b, 201, "POST", "/cash-registers", Map.of("code", "T2", "name", "Till 2")).get("id")
                .asString();
        String drawer = good(moneyAs(b, "POST", "/accounts/cash-flow", Map.of("code", "1190", "name", "Dollars of till"
                + " 2", "accountType", "cash", "currencyId", "USD"))).get("id").asString();
        okAs(b, 200, "PUT", "/pos/till-currencies/USD/drawers/" + till, Map.of("accountId", drawer));
        JsonNode waiting = enter(b, usd(on("cash", drawer, "debit", 120), 3_700));
        String shift = openShift(b, till, 0);
        assertThat(refused(409, tryApprove(b, waiting))).contains("A shift is open on till T2");
        closeShift(b, shift, 0);
        approve(b, waiting);
        JsonNode row = okAs(b, 200, "GET", "/pos/reports/currency-takings?fromDate=" + cutOffDay().minusDays(1)
                + "&toDate=" + today(b), null).get("rows").get(0);
        assertThat(Stream.of("date", "opening", "taken", "other", "closing", "matches").map(k -> row.get(k).asString()))
                .as("there when the day began, not booked past the till").containsExactly(cutOffDay().toString(), "120",
                        "0", "0", "120", "true");

        shift = openShift(b, till, 0);
        assertThat(jdbc.sql("SELECT \"openingFloat\" FROM \"CashSessionCurrency\" WHERE \"cashSessionId\" = ?")
                .param(shift).query(BigDecimal.class).single()).isEqualByComparingTo("120");
        ledgerIsSound(b);
    }

    /** Open a shift; what is in the drawer beyond the ledger comes from cash clearing. */
    private String openShift(Books b, String till, int counted) {
        return id(good(moneyAs(b, "POST", "/cash-sessions/open", Map.of("cashRegisterId", till, "openingFloat",
                counted, "autoAdjust", true))));
    }

    private void closeShift(Books b, String shift, int counted) {
        good(moneyAs(b, "POST", "/cash-sessions/close", Map.of("sessionId", shift, "closingCounted", counted)));
    }

    /** What the preview has to say about a line, of an entry that waits or of a new one. */
    private List<String> warnings(Books b, JsonNode waiting, Map<String, Object> line) {
        Map<String, Object> body = lines(line);
        if (waiting != null) {
            body.put("entryId", id(waiting));
        }
        JsonNode preview = good(as(b, "POST", "/opening-balances/preview", body));
        assertThat(preview.get("valid").asBoolean()).as(preview.toString()).isTrue();
        List<String> out = new ArrayList<>();
        preview.get("warnings").forEach(w -> out.add(w.get("message").asString()));
        return out;
    }

    // ------------------------------------------------------------------ taking back

    @Test
    @DisplayName("once the move is finished nothing is entered or taken back, on whatever page; an old bill can still"
            + " be paid")
    void finished() {
        Books b = migrating();
        String s = supplier(b, "Finished Ltd");
        JsonNode posted = postOld(b, owed(s, 1_000, "B-1"), paidAhead(s, 500), on(b, "bank", "1200", "debit", 2_000));
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("UPDATE \"OpeningBalanceMigration\" SET status = 'finished' WHERE \"organizationId\" = ?")
                    .param(b.org()).update();
        });
        Map<String, Object> reason = Map.of("reason", "x");
        for (Res r : List.of(tryEnter(b, owed(s, 5, "B-2")), tryReverse(b, posted, id(line(posted, 3))), moneyAs(b,
                "POST", "/vendor-bills/" + document(posted, 1) + "/cancel", reason), moneyAs(b, "POST", "/payments/"
                        + id(line(posted, 2).get("payment")) + "/void", reason))) {
            assertThat(refused(409, r)).contains("is finished");
        }
        good(paySupplier(b, s, 400, document(posted, 1)));
        assertThat(balance(b, "2100")).as("600 of the bill, less the advance").isEqualTo("-100");
        assertThat(balance(b, "1200")).isEqualTo("2000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("where two people are asked for, whoever entered or approved a balance does not take it back alone, on"
            + " whatever page")
    void takenBackByAnother() {
        Books b = migrating();
        String[] may = {"opening_balance:create", "opening_balance:approve", "journal_entry:reverse", "expense:cancel",
                "payment:void", "invoice:cancel"};
        Books maker = person(b, may);
        Books third = person(b, may);
        String s = supplier(b, "Two Persons Ltd");
        JsonNode posted = approve(b, enter(maker, owed(s, 1_000, "B-1"), paidAhead(s, 400), debt(customer(b,
                "Theirs Ltd"), 50, "OLD-1"), on(b, "cash", "1100", "debit", 100), on(b, "bank", "1200", "debit",
                        200)));
        String rules = "/approval-controls/sod-rules/";
        for (String pair : List.of("document_reversal", "journal_reversal")) {
            okAs(b, 200, "PUT", rules + pair, Map.of("isActive", true));
        }
        List<String> pages = List.of("/vendor-bills/" + document(posted, 1) + "/cancel", "/payments/" + id(line(posted,
                2).get("payment")) + "/void", "/invoices/" + document(posted, 3) + "/cancel");
        Map<String, Object> reason = Map.of("reason", "Wrong list");
        for (Books who : List.of(maker, b)) {
            for (String page : pages) {
                assertThat(refused(403, moneyAs(who, "POST", page, reason))).as(page).contains("Separation of duties");
            }
            assertThat(refused(403, tryReverse(who, posted, id(line(posted, 4))))).contains("Separation of duties");
        }
        assertThat(entry(b, id(posted)).get("lines")).allSatisfy(l -> assertThat(l.get("status").asString())
                .isEqualTo("posted"));
        pages.forEach(page -> good(moneyAs(third, "POST", page, reason)));
        okAs(b, 200, "PUT", rules + "document_reversal", Map.of("isActive", false));
        assertThat(refused(403, tryReverse(maker, posted, id(line(posted, 4))))).as("such a line is a journal entry,"
                + " and those have a rule of their own").contains("Separation of duties");
        assertThat(good(tryReverse(third, posted)).get("status").asString()).isEqualTo("reversed");
        assertThat(balance(b, "3900")).isEqualTo("0");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an entry with every kind of balance is reversed as a whole; nothing is left behind")
    void reverseAll() {
        Books b = migrating();
        JsonNode posted = postOld(b, debt(customer(b, "R1 Ltd"), 10_000, "OLD-1"), advance(customer(b, "R2 Ltd"),
                20_000, "not_declared"), owed(supplier(b, "R3 Ltd"), 30_000, "B-1"), paidAhead(supplier(b, "R4 Ltd"),
                40_000),
                on(b, "bank", "1200", "debit", 50_000), on(b, "cash", "1100", "debit", 60_000),
                on("tax", mapped(b.org(), "tax_payable"), "credit", 70_000));
        JsonNode now = good(tryReverse(b, posted));
        assertThat(now.get("status").asString()).isEqualTo("reversed");
        now.get("lines").forEach(l -> assertThat(l.get("status").asString()).isEqualTo("reversed"));
        for (String code : List.of("1300", depositCode(b), "2100", "1200", "1100", codeOf(mapped(b.org(),
                "tax_payable")), "3900")) {
            assertThat(balance(b, code)).as(code).isEqualTo("0");
        }
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("the company at a glance counts customers, suppliers, money and other accounts apart")
    void summary() {
        Books b = migrating();
        String s = supplier(b, "Glance Ltd");
        postOld(b, debt(customer(b, "Glance Buyer Ltd"), 100, "OLD-1"), owed(s, 200, "B-1"), owed(s, 300, "B-2"),
                paidAhead(s, 50), on(b, "bank", "1200", "credit", 400), on(b, "cash", "1100", "debit", 1_000),
                on("tax", mapped(b.org(), "tax_payable"), "credit", 70), on("account", newAccount(b, "1850", "Deposit"
                        + " with the landlord", "non_current_asset"), "debit", 5_000));
        JsonNode at = okAs(b, 200, "GET", "/opening-balances/summary", null);
        assertThat(figures(at, "customers", "receivables", "suppliers", "payables", "supplierAdvances", "accounts",
                "money", "otherAssets", "otherLiabilities")).containsExactly("1", "100", "1", "500", "50", "4", "600",
                        "5000", "70");
        JsonNode list = okAs(b, 200, "GET", ENTRIES, null).get("data").get(0);
        assertThat(figures(list, "customerDebt", "supplierDebt", "supplierAdvance", "assets", "liabilities"))
                .containsExactly("100", "500", "50", "6150", "970");
        assertThat(okAs(b, 200, "GET", "/opening-balances", null).get("documents")).as("the list of the older page")
                .isEmpty();
        assertThat(okAs(b, 200, "GET", "/opening-balances", null).get("entries")).isEmpty();
    }

    // ------------------------------------------------------------------ help

    static Map<String, Object> owed(String supplier, Object amount, String reference) {
        return with(debt(supplier, amount, reference), "area", "supplier_debt");
    }

    static Map<String, Object> paidAhead(String supplier, Object amount) {
        return with(debt(supplier, amount), "area", "supplier_advance");
    }

    static Map<String, Object> on(String area, String account, String side, Object amount) {
        return new LinkedHashMap<>(Map.of("area", area, "accountId", account, "side", side, "amount", amount));
    }

    static Map<String, Object> usd(Map<String, Object> line, Object rate) {
        return with(with(line, "currencyCode", "USD"), "exchangeRate", rate);
    }

    private Map<String, Object> on(Books b, String area, String code, String side, Object amount) {
        return on(area, account(b.org(), code), side, amount);
    }

    private String newAccount(Books b, String code, String name, String category) {
        String id = jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = ? ORDER BY id LIMIT 1").param(category)
                .query(String.class).single();
        return okAs(b, 201, "POST", "/accounts", Map.of("code", code, "name", name, "categoryId", id)).get("id")
                .asString();
    }

    private String codeOf(String accountId) {
        return jdbc.sql("SELECT code FROM \"Account\" WHERE id = ?").param(accountId).query(String.class).single();
    }

    /** A bill of today, posted; returns its id. */
    private String bill(Books b, String supplier, Object amount) {
        String id = good(moneyAs(b, "POST", "/vendor-bills", Map.of("partnerId", supplier, "issueDate", today(b),
                "lines", List.of(Map.of("accountId", account(b.org(), "5200"), "description", "New purchase",
                        "quantity", 1, "unitPrice", amount))))).get("id").asString();
        good(moneyAs(b, "POST", "/vendor-bills/" + id + "/post", Map.of()));
        return id;
    }

    /** What is still to be paid on a bill. */
    private String open(Books b, String bill) {
        return number(okAs(b, 200, "GET", "/vendor-bills/" + bill, null).get("amountResidual"));
    }

    private Res paySupplier(Books b, String supplier, Object amount, String bill) {
        return moneyAs(b, "POST", "/supplier-payments", Map.of("partnerId", supplier, "paymentDate", today(b), "amount",
                amount, "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", bill, "amount", amount))));
    }

    /** The amounts a report of payments lists for this month. */
    private List<String> amounts(Books b, String report) {
        JsonNode answer = okAs(b, 200, "POST", "/reports/run/" + report, Map.of("from", cutOffDay().toString(), "to",
                today(b)));
        List<String> out = new ArrayList<>();
        Set<String> columns = Set.of("amount", "payments");
        answer.get("rows").forEach(r -> columns.stream().filter(c -> r.get("values").hasNonNull(c))
                .forEach(c -> out.add(number(r.get("values").get(c)))));
        out.removeIf("0"::equals);
        return out;
    }

    private static String document(JsonNode entry, int line) {
        return line(entry, line).get("document").get("id").asString();
    }

    private static String number(JsonNode n) {
        return plain(new BigDecimal(n.asString()));
    }

    private static List<String> figures(JsonNode n, String... fields) {
        return List.of(fields).stream().map(f -> number(n.get(f))).toList();
    }

    private static List<String> kinds(JsonNode page) {
        List<String> out = new ArrayList<>();
        page.get("history").forEach(e -> out.add(e.get("kind").asString()));
        return out;
    }
}
