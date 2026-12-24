package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108: old debts and advances of customers, with exact figures. Who may do what is in OpeningBalanceApprovalIT.
 */
class OpeningBalanceEntryIT extends OpeningMigrationFixtures {

    // ------------------------------------------------------------------ debts

    @Test
    @DisplayName("owes us 2,500,000: the preview shows journal and dates, and writes nothing")
    void preview() {
        Books b = migrating();
        String c = customer(b, "Preview Ltd");
        Map<String, Long> before = rows(b);

        JsonNode p = good(as(b, "POST", "/opening-balances/preview", lines(debt(c, 2_500_000))));

        assertThat(p.get("valid").asBoolean()).as(p.toString()).isTrue();
        assertThat(p.get("problems")).isEmpty();
        assertThat(p.get("journal")).hasSize(2);
        assertThat(p.get("journal").get(0).get("code").asString()).isEqualTo("1300");
        assertThat(p.get("journal").get(0).get("debit").asString()).isEqualTo("2500000");
        assertThat(p.get("journal").get(1).get("code").asString()).isEqualTo("3900");
        assertThat(p.get("journal").get(1).get("credit").asString()).isEqualTo("2500000");
        assertThat(p.get("cutOffDate").asString()).isEqualTo(cutOffDay().toString());
        assertThat(Instant.parse(p.get("balanceDate").asString())).isEqualTo(start(cutOffDay(), KAMPALA));
        assertThat(p.get("canPostNow").asBoolean()).isTrue();
        assertThat(p.get("postingDate").asString()).isEqualTo(cutOffDay().toString());
        assertThat(p.get("totals").get("customerDebt").asString()).isEqualTo("2500000");
        assertThat(rows(b)).as("the preview wrote something").isEqualTo(before);
    }

