package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108, step 3: what the pages show of old balances. The history of one customer in plain steps, the figures of the
 * whole company, and the preview for a customer who is not saved yet.
 */
class OpeningBalanceOverviewIT extends OpeningMigrationFixtures {

    static final String SUMMARY = "/opening-balances/summary";

    // ------------------------------------------------------------------ one customer

    @Test
    @DisplayName("old debt of 2,500,000 in three invoices, 750,000 paid: 1,750,000 is left, and the steps say so")
    void debts() {
        Books b = migrating();
        String c = customer(b, "ABC Trading Ltd");
        LocalDate day = cutOffDay();
        JsonNode posted = postOld(b, with(with(debt(c, 1_000_000, "OLD-001"), "oldDate", day.minusDays(60)), "dueDate",
                day.minusDays(30)), with(debt(c, 750_000, "OLD-002"), "dueDate", day.minusDays(10)),
                debt(c, 750_000, "OLD-003"));
        pay(b, c, document(posted, 1), 750_000);

        JsonNode a = customerPage(b, c);
        assertThat(a.get("cutOffDate").asString()).isEqualTo(day.toString());
        assertThat(a.get("status").asString()).isEqualTo("open");
        assertThat(a.get("currencyCode").asString()).isEqualTo("UGX");
        assertThat(a.get("advance").isNull()).isTrue();
        JsonNode debt = a.get("debt");
        assertThat(figures(debt, "count", "total", "paid", "credited", "left", "waiting")).containsExactly("3",
                "2500000", "750000", "0", "1750000", "0");
        assertThat(debt.has("other")).as("everything is explained").isFalse();
        long longest = ChronoUnit.DAYS.between(day.minusDays(30), LocalDate.parse(today(b)));
        assertThat(figures(debt.get("overdue"), "amount", "days")).as("OLD-003 has no due date, so it is not overdue")
                .containsExactly("1000000", String.valueOf(longest));

        String number = posted.get("number").asString();
        assertThat(steps(a)).containsExactly(
                "opened " + number + "-1 OLD-001 1000000", "opened " + number + "-2 OLD-002 750000",
                "opened " + number + "-3 OLD-003 750000", "payment PAY OLD-001 -750000");
        assertThat(Instant.parse(a.get("history").get(0).get("at").asString())).as("the position on the cut-off date")
                .isEqualTo(start(day, KAMPALA));
        JsonNode first = a.get("lines").get(0);
        assertThat(texts(first, "status", "number", "reference", "oldDate", "dueDate", "currencyCode", "entryId",
                "documentId")).containsExactly("posted", number + "-1", "OLD-001", day.minusDays(60).toString(),
                        day.minusDays(30).toString(), "UGX", id(posted), document(posted, 1));
        assertThat(figures(first, "amount", "left", "daysOverdue")).containsExactly("1000000", "250000",
                String.valueOf(longest));
        assertThat(figures(a.get("lines").get(2), "left", "daysOverdue")).containsExactly("750000", "0");
        JsonNode entry = a.get("entries").get(0);
        assertThat(a.get("entries")).hasSize(1);
        assertThat(texts(entry, "id", "number", "status", "createdByName", "approvedByName")).containsExactly(
                id(posted), number, "posted", "Owner", "Owner");
    }

    @Test
    @DisplayName("an advance: used, given back, used on an old invoice and paid back; what is left always adds up")
    void advances() {
        Books b = migrating();
        String c = customer(b, "Advance Ltd");
        JsonNode posted = postOld(b, with(advance(c, 1_000_000, "not_declared"), "reference", "REC-9"),
                debt(c, 400_000, "OLD-001"));
        String deposit = line(posted, 1).get("deposit").get("id").asString();
        String invoice = invoice(b, c, 300_000);
        String number = okAs(b, 200, "GET", "/invoices/" + invoice, null).get("documentNumber").asString();
        String oldNumber = posted.get("number").asString() + "-2";
        apply(b, deposit, invoice, 300_000);
        String use = jdbc.sql("SELECT \"paymentId\" FROM \"DepositApplication\" WHERE \"depositId\" = ?").param(deposit)
                .query(String.class).single();
        good(moneyAs(b, "POST", "/customer-deposits/" + deposit + "/applications/" + use + "/reverse", Map.of("reason",
                "Wrong invoice")));
        apply(b, deposit, document(posted, 2), 150_000);
        good(moneyAs(b, "POST", "/customer-deposits/" + deposit + "/refund", Map.of("amount", 200_000, "paymentMethod",
                "cash", "reason", "Wants it back")));

        JsonNode a = customerPage(b, c);
        assertThat(figures(a.get("advance"), "count", "total", "used", "refunded", "left")).containsExactly("1",
                "1000000", "150000", "200000", "650000");
        assertThat(figures(a.get("debt"), "count", "total", "paid", "credited", "left")).containsExactly("1", "400000",
                "150000", "0", "250000");
        assertThat(steps(a, "customer_advance")).containsExactly("opened " + posted.get("number").asString()
                + "-1 REC-9 1000000", "used " + number + " REC-9 -300000", "given_back " + number + " REC-9 300000",
                "used " + oldNumber + " REC-9 -150000", "refunded null REC-9 -200000");
        assertThat(steps(a, "customer_debt")).as("no money came in: the advance paid it").containsExactly("opened "
                + oldNumber + " OLD-001 400000", "advance PAY OLD-001 -150000");
        assertThat(sum(a, "customer_advance")).isEqualTo("650000");
        assertThat(sum(a, "customer_debt")).isEqualTo("250000");
        JsonNode line = a.get("lines").get(0);
        assertThat(texts(line, "area", "vatStatus", "depositId")).containsExactly("customer_advance", "not_declared",
                deposit);
        assertThat(line.has("daysOverdue")).isFalse();
    }