    @Test
    @DisplayName("what the preview shows is what is posted: debts, an advance and dollars in one entry")
    void previewIsWhatIsPosted() {
        Books b = migrating();
        String c = customer(b, "Shown Ltd");
        var debt = debt(c, 2_500_000, "OLD-1");
        var cents = debt(customer(b, "Shown Cents Ltd"), new BigDecimal("1000.55"));
        var dollars = with(with(debt(c, new BigDecimal("12.34"), "OLD-2"), "currencyCode", "USD"), "exchangeRate",
                new BigDecimal("3712.513"));
        var advance = with(advance(customer(b, "Shown Advance Ltd"), 1_000_000, "not_declared"), "reference", "REC-1");

        JsonNode preview = good(as(b, "POST", "/opening-balances/preview", lines(debt, cents, dollars, advance)));
        Map<String, String> shown = new TreeMap<>();
        preview.get("journal").forEach(row -> {
            boolean debit = row.hasNonNull("debit");
            shown.put((debit ? "Dr " : "Cr ") + row.get("code").asString(), plain(new BigDecimal(row.get(debit ? "debit"
                    : "credit").asString())));
        });

        JsonNode posted = postOld(b, debt, cents, dollars, advance);
        Map<String, BigDecimal> sums = new TreeMap<>();
        posted.get("lines").forEach(line -> journal(journalId(line)).forEach(text -> {
            int cut = text.lastIndexOf(' ');
            sums.merge(text.substring(0, cut), new BigDecimal(text.substring(cut + 1)), BigDecimal::add);
        }));
        Map<String, String> written = new TreeMap<>();
        sums.forEach((account, amount) -> written.put(account, plain(amount)));
        assertThat(shown).isEqualTo(written).containsOnlyKeys("Dr 1300", "Cr 3900", "Dr 3900", "Cr " + depositCode(b))
                .containsEntry("Dr 3900", "1000000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("three old invoices become three open items; 750,000 paid leaves 1,750,000")
    void threeOldInvoices() {
        Books b = migrating();
        String c = customer(b, "Three Invoices Ltd");
        LocalDate cutOff = cutOffDay();
        LocalDate old = cutOff.minusDays(40);
        LocalDate due = cutOff.minusDays(10);

        JsonNode waiting = enter(b, with(with(debt(c, 1_000_000, "OLD-001"), "oldDate", old), "dueDate", due),
                debt(c, 750_000, "OLD-002"), debt(c, 750_000, "OLD-003"));
        String number = "OB-" + cutOff.getYear() + "-00001";
        assertThat(waiting.get("number").asString()).isEqualTo(number);
        assertThat(waiting.get("customerDebt").asString()).isEqualTo("2500000");
        assertThat(journalEntries(b)).as("nothing is posted before the approval").isZero();
        assertThat(lockedThrough(b)).as("nor are the books locked").isNull();

        JsonNode posted = approve(b, waiting);
        assertThat(posted.get("status").asString()).isEqualTo("posted");
        assertThat(posted.get("approvedByName").asString()).isEqualTo("Owner");
        List<Integer> amounts = List.of(1_000_000, 750_000, 750_000);
        for (int i = 1; i <= 3; i++) {
            JsonNode line = line(posted, i);
            String amount = String.valueOf(amounts.get(i - 1));
            assertThat(line.get("status").asString()).isEqualTo("posted");
            assertThat(line.get("document").get("number").asString()).isEqualTo(number + "-" + i);
            assertThat(line.get("document").get("amountResidual").asString()).isEqualTo(amount);
            assertThat(journal(journalId(line))).containsExactly("Dr 1300 " + amount, "Cr 3900 " + amount);
            Map<String, Object> entry = header(journalId(line));
            assertThat(at(entry.get("postingDate"))).isEqualTo(start(cutOff, KAMPALA));
            assertThat(at(entry.get("balanceDate"))).isEqualTo(start(cutOff, KAMPALA));
            assertThat(entry.get("journal")).isEqualTo("OPENING");
            assertThat(entry.get("journalType")).isEqualTo("opening");
            assertThat(entry.get("description")).isEqualTo("Opening balance " + number + "-" + i + " (OLD-00" + i
                    + ")");
        }
        Map<String, Object> document = document(line(posted, 1));
        assertThat(document.get("reference")).isEqualTo("OLD-001");
        assertThat(at(document.get("issueDate"))).as("the tie-out reads the document date")
                .isEqualTo(start(cutOff, KAMPALA));
        assertThat(document.get("dueDate").toString()).startsWith(due.toString());
        assertThat(line(posted, 1).get("oldDate").asString()).isEqualTo(old.toString());
        assertThat(lockedThrough(b)).isEqualTo(cutOff.minusDays(1).toString());

        good(moneyAs(b, "POST", "/payments", Map.of("partnerId", c, "paymentDate", today(b), "amount", 750_000,
                "paymentMethod", "cash", "allocations", List.of(Map.of("documentId",
                        line(posted, 2).get("document").get("id").asString(), "amount", 750_000)))));
        assertThat(balance(b, "1300")).isEqualTo("1750000");
        assertThat(balance(b, "3900")).isEqualTo("-2500000");
        assertThat(okAs(b, 200, "GET", "/reports/ar/customers/" + c + "/statement", null).get("closingBalance")
                .asString()).isEqualTo("1750000");
        JsonNode now = entry(b, id(posted));
        assertThat(line(now, 2).get("document").get("amountResidual").asString()).isEqualTo("0");
        assertThat(line(now, 3).get("document").get("amountResidual").asString()).isEqualTo("750000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an amount in cents, which old books may hold, is posted as it is")
    void cents() {
        Books b = migrating();
        JsonNode posted = postOld(b, debt(customer(b, "Cents Ltd"), new BigDecimal("1000.55")));
        assertThat(journal(journalId(line(posted, 1)))).containsExactly("Dr 1300 1000.55", "Cr 3900 1000.55");
        assertThat(line(posted, 1).get("document").get("amountResidual").asString()).isEqualTo("1000.55");
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ advances

    @Test
    @DisplayName("paid 1,000,000 in advance, no VAT declared: a deposit that pays the next invoice")
    void advanceWithoutVat() {
        Books b = migrating();
        String c = customer(b, "Advance Ltd");
        JsonNode posted = postOld(b, with(advance(c, 1_000_000, "not_declared"), "reference", "REC-9"));
        JsonNode line = line(posted, 1);
        assertThat(journal(journalId(line))).containsExactly("Dr 3900 1000000", "Cr " + depositCode(b) + " 1000000");
        assertThat(at(header(journalId(line)).get("balanceDate"))).isEqualTo(start(cutOffDay(), KAMPALA));
        String deposit = line.get("deposit").get("id").asString();
        JsonNode d = okAs(b, 200, "GET", "/customer-deposits/" + deposit, null);
        assertThat(d.get("source").asString()).isEqualTo("opening_balance");
        assertThat(d.get("number").asString()).isEqualTo(posted.get("number").asString() + "-1");
        assertThat(d.get("receivedDate").asString()).startsWith(cutOffDay().toString());
        ledgerIsSound(b);

        String invoice = invoice(b, c, 2_360_000);
        good(moneyAs(b, "POST", "/customer-deposits/" + deposit + "/apply", Map.of("documentId", invoice)));
        assertThat(okAs(b, 200, "GET", "/invoices/" + invoice, null).get("amountResidual").asString())
                .isEqualTo("1360000");
        assertThat(balance(b, "1300")).isEqualTo("1360000");
        assertThat(balance(b, depositCode(b))).isEqualTo("0");
        assertThat(refused(400, tryReverse(b, posted))).contains("1000000 of it was already used");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an advance whose VAT is not known cannot be used or refunded until somebody decides")
    void unknownVat() {
        Books b = migrating();
        String c = customer(b, "Unknown VAT Ltd");
        JsonNode posted = postOld(b, advance(c, 500_000, "unknown"));
        String deposit = line(posted, 1).get("deposit").get("id").asString();
        String invoice = invoice(b, c, 800_000);
        Map<String, Object> apply = Map.of("documentId", invoice);
        assertThat(refused(400, moneyAs(b, "POST", "/customer-deposits/" + deposit + "/apply", apply)))
                .contains("not known whether its VAT was already declared");
        assertThat(refused(400, moneyAs(b, "POST", "/customer-deposits/" + deposit + "/refund", Map.of("paymentMethod",
                "cash", "reason", "Wants it back")))).contains("not known whether its VAT was already declared");
        assertThat(refused(400, moneyAs(b, "POST", "/customer-deposits/" + deposit + "/void", Map.of("reason",
                "Wrong")))).contains("comes from the old books");

        String vat = ENTRIES + "/" + id(posted) + "/lines/" + id(line(posted, 1)) + "/vat";
        assertThat(moneyAs(b, "POST", vat, Map.of("status", "declared")).status()).as("changes what was posted")
                .isEqualTo(400);
        JsonNode decided = good(moneyAs(b, "POST", vat, Map.of("status", "not_declared")));
        assertThat(line(decided, 1).get("vat").get("status").asString()).isEqualTo("not_declared");
        assertThat(line(decided, 1).get("vat").get("decidedById").asString()).isEqualTo(b.ownerId());
        good(moneyAs(b, "POST", "/customer-deposits/" + deposit + "/apply", apply));
        assertThat(balance(b, "1300")).isEqualTo("300000");
        assertThat(refused(400, moneyAs(b, "POST", vat, Map.of("status", "not_applicable")))).contains("already used");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("VAT already declared: refused while switched off; switched on, 847,458 is posted and not used like"
            + " money")
    void declaredVat() {
        Books b = migrating();
        String c = customer(b, "Declared VAT Ltd");
        String tax = vat(b);
        Map<String, Object> evidence = new LinkedHashMap<>(Map.of("status", "declared", "taxId", tax, "amount", 152_542,
                "invoiceNumber", "OLD-TI-44", "month", cutOffDay().minusMonths(1).toString().substring(0, 7)));
        Map<String, Object> line = with(advance(c, 1_000_000, "declared"), "vat", evidence);

        assertThat(refused(400, tryEnter(b, line))).contains("needs the written approval of a tax accountant");
        switches.set(true, true, false);
        try {
            assertThat(refused(400, tryEnter(b, with(line, "vat", with(evidence, "amount", 180_000)))))
                    .contains("the VAT in 1,000,000 is 152,542.37, not 180,000");
            assertThat(refused(400, tryEnter(b, with(line, "vat", Map.of("status", "declared"))))).contains("Choose the"
                    + " VAT rate").contains("and 2 more to correct");
            assertThat(refused(400, tryEnter(b, with(line, "vat", with(evidence, "month", today(b).substring(0, 7))))))
                    .contains("is not before the cut-off date");
            assertThat(refused(400, tryEnter(b, with(with(line, "currencyCode", "USD"), "exchangeRate", 3_700))))
                    .contains("An advance in USD whose VAT was already declared cannot be entered");

            JsonNode posted = postOld(b, line);
            assertThat(journal(journalId(line(posted, 1)))).containsExactly("Dr 3900 847458",
                    "Cr " + depositCode(b) + " 847458");
            assertThat(line(posted, 1).get("amount").asString()).isEqualTo("1000000");
            assertThat(line(posted, 1).get("vat").get("invoiceNumber").asString()).isEqualTo("OLD-TI-44");
            String deposit = line(posted, 1).get("deposit").get("id").asString();
            assertThat(refused(400, moneyAs(b, "POST", "/customer-deposits/" + deposit + "/apply", Map.of("documentId",
                    invoice(b, c, 2_000_000))))).contains("deducted on the final invoice together with its VAT");
            assertThat(balance(b, "2200")).as("the VAT account is not touched").isEqualTo("0");
            ledgerIsSound(b);
        } finally {
            switches.set(true, false, false);
        }
    }

    // ------------------------------------------------------------------ the same balance twice

    @Test
    @DisplayName("an old invoice is accepted once per customer, however it is typed, until it is cancelled or reversed")
    void sameInvoiceTwice() {
        Books b = migrating();
        String c = customer(b, "Twice Ltd");
        String other = customer(b, "Another Ltd");
        assertThat(refused(400, tryEnter(b, debt(c, 100, "OLD-001"), debt(c, 200, "old - 001")))).startsWith("Line 2: ")
                .contains("Line 1 is the same old invoice");

        JsonNode first = enter(b, debt(c, 1_000_000, "OLD-001"));
        Map<String, Object> again = with(debt(c, 1_000_000, " old-001 "), "addToExisting", true);
        assertThat(refused(400, tryEnter(b, again))).contains("The old invoice old-001 of Twice Ltd was entered"
                + " already, in " + first.get("number").asString());
        // As copied from a spreadsheet: a space that does not break, a longer dash, a mark nobody sees.
        assertThat(refused(400, tryEnter(b, debt(c, 1_000_000, "\u00a0OLD\u2013001\u200b")))).contains(
                "was entered already");
        assertThat(tryEnter(b, debt(other, 5, "OLD-001")).status()).as("another customer's number").isEqualTo(201);
        assertThat(tryEnter(b, debt(c, 5, "OLD/001")).status()).as("another number").isEqualTo(201);

        good(moneyAs(b, "POST", ENTRIES + "/" + id(first) + "/cancel", Map.of("reason", "Wrong customer")));
        JsonNode second = postOld(b, again);
        assertThat(refused(400, tryEnter(b, again))).contains(second.get("number").asString());
        good(tryReverse(b, second));
        assertThat(postOld(b, again).get("status").asString()).isEqualTo("posted");
        assertThat(balance(b, "1300")).isEqualTo("1000000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a second old total, or a total next to old invoices, needs \"add to the existing balance\"")
    void secondTotal() {
        Books b = migrating();
        String c = customer(b, "Totals Ltd");
        postOld(b, debt(c, 400_000));
        assertThat(refused(400, tryEnter(b, debt(c, 100_000)))).contains("Totals Ltd has an old debt already: 400,000"
                + " UGX").contains("add to the existing balance");
        assertThat(refused(400, tryEnter(b, debt(c, 100_000, "OLD-9")))).contains("add to the existing balance");
        JsonNode added = postOld(b, with(debt(c, 100_000), "addToExisting", true));
        assertThat(balance(b, "1300")).isEqualTo("500000");
        assertThat(id(added)).isNotNull();
        // The other side of the customer's account is a different question.
        postOld(b, advance(c, 30_000, "not_applicable"));

        JsonNode p = good(as(b, "POST", "/opening-balances/preview", lines(with(debt(c, 1), "addToExisting", true))));
        assertThat(p.get("valid").asBoolean()).isTrue();
        assertThat(p.get("warnings").toString()).contains("Totals Ltd has old debts of 500,000 UGX already");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("balances posted the direct way before the cut-off date was set count in the duplicate check")
    void postedTheDirectWayBefore() {
        Books b = company(KAMPALA);
        String c = customer(b, "Before Ltd");
        String total = customer(b, "Before Total Ltd");
        JsonNode before = good(moneyAs(b, "POST", "/opening-balances", Map.of("date", cutOffDay().toString(),
                "customers", List.of(Map.of("partnerId", c, "amount", 1_000_000, "reference", "OLD-001"),
                        Map.of("partnerId", total, "amount", 70_000)))));
        cutOff(b, cutOffDay());
        assertThat(refused(400, tryEnter(b, with(debt(c, 1_000_000, "OLD 001"), "reference", "old-001"))))
                .contains("was entered already, in " + before.get("invoices").get(0).get("documentNumber").asString());
        assertThat(refused(400, tryEnter(b, debt(total, 70_000)))).contains("has an old debt already: 70,000 UGX");
        assertThat(tryEnter(b, debt(c, 5, "OLD-002")).status()).isEqualTo(201);

        assertThat(refused(409, moneyAs(b, "POST", "/opening-balances", Map.of("date", cutOffDay().toString(),
                "customers", List.of(Map.of("partnerId", c, "amount", 5)))))).contains("enter them as an opening"
                + " balance entry");
    }

    // ------------------------------------------------------------------ reversal

    @Test
    @DisplayName("one line and then the rest are reversed: every account back to zero, both entries stay in the ledger")
    void reversal() {
        Books b = migrating();
        String c = customer(b, "Reversal Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000_000, "OLD-001"), debt(c, 750_000, "OLD-002"), with(advance(c, 90_000,
                "not_applicable"), "reference", "REC-1"));
        String second = id(line(posted, 2));

        JsonNode partly = good(tryReverse(b, posted, second));
        assertThat(partly.get("status").asString()).isEqualTo("posted");
        assertThat(line(partly, 2).get("status").asString()).isEqualTo("reversed");
        assertThat(line(partly, 2).get("reversal").get("reason").asString()).isEqualTo("Wrong list");
        assertThat(line(partly, 2).get("document").get("status").asString()).isEqualTo("cancelled");
        assertThat(balance(b, "1300")).isEqualTo("1000000");
        String reversal = (String) header(journalId(line(posted, 2))).get("reversedEntryId");
        assertThat(journal(reversal)).containsExactly("Cr 1300 750000", "Dr 3900 750000");
        assertThat(at(header(reversal).get("balanceDate"))).as("a reversal keeps the balance date")
                .isEqualTo(start(cutOffDay(), KAMPALA));
        assertThat(refused(409, tryReverse(b, posted, second))).contains("was reversed already");
        ledgerIsSound(b);

        JsonNode whole = good(tryReverse(b, posted));
        assertThat(whole.get("status").asString()).isEqualTo("reversed");
        assertThat(whole.get("reversalReason").asString()).isEqualTo("Wrong list");
        for (String account : List.of("1300", "3900", depositCode(b))) {
            assertThat(balance(b, account)).as(account).isEqualTo("0");
        }
        assertThat(journalEntries(b)).as("three entries and their three reversals").isEqualTo(6);
        assertThat(refused(409, tryReverse(b, posted))).contains("is reversed");
        assertThat(line(whole, 3).get("deposit").get("status").asString()).isEqualTo("void");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("nothing is reversed while a payment stands against one of the lines; the direct route refuses"
            + " entries")
    void paidIsNotReversed() {
        Books b = migrating();
        String c = customer(b, "Paid Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000_000, "OLD-001"), debt(c, 750_000, "OLD-002"));
        String document = line(posted, 2).get("document").get("id").asString();
        JsonNode payment = good(moneyAs(b, "POST", "/payments", Map.of("partnerId", c, "paymentDate", today(b),
                "amount", 50_000, "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", document,
                        "amount", 50_000)))));
        assertThat(refused(400, tryReverse(b, posted))).contains(posted.get("number").asString() + "-2");
        assertThat(balance(b, "1300")).as("the first line is not reversed either").isEqualTo("1700000");
        assertThat(refused(409, moneyAs(b, "POST", "/opening-balances/" + id(posted) + "/reverse", Map.of("reason",
                "x")))).contains(posted.get("number").asString() + " is reversed in its own entry");
        String entry = journalId(line(posted, 1));
        assertThat(as(b, "POST", "/journal-entries/" + entry + "/reverse", null).status()).as("not behind its back")
                .isEqualTo(400);

        good(moneyAs(b, "POST", "/payments/" + payment.get("id").asString() + "/void", Map.of("reason", "Bounced")));
        assertThat(good(tryReverse(b, posted)).get("status").asString()).isEqualTo("reversed");
        assertThat(balance(b, "1300")).isEqualTo("0");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an old invoice cancelled on its own reverses its line and gives its number free")
    void cancelledAsAnInvoice() {
        Books b = migrating();
        String c = customer(b, "Cancelled Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000_000, "OLD-001"), debt(c, 750_000, "OLD-002"));
        for (int i = 1; i <= 2; i++) {
            good(moneyAs(b, "POST", "/invoices/" + line(posted, i).get("document").get("id").asString() + "/cancel",
                    Map.of("reason", "Was paid in the old system")));
            JsonNode now = entry(b, id(posted));
            assertThat(line(now, i).get("status").asString()).isEqualTo("reversed");
            assertThat(now.get("status").asString()).isEqualTo(i == 1 ? "posted" : "reversed");
        }
        assertThat(balance(b, "1300")).isEqualTo("0");
        assertThat(tryEnter(b, debt(c, 1_000_000, "OLD-001")).status()).isEqualTo(201);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a credit note on an old invoice belongs to its own day: revenue, never Opening Balance Equity")
    void creditNote() {
        Books b = migrating();
        String c = customer(b, "Credit Note Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000_000, "OLD-001"));
        String document = line(posted, 1).get("document").get("id").asString();
        String equity = account(b.org(), "3900");
        String wrong = good(moneyAs(b, "POST", "/credit-notes", Map.of("partnerId", c, "issueDate", today(b),
                "reversedDocumentId", document, "lines", List.of(Map.of("accountId", equity, "description", "Discount",
                        "quantity", 1, "unitPrice", 1_000))))).get("id").asString();
        assertThat(refused(400, moneyAs(b, "POST", "/credit-notes/" + wrong + "/post", null)))
                .contains("3900 Opening Balance Equity only takes the balances brought from the old books");

        String note = good(moneyAs(b, "POST", "/credit-notes", Map.of("partnerId", c, "issueDate", today(b),
                "reversedDocumentId", document, "lines", List.of(Map.of("description", "Discount", "quantity", 1,
                        "unitPrice", 250_000))))).get("id").asString();
        good(moneyAs(b, "POST", "/credit-notes/" + note + "/post", null));
        assertThat(balance(b, "3900")).isEqualTo("-1000000");
        assertThat(balance(b, "1300")).isEqualTo("750000");
        assertThat(refused(400, tryReverse(b, posted))).contains(posted.get("number").asString() + "-1");
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ foreign currency

    @Test
    @DisplayName("dollars: at the stated rate, at the table's rate, and where the company allows no stated rate")
    void foreignCurrency() {
        Books b = migrating();
        String c = customer(b, "Dollar Ltd");
        LocalDate cutOff = cutOffDay();
        Map<String, Object> stated = with(with(debt(c, 1_000, "OLD-USD-1"), "currencyCode", "USD"), "exchangeRate",
                3_700);
        JsonNode posted = postOld(b, stated);
        JsonNode line = line(posted, 1);
        assertThat(line.get("baseAmount").asString()).isEqualTo("3700000");
        assertThat(journal(journalId(line))).containsExactly("Dr 1300 3700000", "Cr 3900 3700000");
        assertThat(line.get("document").get("amountResidual").asString()).as("the customer owes dollars")
                .isEqualTo("1000");
        assertThat(document(line).get("currencyId")).isEqualTo("USD");

        assertThat(refused(400, tryEnter(b, with(debt(c, 10, "OLD-USD-2"), "currencyCode", "USD")))).as("no rate known")
                .contains("rate");
        good(rate(b, "USD", "UGX", cutOff.minusDays(3).toString(), "3650"));
        JsonNode fromTable = postOld(b, with(debt(c, 10, "OLD-USD-2"), "currencyCode", "usd"));
        assertThat(line(fromTable, 1).get("baseAmount").asString()).isEqualTo("36500");

        okAs(b, 200, "PUT", "/fx-rate-policies/opening_balance", Map.of("allowStatedRate", false));
        Map<String, Object> third = with(stated, "reference", "OLD-USD-3");
        assertThat(refused(400, tryEnter(b, third))).contains("rate");
        JsonNode p = good(as(b, "POST", "/opening-balances/preview", lines(third)));
        assertThat(p.get("valid").asBoolean()).isFalse();
        assertThat(p.get("problems").get(0).get("field").asString()).isEqualTo("exchangeRate");

        JsonNode advance = postOld(b, with(advance(c, 200, "not_declared"), "currencyCode", "USD"));
        assertThat(journal(journalId(line(advance, 1)))).containsExactly("Dr 3900 730000", "Cr " + depositCode(b)
                + " 730000");
        assertThat(okAs(b, 200, "GET", "/customer-deposits/" + line(advance, 1).get("deposit").get("id").asString(),
                null).get("currencyCode").asString()).isEqualTo("USD");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("the rate is settled when the entry is saved: a policy that changes before the approval does not stop"
            + " it")
    void rateIsKept() {
        Books b = migrating();
        String c = customer(b, "Kept Rate Ltd");
        good(rate(b, "USD", "UGX", cutOffDay().minusDays(3).toString(), "3650"));
        JsonNode waiting = enter(b, with(with(debt(c, 100), "currencyCode", "USD"), "exchangeRate", new BigDecimal(
                "3700.123456789")));
        okAs(b, 200, "PUT", "/fx-rate-policies/opening_balance", Map.of("allowStatedRate", false));
        JsonNode posted = approve(b, waiting);
        assertThat(line(posted, 1).get("exchangeRate").asString()).isEqualTo("3700.12345679");
        assertThat(journal(journalId(line(posted, 1)))).containsExactly("Dr 1300 370012.345679", "Cr 3900"
                + " 370012.345679");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an entry that is shown again or corrected keeps its rate, unless somebody types another one or the"
            + " cut-off date moved")
    void rateOfACorrection() {
        Books b = migrating();
        String c = customer(b, "Same Rate Ltd");
        good(rate(b, "USD", "UGX", cutOffDay().minusDays(3).toString(), "3650"));
        JsonNode waiting = enter(b, with(debt(c, 100, "OLD-1"), "currencyCode", "USD"));
        assertThat(line(waiting, 1).get("exchangeRate").asString()).isEqualTo("3650");
        // from now on only the table's rate counts, and the table says something else
        okAs(b, 200, "PUT", "/fx-rate-policies/opening_balance", Map.of("allowStatedRate", false));
        good(rate(b, "USD", "UGX", cutOffDay().minusDays(2).toString(), "3700"));

        Map<String, Object> same = with(with(debt(c, 120, "OLD-1"), "currencyCode", "USD"), "exchangeRate", 3_650);
        Map<String, Object> shown = lines(same);
        shown.put("entryId", id(waiting));
        JsonNode preview = good(as(b, "POST", "/opening-balances/preview", shown));
        assertThat(preview.get("problems")).as("what the approver sees is what approving would do").isEmpty();
        assertThat(preview.get("lines").get(0).get("baseAmount").asString()).isEqualTo("438000");
        assertThat(good(as(b, "POST", "/opening-balances/preview", lines(with(same, "reference", "OLD-2"))))
                .get("problems")).as("a new entry takes the table's rate").hasSize(1);
        Map<String, Object> body = lines(with(same, "exchangeRate", 3_651));
        body.put("version", 1);
        assertThat(refused(400, moneyAs(b, "PUT", ENTRIES + "/" + id(waiting), body))).contains("rate");

        body = lines(same);
        body.put("version", 1);
        JsonNode corrected = good(moneyAs(b, "PUT", ENTRIES + "/" + id(waiting), body));
        assertThat(line(corrected, 1).get("baseAmount").asString()).isEqualTo("438000");

        cutOff(b, cutOffDay().minusDays(1));
        body = lines(same);
        body.put("version", 2);
        assertThat(refused(400, moneyAs(b, "PUT", ENTRIES + "/" + id(waiting), body))).as("the rate was that of another"
                + " day").contains("rate");
        body = lines(with(debt(c, 120, "OLD-1"), "currencyCode", "USD"));
        body.put("version", 2);
        assertThat(line(good(moneyAs(b, "PUT", ENTRIES + "/" + id(waiting), body)), 1).get("exchangeRate").asString())
                .isEqualTo("3700");
    }

    // ------------------------------------------------------------------ what is refused

    @Test
    @DisplayName("every mistake is named with its line and field, and nothing is saved")
    void refusals() {
        Books b = migrating();
        String c = customer(b, "Careful Ltd");
        String supplier = okAs(b, 201, "POST", "/partners", Map.of("code", "SUPP", "name", "Supplier only",
                "isSupplier", true)).get("id").asString();
        LocalDate cutOff = cutOffDay();
        Map<String, Object> bad = lines(debt(c, 0, "A1"), debt(c, -5, "A2"), debt(c, new BigDecimal("1e400"), "A3"),
                debt(c, new BigDecimal("0.001"), "A4"), debt(null, 5, "A5"), debt(UUID.randomUUID().toString(), 5,
                "A6"), debt(supplier, 5, "A7"), with(debt(c, 5, "A8"), "oldDate", cutOff), with(debt(c, 5, "A9"),
                        "oldDate", "2026-02-31"), with(with(debt(c, 5, "A10"), "oldDate", cutOff.minusDays(2)),
                                "dueDate", cutOff.minusDays(3)), with(debt(c, 5, "A11"), "dueDate", "0206-01-01"),
                with(debt(c, 5, "A12"), "exchangeRate", 2), with(debt(c, 5, "A13"), "currencyCode", "ZZZ"),
                with(debt(c, 5, "A14"), "vat", Map.of("status", "unknown")), with(advance(c, 5, "unknown"), "dueDate",
                        cutOff), with(advance(c, 5, "not_declared"), "vat", Map.of("status", "not_declared", "month",
                                "2026-01")), with(debt(c, 5, "A17"), "area", "customer_advance"));
        Map<String, Long> before = rows(b);
        JsonNode p = good(as(b, "POST", "/opening-balances/preview", bad));
        assertThat(p.get("valid").asBoolean()).isFalse();
        assertThat(p.get("journal")).isEmpty();
        Map<Integer, String> fields = new LinkedHashMap<>();
        p.get("problems").forEach(x -> fields.putIfAbsent(x.get("line").asInt(), x.get("field").asString()));
        assertThat(fields).as(p.get("problems").toString()).isEqualTo(Map.ofEntries(Map.entry(1, "amount"),
                Map.entry(2, "amount"), Map.entry(3, "amount"), Map.entry(4, "amount"), Map.entry(5, "partnerId"),
                Map.entry(6, "partnerId"), Map.entry(7, "partnerId"), Map.entry(8, "oldDate"), Map.entry(9, "oldDate"),
                Map.entry(10, "dueDate"), Map.entry(11, "dueDate"), Map.entry(12, "exchangeRate"),
                Map.entry(13, "currencyCode"), Map.entry(14, "vat"), Map.entry(15, "dueDate"), Map.entry(16, "vat"),
                Map.entry(17, "vat.status")));

        Res r = moneyAs(b, "POST", ENTRIES, bad);
        assertThat(refused(400, r)).startsWith("Line 1: The amount must be greater than zero (and ");
        assertThat(r.body().get("problems").size()).isEqualTo(p.get("problems").size());
        assertThat(moneyAs(b, "POST", ENTRIES, Map.of("lines", List.of())).status()).isEqualTo(400);
        assertThat(moneyAs(b, "POST", ENTRIES, lines(with(debt(c, 5), "area", "bank"))).status())
                .as("other areas come with later steps").isEqualTo(400);
        assertThat(rows(b)).as("a refused entry left something behind").isEqualTo(before);
    }

    @Test
    @DisplayName("an account that cannot take an opening balance is named when the entry is made, not at its approval")
    void unusableAccounts() {
        Books b = migrating();
        String c = customer(b, "Own Account Ltd");
        ownAccount(b, c, account(b.org(), "5200"));
        Map<String, Object> debt = debt(c, 1_000, "OLD-1");
        JsonNode seen = good(as(b, "POST", "/opening-balances/preview", lines(debt)));
        assertThat(seen.get("valid").asBoolean()).isFalse();
        assertThat(seen.get("problems").get(0).get("message").asString()).contains("Account 5200").contains(
                "is not a balance sheet account");
        assertThat(refused(400, tryEnter(b, debt))).contains("Account 5200").contains("is not a balance sheet account");
        // An advance of the same customer goes to another account.
        enter(b, advance(c, 500, "not_declared"));
        ownAccount(b, c, null);
        enter(b, debt);

        unmap(b, "accounts_receivable");
        assertThat(refused(400, tryEnter(b, debt(c, 2_000, "OLD-2")))).contains(
                "Account mapping 'accounts_receivable' is not configured");

        // Without a mapping advances go to account 2350. It is created with the first one, unless the number is taken.
        unmap(b, "customer_deposit");
        Map<String, Object> second = advance(customer(b, "Second Advance Ltd"), 700, "not_declared");
        assertThat(good(as(b, "POST", "/opening-balances/preview", lines(second))).get("valid").asBoolean()).isTrue();
        okAs(b, 201, "POST", "/accounts", Map.of("code", "2350", "name", "Membership fees", "categoryId", jdbc.sql(
                "SELECT id FROM \"AccountCategory\" WHERE key = 'revenue'").query(String.class).single()));
        assertThat(refused(400, tryEnter(b, second))).contains("Account 2350 Membership fees is a").contains(
                "Customer Deposits needs a liability account");
    }

    private void unmap(Books b, String key) {
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(jdbc.sql("DELETE FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = ?").params(
                    b.org(), key).update()).isEqualTo(1);
        });
    }

    private void ownAccount(Books b, String customer, String account) {
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(jdbc.sql("UPDATE \"Partner\" SET \"receivableAccountId\" = ? WHERE id = ?").params(account,
                    customer).update()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("the walk-in customer and a merged customer are refused; what a merged record owed still counts")
    void unusableCustomers() {
        Books b = migrating();
        String walkIn = okAs(b, 201, "POST", "/partners", Map.of("code", "WALKIN", "name", "Walk-in", "isCustomer",
                true)).get("id").asString();
        assertThat(refused(400, tryEnter(b, debt(walkIn, 5)))).contains("walk-in customer cannot have an old balance");

        String merged = customer(b, "Merged Ltd");
        String kept = customer(b, "Kept Ltd");
        String last = customer(b, "Last Ltd");
        JsonNode posted = postOld(b, debt(merged, 1_000, "OLD-001"));
        jdbc.sql("UPDATE \"Partner\" SET \"mergedIntoPartnerId\" = CASE id WHEN ? THEN ? ELSE ? END WHERE id IN (?, ?)")
                .params(merged, kept, last, merged, kept).update();
        assertThat(refused(400, tryEnter(b, debt(merged, 5)))).contains("was merged into another customer");
        assertThat(refused(400, tryEnter(b, debt(last, 1_000, "old-001")))).contains("was entered already, in "
                + posted.get("number").asString());
        assertThat(tryEnter(b, debt(last, 1_000, "OLD-002")).status()).isEqualTo(201);
        assertThat(good(tryReverse(b, posted)).get("status").asString()).as("it can still be put right")
                .isEqualTo("reversed");
    }

    // ------------------------------------------------------------------ correcting

    @Test
    @DisplayName("an entry is corrected before the approval: new content, one version more, the old number is free")
    void correction() {
        Books b = migrating();
        String c = customer(b, "Correction Ltd");
        JsonNode first = enter(b, debt(c, 100_000, "OLD-001"), debt(c, 200_000, "OLD-002"));
        Map<String, Object> body = lines(debt(c, 150_000, "OLD-001"));
        body.put("version", 1);
        JsonNode corrected = good(moneyAs(b, "PUT", ENTRIES + "/" + id(first), body));
        assertThat(corrected.get("version").asInt()).isEqualTo(2);
        assertThat(corrected.get("number")).isEqualTo(first.get("number"));
        assertThat(corrected.get("lines")).hasSize(1);
        assertThat(refused(409, moneyAs(b, "PUT", ENTRIES + "/" + id(first), body))).contains("was corrected"
                + " meanwhile");
        assertThat(refused(409, tryApprove(b, first))).as("the approver has read the first version")
                .contains("was corrected meanwhile");
        assertThat(tryEnter(b, debt(c, 200_000, "OLD-002")).status()).isEqualTo(201);

        approve(b, corrected);
        assertThat(balance(b, "1300")).isEqualTo("150000");
        body.put("version", 2);
        assertThat(refused(409, moneyAs(b, "PUT", ENTRIES + "/" + id(first), body))).contains("is posted: it cannot be"
                + " corrected");
        assertThat(refused(409, moneyAs(b, "POST", ENTRIES + "/" + id(first) + "/cancel", Map.of("reason", "x"))))
                .contains("is posted: it cannot be cancelled");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND \"entityId\" = ? AND"
                + " entity = 'OpeningBalanceBatch'").params(b.org(), id(first)).query(Long.class).single())
                .as("entered, corrected, approved").isEqualTo(3);
    }

    @Test
    @DisplayName("who did what with an entry: also a correction, a decision about VAT and the reversal of one line")
    void history() {
        Books b = migrating();
        Books clerk = person(b, "opening_balance:create");
        String c = customer(b, "History Ltd");
        JsonNode waiting = enter(clerk, debt(c, 700, "OLD-1"));
        String path = ENTRIES + "/" + id(waiting);
        good(moneyAs(b, "POST", path + "/return", Map.of("reason", "The amount is 800")));
        Map<String, Object> body = lines(debt(c, 800, "OLD-1"), debt(c, 90, "OLD-2"), advance(c, 50, "unknown"));
        body.put("version", 1);
        JsonNode posted = approve(b, good(moneyAs(clerk, "PUT", path, body)));
        good(moneyAs(b, "POST", path + "/lines/" + id(line(posted, 3)) + "/vat", Map.of("status", "not_applicable")));
        good(tryReverse(b, posted, id(line(posted, 2))));
        good(tryReverse(b, posted));

        List<String> steps = new ArrayList<>();
        entry(b, id(posted)).get("history").forEach(s -> steps.add(String.join(" | ", s.get("what").asString(),
                s.get("byName").asString(), s.get("lines").toString(), s.get("vatStatus").asString(""), s.get("reason")
                        .asString(""))));
        String me = name(b);
        String them = name(clerk);
        assertThat(steps).containsExactly("entered | " + them + " | [] |  | ", "returned | " + me
                + " | [] |  | The amount is 800", "corrected | " + them + " | [] |  | ", "approved | " + me
                + " | [] |  | ", "vat_decided | " + me + " | [3] | not_applicable | ", "reversed | " + me
                + " | [2] |  | Wrong list", "reversed | " + me + " | [1,3] |  | Wrong list");

        JsonNode dropped = enter(clerk, debt(c, 1, "OLD-3"));
        good(moneyAs(clerk, "POST", ENTRIES + "/" + id(dropped) + "/cancel", Map.of("reason", "Twice")));
        assertThat(entry(b, id(dropped)).get("history")).extracting(s -> s.get("what").asString()).containsExactly(
                "entered", "cancelled");
    }

    private String name(Books b) {
        return jdbc.sql("SELECT trim(\"firstName\" || ' ' || coalesce(\"lastName\", '')) FROM \"User\" WHERE id = ?")
                .param(b.ownerId()).query(String.class).single();
    }

    // ------------------------------------------------------------------ not a sale

    @Test
    @DisplayName("an old invoice is no new one: neither invoice.created nor invoice.posted; the list and its filters")
    void noNewInvoice() {
        Books b = migrating();
        String c = customer(b, "Quiet Ltd");
        String other = customer(b, "Loud Ltd");
        JsonNode posted = postOld(b, debt(c, 10_000, "OLD-1"));
        enter(b, debt(other, 20_000, "OLD-2"));
        assertThat(jdbc.sql("SELECT \"eventName\" FROM \"EventOutbox\" WHERE \"organizationId\" = ? AND (\"eventName\""
                + " LIKE 'invoice.%' OR \"eventName\" LIKE 'opening%') ORDER BY 1").param(b.org()).query(String.class)
                .list()).as("the first is the trace the workflow engine leaves; nobody listens to it")
                .containsExactly("invoice.post_opening", "opening_balance.posted");
        drainOutboxFully();
        assertThat(jdbc.sql("SELECT count(*) FROM \"EventOutbox\" WHERE \"organizationId\" = ? AND status = 'dead'")
                .param(b.org()).query(Long.class).single()).isZero();

        JsonNode all = okAs(b, 200, "GET", ENTRIES, null);
        assertThat(all.get("meta").get("total").asInt()).isEqualTo(2);
        JsonNode mine = okAs(b, 200, "GET", ENTRIES + "?status=posted&partnerId=" + c, null).get("data");
        assertThat(mine).hasSize(1);
        assertThat(id(mine.get(0))).isEqualTo(id(posted));
        assertThat(mine.get(0).get("partnerName").asString()).isEqualTo("Quiet Ltd");
        assertThat(okAs(b, 200, "GET", ENTRIES + "?status=posted&partnerId=" + other, null).get("data")).isEmpty();
        assertThat(as(b, "GET", ENTRIES + "?status=nonsense", null).status()).isEqualTo(400);
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> document(JsonNode line) {
        return jdbc.sql("SELECT * FROM \"Document\" WHERE id = ?").param(line.get("document").get("id").asString())
                .query().singleRow();
    }

    private String lockedThrough(Books b) {
        JsonNode v = okAs(b, 200, "GET", "/opening-balances/migration", null).get("booksLockedThrough");
        return v == null || v.isNull() ? null : v.asString();
    }
}