    @Test
    @DisplayName("a credit note lowers the old debt; a payment that was voided is as if it had never been")
    void creditNotesAndVoids() {
        Books b = migrating();
        String c = customer(b, "Credit Note Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000_000, "OLD-001"));
        String payment = pay(b, c, document(posted, 1), 400_000);
        good(moneyAs(b, "POST", "/payments/" + payment + "/void", Map.of("reason", "Bounced")));
        String note = good(moneyAs(b, "POST", "/credit-notes", Map.of("partnerId", c, "issueDate", today(b),
                "reversedDocumentId", document(posted, 1), "lines", List.of(Map.of("description", "Discount",
                        "quantity", 1, "unitPrice", 250_000))))).get("id").asString();
        String number = good(moneyAs(b, "POST", "/credit-notes/" + note + "/post", null)).get("documentNumber")
                .asString();

        JsonNode a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "total", "paid", "credited", "left")).containsExactly("1000000", "0",
                "250000", "750000");
        assertThat(a.get("debt").has("other")).isFalse();
        assertThat(steps(a)).containsExactly("opened " + posted.get("number").asString() + "-1 OLD-001 1000000",
                "credit_note " + number + " OLD-001 -250000");
    }

    @Test
    @DisplayName("dollars: totals in shillings at the rate of the old invoice, so they add up; the line keeps dollars")
    void foreignCurrency() {
        Books b = migrating();
        String c = customer(b, "Dollar Ltd");
        JsonNode posted = postOld(b, with(with(debt(c, 1_000, "OLD-USD"), "currencyCode", "USD"), "exchangeRate",
                3_700), debt(c, 50_000, "OLD-UGX"));
        good(moneyAs(b, "POST", "/payments", Map.of("partnerId", c, "paymentDate", today(b), "amount", 400,
                "paymentMethod", "cash", "currencyCode", "USD", "exchangeRate", 3_800, "allocations", List.of(Map.of(
                        "documentId", document(posted, 1), "amount", 400)))));

        JsonNode a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "count", "total", "paid", "left")).containsExactly("2", "3750000", "1480000",
                "2270000");
        assertThat(a.get("debt").has("other")).as("the exchange gain is not part of the debt").isFalse();
        assertThat(texts(a.get("lines").get(0), "currencyCode")).containsExactly("USD");
        assertThat(figures(a.get("lines").get(0), "amount", "left")).containsExactly("1000", "600");
    }

    @Test
    @DisplayName("dollars with cents: the steps add up to what is left, to the last cent, and to nothing at the end")
    void cents() {
        Books b = migrating();
        String c = customer(b, "Cent Ltd");
        BigDecimal rate = new BigDecimal("3712.35");
        JsonNode posted = postOld(b, with(with(debt(c, new BigDecimal("1250.75"), "OLD-USD"), "currencyCode", "USD"),
                "exchangeRate", rate), with(with(advance(c, new BigDecimal("33.33"), "not_declared"), "currencyCode",
                        "USD"), "exchangeRate", rate));
        String invoice = document(posted, 1);
        String deposit = line(posted, 2).get("deposit").get("id").asString();
        payDollars(b, c, invoice, "600.25", rate);

        JsonNode a = customerPage(b, c);
        // 1,250.75 x 3,712.35 = 4,643,221.7625; what is left, 650.50 x 3,712.35 = 2,414,883.675
        assertThat(figures(a.get("debt"), "total", "paid", "credited", "left")).containsExactly("4643221.76",
                "2228338.08", "0", "2414883.68");
        assertThat(a.get("debt").has("other")).as("a cent of rounding is no credit").isFalse();
        assertThat(sum(a, "customer_debt")).isEqualTo("2414883.68");

        payDollars(b, c, invoice, "0.01", rate);
        for (String part : List.of("11.11", "11.11")) {
            good(moneyAs(b, "POST", "/customer-deposits/" + deposit + "/apply", Map.of("documentId", invoice, "amount",
                    new BigDecimal(part))));
        }
        payDollars(b, c, invoice, "628.27", rate);
        a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "total", "paid", "left")).containsExactly("4643221.76", "4643221.76", "0");
        assertThat(figures(a.get("lines").get(0), "left")).containsExactly("0");
        assertThat(sum(a, "customer_debt")).isEqualTo("0");
        // 33.33 x 3,712.35 = 123,732.6255; the 11.11 that are left are worth 41,244.2085
        assertThat(figures(a.get("advance"), "total", "used", "refunded", "left")).containsExactly("123732.63",
                "82488.42", "0", "41244.21");
        assertThat(sum(a, "customer_advance")).isEqualTo("41244.21");
        assertThat(a.get("debt").has("other") || a.get("advance").has("other")).isFalse();
    }

    @Test
    @DisplayName("a debit note to the customer adds to the old debt; it is no credit with a minus")
    void debitNotes() {
        Books b = migrating();
        String c = customer(b, "Debit Note Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000_000, "OLD-001"));
        pay(b, c, document(posted, 1), 400_000);
        JsonNode note = okAs(b, 201, "POST", "/procurement/debit-notes", Map.of("direction", "outbound", "partnerId",
                c, "documentId", document(posted, 1), "reason", "correction", "lines", List.of(Map.of("description",
                        "Interest agreed", "quantity", 1, "unitPrice", 50_000))));
        String path = "/procurement/debit-notes/" + note.get("id").asString();
        good(moneyAs(b, "PATCH", path + "/post", null));

        JsonNode a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "total", "added", "paid", "credited", "left")).containsExactly("1000000",
                "50000", "400000", "0", "650000");
        assertThat(a.get("debt").has("other")).isFalse();
        assertThat(steps(a)).contains("debit_note " + note.get("noteNumber").asString() + " OLD-001 50000");
        assertThat(sum(a, "customer_debt")).isEqualTo("650000");

        good(moneyAs(b, "PATCH", path + "/reverse", Map.of("reason", "Not agreed after all")));
        a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "total", "paid", "left")).containsExactly("1000000", "400000", "600000");
        assertThat(a.get("debt").has("added") || a.get("debt").has("other")).isFalse();
    }

    @Test
    @DisplayName("a payment that is dated before the balance keeps its date and still comes after it")
    void earlierPayment() {
        Books b = company(KAMPALA);
        String c = customer(b, "Early Ltd");
        LocalDate first = cutOffDay();
        String payment = good(moneyAs(b, "POST", "/payments", Map.of("partnerId", c, "paymentDate", first.toString(),
                "amount", 300, "paymentMethod", "cash"))).get("id").asString();
        LocalDate later = LocalDate.parse(today(b));
        JsonNode direct = good(moneyAs(b, "POST", "/opening-balances", Map.of("date", later.toString(), "customers",
                List.of(Map.of("partnerId", c, "amount", 1_000, "reference", "OLD-001")))));
        good(moneyAs(b, "POST", "/payments/" + payment + "/allocations", Map.of("allocations", List.of(Map.of(
                "documentId", direct.get("invoices").get(0).get("id").asString(), "amount", 300)))));

        JsonNode a = customerPage(b, c);
        assertThat(a.get("history")).extracting(e -> e.get("kind").asString()).containsExactly("opened", "payment");
        assertThat(LocalDate.ofInstant(Instant.parse(a.get("history").get(1).get("at").asString()), ZoneId.of(
                KAMPALA))).isEqualTo(first);
        assertThat(figures(a.get("debt"), "total", "paid", "left")).containsExactly("1000", "300", "700");
    }

    @Test
    @DisplayName("waiting, sent back, cancelled and reversed: only what is posted counts, and the rest is shown for"
            + " what it is")
    void whatDoesNotCount() {
        Books b = migrating();
        String c = customer(b, "Not Yet Ltd");
        JsonNode posted = postOld(b, debt(c, 100_000, "OLD-1"), debt(c, 40_000, "OLD-2"));
        good(tryReverse(b, posted, id(line(posted, 2))));
        enter(b, debt(c, 7_000, "OLD-3"));
        JsonNode returned = enter(b, debt(c, 900, "OLD-4"));
        good(moneyAs(b, "POST", ENTRIES + "/" + id(returned) + "/return", Map.of("reason", "Which year?")));
        JsonNode cancelled = enter(b, debt(c, 30, "OLD-5"));
        good(moneyAs(b, "POST", ENTRIES + "/" + id(cancelled) + "/cancel", Map.of("reason", "Paid long ago")));

        JsonNode a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "count", "total", "left", "waiting")).containsExactly("1", "100000", "100000",
                "7900");
        String number = posted.get("number").asString();
        assertThat(steps(a)).containsExactly("opened " + number + "-1 OLD-1 100000", "opened " + number
                + "-2 OLD-2 40000", "reversed " + number + "-2 OLD-2 -40000");
        assertThat(a.get("history").get(2).get("reason").asString()).isEqualTo("Wrong list");
        List<String> states = new ArrayList<>();
        a.get("lines").forEach(l -> states.add(l.get("reference").asString() + " " + l.get("status").asString() + " "
                + l.has("left")));
        assertThat(states).containsExactly("OLD-1 posted true", "OLD-2 reversed false", "OLD-3 waiting false",
                "OLD-4 waiting false");
        assertThat(a.get("entries")).extracting(e -> e.get("status").asString()).containsExactly("posted",
                "waiting_approval", "returned");

        assertThat(figures(okAs(b, 200, "GET", SUMMARY, null), "customers", "receivables", "advances", "waiting",
                "waitingAmount", "returned", "vatToDecide")).containsExactly("1", "100000", "0", "1", "7000", "1", "0");
    }

    @Test
    @DisplayName("balances from before the cut-off date was set, and those of a merged record, belong to the customer")
    void directAndMerged() {
        Books b = company(KAMPALA);
        String c = customer(b, "Kept Ltd");
        String twin = customer(b, "Kept Limited");
        LocalDate day = cutOffDay();
        good(moneyAs(b, "POST", "/opening-balances", Map.of("date", day.toString(), "customers", List.of(Map.of(
                "partnerId", c, "amount", 500_000, "dueDate", day.minusDays(5).toString(), "reference", "OLD-001"),
                Map.of("partnerId", twin, "amount", 90_000)))));
        JsonNode before = customerPage(b, c);
        assertThat(before.get("cutOffDate").isNull()).isTrue();
        assertThat(before.get("status").isNull()).isTrue();
        assertThat(figures(before.get("debt"), "count", "total", "left")).containsExactly("1", "500000", "500000");
        assertThat(before.get("entries")).isEmpty();

        cutOff(b, day);
        assertThat(refused(400, tryEnter(b, debt(twin, 10_000, "OLD-002")))).as("what the older page posted is an old"
                + " debt as well").contains("has an old debt already: 90,000 UGX");
        postOld(b, with(debt(twin, 10_000, "OLD-002"), "addToExisting", true));
        jdbc.sql("UPDATE \"Partner\" SET \"mergedIntoPartnerId\" = ? WHERE id = ?").params(c, twin).update();
        JsonNode a = customerPage(b, c);
        assertThat(figures(a.get("debt"), "count", "total", "left")).containsExactly("3", "600000", "600000");
        assertThat(a.get("lines")).extracting(l -> l.get("reference").isNull() ? "-" : l.get("reference").asString())
                .containsExactlyInAnyOrder("OLD-002", "OLD-001", "-");
        assertThat(a.get("lines")).extracting(l -> l.get("entryId").isNull()).containsExactlyInAnyOrder(false, true,
                true);
        assertThat(figures(okAs(b, 200, "GET", SUMMARY, null), "customers", "receivables")).as("only what was entered"
                + " for the move, and the merged record counts as the customer").containsExactly("1", "10000");
        assertThat(okAs(b, 200, "GET", "/opening-balances", null).get("documents")).as("the list of the older page"
                + " holds only what was posted there").extracting(d -> d.get("totalAmount").asString())
                .containsExactlyInAnyOrder("500000", "90000");
    }

    @Test
    @DisplayName("a customer who brought nothing, one who does not exist and one of another company")
    void nobody() {
        Books b = migrating();
        Books other = migrating();
        String c = customer(b, "New Ltd");
        postOld(b, debt(customer(b, "Somebody Ltd"), 5_000));
        JsonNode a = customerPage(b, c);
        assertThat(a.get("debt").isNull()).isTrue();
        assertThat(a.get("advance").isNull()).isTrue();
        assertThat(a.get("lines")).isEmpty();
        assertThat(a.get("history")).isEmpty();
        for (String path : List.of("/opening-balances/customers/" + UUID.randomUUID(), "/opening-balances/customers/"
                + customer(other, "Theirs Ltd"))) {
            assertThat(refused(404, as(b, "GET", path, null))).isEqualTo("Customer not found");
        }
        assertThat(figures(okAs(other, 200, "GET", SUMMARY, null), "customers", "receivables", "waiting"))
                .containsExactly("0", "0", "0");
    }

    @Test
    @DisplayName("somebody limited to a branch sees the old balances of that branch")
    void branches() {
        Books b = migrating();
        String c = customer(b, "Two Branches Ltd");
        postOld(b, debt(c, 1_000, "OLD-1"));
        String north = okAs(b, 201, "POST", "/branches", Map.of("code", "NORTH", "name", "North")).get("id").asString();
        Books inNorth = person(b, "opening_balance:create", "invoice:read");
        okAs(b, 200, "PUT", "/user-data-scopes/" + inNorth.ownerId(), Map.of("branchIds", List.of(north)));
        approve(b, enter(inNorth, debt(c, 20, "OLD-2")));

        assertThat(figures(customerPage(inNorth, c).get("debt"), "count", "total")).containsExactly("1", "20");
        assertThat(figures(okAs(inNorth, 200, "GET", SUMMARY, null), "customers", "receivables")).containsExactly("1",
                "20");
        assertThat(figures(customerPage(b, c).get("debt"), "count", "total")).containsExactly("2", "1020");
    }

    @Test
    @DisplayName("a balance of the older page belongs to no other branch than the one it was posted for")
    void branchesOfTheOlderPage() {
        Books b = company(KAMPALA);
        String c = customer(b, "Older Page Ltd");
        good(moneyAs(b, "POST", "/opening-balances", Map.of("date", cutOffDay().toString(), "customers", List.of(
                Map.of("partnerId", c, "amount", 700)))));
        String north = okAs(b, 201, "POST", "/branches", Map.of("code", "NORTH", "name", "North")).get("id").asString();
        Books inNorth = person(b, "invoice:read");
        okAs(b, 200, "PUT", "/user-data-scopes/" + inNorth.ownerId(), Map.of("branchIds", List.of(north)));
        assertThat(customerPage(inNorth, c).get("debt").isNull()).isTrue();
        assertThat(customerPage(inNorth, c).get("lines")).isEmpty();
        assertThat(figures(customerPage(b, c).get("debt"), "count", "total")).containsExactly("1", "700");
    }

    @Test
    @DisplayName("switched off, both pages of figures answer as before: what was brought over stays readable")
    void switchedOff() {
        Books b = migrating();
        String c = customer(b, "Still Here Ltd");
        postOld(b, debt(c, 1_000, "OLD-1"));
        JsonNode page = customerPage(b, c);
        JsonNode figures = okAs(b, 200, "GET", SUMMARY, null);
        Books never = company(KAMPALA);
        String nobody = customer(never, "No Move Ltd");
        switchOff();
        try {
            assertThat(customerPage(b, c)).isEqualTo(page);
            assertThat(okAs(b, 200, "GET", SUMMARY, null)).isEqualTo(figures);
            assertThat(customerPage(never, nobody).get("cutOffDate").isNull()).as("the page of the customer shows"
                    + " nothing new").isTrue();
            assertThat(figures(okAs(never, 200, "GET", SUMMARY, null), "customers", "receivables", "advances",
                    "waiting", "returned", "vatToDecide")).containsOnly("0");
        } finally {
            switchOn();
        }
    }

    // ------------------------------------------------------------------ the whole company

    @Test
    @DisplayName("the figures of the company: customers, what they owed and had paid, and what waits for a decision")
    void summary() {
        Books b = migrating();
        assertThat(figures(okAs(b, 200, "GET", SUMMARY, null), "customers", "receivables", "advances", "waiting",
                "waitingAmount", "returned", "vatToDecide")).containsOnly("0");
        String c = customer(b, "First Ltd");
        postOld(b, debt(c, 2_500_000, "OLD-1"), advance(c, 300_000, "unknown"));
        postOld(b, advance(customer(b, "Second Ltd"), 1_000_000, "not_applicable"));
        enter(b, debt(customer(b, "Third Ltd"), 80_000), advance(customer(b, "Fourth Ltd"), 20_000, "unknown"));

        JsonNode s = okAs(b, 200, "GET", SUMMARY, null);
        assertThat(figures(s, "customers", "receivables", "advances", "waiting", "waitingAmount", "returned",
                "vatToDecide")).containsExactly("2", "2500000", "1300000", "1", "100000", "0", "1");
        assertThat(s.get("currencyCode").asString()).isEqualTo("UGX");
        JsonNode move = okAs(b, 200, "GET", "/opening-balances/migration", null);
        assertThat(move.get("twoPersonRule").asBoolean()).isFalse();
        okAs(b, 200, "PUT", "/approval-controls/sod-rules/opening_balance", Map.of("isActive", true));
        assertThat(okAs(b, 200, "GET", "/opening-balances/migration", null).get("twoPersonRule").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("records that were merged, and merged again, are one customer in the figures")
    void mergedTwice() {
        Books b = migrating();
        List<String> records = List.of(customer(b, "Mukasa"), customer(b, "Mukasa Ltd"), customer(b, "Mukasa Limited"),
                customer(b, "Mukasa & Sons"));
        records.forEach(c -> postOld(b, debt(c, 100)));
        postOld(b, debt(customer(b, "Somebody Else"), 5));
        assertThat(figures(okAs(b, 200, "GET", SUMMARY, null), "customers", "receivables")).containsExactly("5", "405");
        for (int i = 0; i < 3; i++) {
            jdbc.sql("UPDATE \"Partner\" SET \"mergedIntoPartnerId\" = ? WHERE id = ?").params(records.get(i + 1),
                    records.get(i)).update();
        }
        assertThat(figures(okAs(b, 200, "GET", SUMMARY, null), "customers", "receivables")).containsExactly("2", "405");
        assertThat(figures(customerPage(b, records.get(3)).get("debt"), "count", "total")).containsExactly("4", "400");
    }

    // ------------------------------------------------------------------ a customer who is not saved yet

    @Test
    @DisplayName("the balance of a new customer is checked and shown before they are saved, and nothing is written")
    void newPartner() {
        Books b = migrating();
        String category = jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE id = ?").param(account(b.org(),
                "1300")).query(String.class).single();
        String own = okAs(b, 201, "POST", "/accounts", Map.of("code", "1310", "name", "Receivables of big customers",
                "categoryId", category, "controlAccountType", "ar")).get("id").asString();
        Map<String, Long> before = rows(b);
        Map<String, Object> body = lines(with(debt(null, 1_000_000, "OLD-001"), "dueDate", cutOffDay().minusDays(3)),
                debt(null, 750_000, "OLD-002"));
        body.put("newPartner", Map.of("name", "Fresh Ltd", "receivableAccountId", own));

        JsonNode p = good(as(b, "POST", "/opening-balances/preview", body));
        assertThat(p.get("problems")).isEmpty();
        assertThat(p.get("valid").asBoolean()).isTrue();
        assertThat(p.get("lines").get(0).get("partnerName").asString()).isEqualTo("Fresh Ltd");
        assertThat(p.get("lines").get(0).get("partnerId").isNull()).as("there is none yet").isTrue();
        assertThat(p.get("journal")).extracting(r -> r.get("code").asString()).containsExactly("1310", "3900");
        assertThat(p.get("journal").get(0).get("debit").asString()).isEqualTo("1750000");
        assertThat(rows(b)).as("the preview wrote something").isEqualTo(before);

        body.put("newPartner", Map.of());
        JsonNode unnamed = good(as(b, "POST", "/opening-balances/preview", body));
        assertThat(unnamed.get("journal").get(0).get("code").asString()).isEqualTo("1300");
        assertThat(unnamed.get("lines").get(0).get("partnerName").asString()).isEqualTo("The new customer");
    }

    @Test
    @DisplayName("the same mistakes are found for a new customer; without one, a line needs a customer")
    void newPartnerMistakes() {
        Books b = migrating();
        String theirs = account(migrating().org(), "1300");
        Map<String, Object> twice = lines(debt(null, 10, "OLD-1"), debt(null, 20, "old-1"));
        assertThat(findings(b, twice, Map.of("name", "Fresh Ltd"))).as("the same old invoice twice").isNotEmpty();
        assertThat(findings(b, lines(with(debt(null, 10, "OLD-1"), "oldDate", cutOffDay())), Map.of("name", "Fresh"
                + " Ltd"))).as("an invoice of the new books").isNotEmpty();
        assertThat(findings(b, lines(debt(null, 10)), Map.of("receivableAccountId", theirs)))
                .as("a receivable account of another company").isNotEmpty();
        assertThat(findings(b, lines(debt(null, 10)), null)).as("nobody named").isNotEmpty();

        assertThat(tryEnter(b, debt(null, 10)).status()).as("only a preview knows customers who are not saved")
                .isEqualTo(400);
        Map<String, Object> entry = lines(debt(null, 10));
        entry.put("newPartner", Map.of("name", "Fresh Ltd"));
        assertThat(moneyAs(b, "POST", ENTRIES, entry).status()).isEqualTo(400);
        assertThat(tryEnter(b, debt("new", 10)).status()).as("the stand-in is no id").isEqualTo(400);
    }

    private JsonNode findings(Books b, Map<String, Object> body, Map<String, Object> fresh) {
        if (fresh != null) {
            body.put("newPartner", fresh);
        }
        JsonNode p = good(as(b, "POST", "/opening-balances/preview", body));
        assertThat(p.get("valid").asBoolean()).as(p.toString()).isEqualTo(p.get("problems").isEmpty());
        assertThat(p.get("journal").isEmpty()).isEqualTo(!p.get("valid").asBoolean());
        return p.get("problems");
    }

    // ------------------------------------------------------------------ help

    private JsonNode customerPage(Books b, String customer) {
        return okAs(b, 200, "GET", "/opening-balances/customers/" + customer, null);
    }

    private static String document(JsonNode entry, int line) {
        return line(entry, line).get("document").get("id").asString();
    }

    /** A payment of today; returns its id. */
    private String pay(Books b, String customer, String document, int amount) {
        return good(moneyAs(b, "POST", "/payments", Map.of("partnerId", customer, "paymentDate", LocalDate.now(
                ZoneId.of(KAMPALA)).toString(), "amount", amount, "paymentMethod", "cash", "allocations", List.of(
                        Map.of("documentId", document, "amount", amount))))).get("id").asString();
    }

    private void payDollars(Books b, String customer, String document, String amount, BigDecimal rate) {
        good(moneyAs(b, "POST", "/payments", Map.of("partnerId", customer, "paymentDate", today(b), "amount",
                new BigDecimal(amount), "paymentMethod", "cash", "currencyCode", "USD", "exchangeRate", rate,
                "allocations", List.of(Map.of("documentId", document, "amount", new BigDecimal(amount))))));
    }

    private void apply(Books b, String deposit, String document, int amount) {
        good(moneyAs(b, "POST", "/customer-deposits/" + deposit + "/apply", Map.of("documentId", document, "amount",
                amount)));
    }

    private static List<String> figures(JsonNode n, String... fields) {
        return List.of(fields).stream().map(f -> plain(new BigDecimal(n.get(f).asString()))).toList();
    }

    private static List<String> texts(JsonNode n, String... fields) {
        return List.of(fields).stream().map(f -> n.get(f).asString()).toList();
    }

    /** The history as {@code kind reference oldNumber amount}; numbers of payments only as PAY. */
    private static List<String> steps(JsonNode page, String... area) {
        List<String> out = new ArrayList<>();
        page.get("history").forEach(e -> {
            if (area.length == 0 || area[0].equals(e.get("area").asString())) {
                String reference = e.get("reference").isNull() ? "null" : e.get("reference").asString();
                boolean payment = List.of("payment", "advance").contains(e.get("kind").asString());
                out.add(e.get("kind").asString() + " " + (payment ? "PAY" : reference) + " " + e.get("oldNumber")
                        .asString() + " " + plain(new BigDecimal(e.get("amount").asString())));
            }
        });
        return out;
    }

    private static String sum(JsonNode page, String area) {
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode e : page.get("history")) {
            sum = area.equals(e.get("area").asString()) ? sum.add(new BigDecimal(e.get("amount").asString())) : sum;
        }
        return plain(sum);
    }
}
