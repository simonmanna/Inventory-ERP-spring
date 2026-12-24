package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108, the rule of the two dates. An old balance is part of the opening figure of the period it was posted in,
 * shown apart, and never of the movement; opening + movement = closing = the ledger. The example of the ADR: 10,000,000
 * in the bank at the cut-off date and 2,000,000 received last month. This month another old balance of 3,000,000 is
 * found, last month is closed already, and 1,000,000 is received.
 */
class OldBalancesAreOpeningIT extends SameBusinessFixtures {

    /** One line of the example's table. */
    private record Figures(BigDecimal opening, BigDecimal old, BigDecimal movement, BigDecimal closing) {
        static Figures of(Object opening, Object old, Object movement, Object closing) {
            return new Figures(dec(opening), dec(old), dec(movement), dec(closing));
        }

        private static BigDecimal dec(Object v) {
            BigDecimal d = v == null ? BigDecimal.ZERO : new BigDecimal(v instanceof JsonNode n ? n.asString()
                    : v.toString());
            return d.signum() == 0 ? BigDecimal.ZERO : new BigDecimal(d.stripTrailingZeros().toPlainString());
        }
    }

    private static final Figures BANK_LAST_MONTH = Figures.of(10_000_000, 10_000_000, 2_000_000, 12_000_000);
    private static final Figures BANK_THIS_MONTH = Figures.of(15_000_000, 3_000_000, 1_000_000, 16_000_000);
    /**
     * Buyer A: OLD-001 of 2,500,000 at the cut-off, invoice 2,360,000, paid 2,000,000; then OLD-009, 1,180,000 and
     * 1,000,000.
     */
    private static final Figures OWED_LAST_MONTH = Figures.of(2_500_000, 2_500_000, 360_000, 2_860_000);
    private static final Figures OWED_THIS_MONTH = Figures.of(3_193_000, 333_000, 180_000, 3_373_000);

    private Shop s;
    private String last;
    private String thisOne;

    @BeforeAll
    void example() {
        s = shop();
        String today = today(s.books);
        last = "from=" + lastMonth() + "&to=" + thisMonth().minusDays(1);
        thisOne = "from=" + thisMonth() + "&to=" + today;
        cutOff(s.books, lastMonth());
        postOld(s.books, with(debt(s.partner("Buyer A"), 2_500_000, "OLD-001"), "dueDate", lastMonth().minusDays(20)
                .toString()));
        oldBank(s, start(lastMonth(), KAMPALA), 10_000_000);
        old(s, start(lastMonth(), KAMPALA), vatAccount(), -540_000); // VAT still owed for the months before the cut-off
        String first = sale(s, "/invoices", "Buyer A", lastMonth().plusDays(4), lastMonth().plusDays(18), s.service, 1,
                2_000_000, "invoice 1");
        pay(s, "/payments", "Buyer A", first, lastMonth().plusDays(9), 2_000_000);
        closePeriod(s.books, lastMonth().plusDays(3).toString());
        oldBank(s, Instant.now(), 3_000_000);
        postOld(s.books, debt(s.partner("Buyer A"), 333_000, "OLD-009"));
        LocalDate day = LocalDate.parse(today);
        pay(s, "/payments", "Buyer A", sale(s, "/invoices", "Buyer A", day, day.plusDays(30), s.service, 1, 1_000_000,
                "invoice 2"), day, 1_000_000);
    }

    // ------------------------------------------------------------------ the bank

    @Test
    @DisplayName("trial balance and account activity")
    void trialBalance() {
        bank("fs.trial-balance", p -> {
            JsonNode v = row(run("fs.trial-balance", p), "code", "1100").get("values");
            return Figures.of(v.get("openingDebit"), v.get("oldDebit"), v.get("debit"), v.get("closingDebit"));
        });
        bank("gl.account-activity", p -> {
            JsonNode v = row(run("gl.account-activity", p), "code", "1100").get("values");
            return Figures.of(v.get("opening"), v.get("old"), v.get("debit"), v.get("closing"));
        });
        // this route has no column for the opening balance: the old balances come apart
        for (String p : List.of(last, thisOne)) {
            JsonNode tb = get("/reports/accounting/trial-balance?" + p);
            assertThat(by(tb.get("rows"), "code", "1100").get("debit").asString()).isEqualTo(p.equals(last) ? "2000000"
                    : "1000000");
            assertThat(by(tb.get("oldBalances").get("rows"), "code", "1100").get("debit").asString()).isEqualTo(
                    p.equals(last) ? "10000000" : "3000000");
            assertThat(tb.get("balanced").asBoolean()).isTrue();
            assertThat(tb.get("oldBalances").get("balanced").asBoolean()).isTrue();
        }
        JsonNode asOf = get("/reports/accounting/trial-balance?to=" + today(s.books));
        assertThat(by(asOf.get("rows"), "code", "1100").get("balance").asString()).isEqualTo("16000000");
        assertThat(asOf.has("oldBalances")).as("up to a day there is no movement").isFalse();
    }

    @Test
    @DisplayName("general ledger, detailed report and account ledger list no old balance as a line")
    void ledgers() {
        String account = account(s.books.org(), "1100");
        bank("gl.general-ledger", p -> {
            JsonNode rows = run("gl.general-ledger", p).get("rows");
            JsonNode closing = by(rows, "id", "C:" + account).get("values");
            return Figures.of(by(rows, "id", "A:" + account).get("values").get("balance"),
                    by(rows, "id", "OLD:" + account).get("values").get("balance"), closing.get("debit"),
                    closing.get("balance"));
        });
        bank("detailed report", p -> {
            JsonNode a = by(get("/reports/accounting/detailed?" + p).get("accounts"), "code", "1100");
            assertThat(a.get("lines")).hasSize(1);
            assertThat(a.get("lines").get(0).get("balance").asString())
                    .as("the running balance ends at the closing one").isEqualTo(a.get("closing").asString());
            return Figures.of(a.get("opening"), a.get("oldBalances"), a.get("movement"), a.get("closing"));
        });
        bank("account ledger", p -> {
            JsonNode a = get("/reports/accounting/account-ledger/" + account + "?" + p);
            assertThat(a.get("lines")).hasSize(1);
            assertThat(a.get("lines").get(0).get("balance").asString()).isEqualTo(a.get("closingBalance").asString());
            return Figures.of(a.get("openingBalance"), a.get("oldBalances"), a.get("lines").get(0).get("debit"), a.get(
                    "closingBalance"));
        });
        JsonNode paged = get("/reports/accounting/account-ledger/" + account + "?page=1&pageSize=1");
        assertThat(paged.get("openingBalance").asString()).as("without a first day old balances are opening too")
                .isEqualTo("13000000");
        assertThat(paged.get("total").asInt()).isEqualTo(2);
        assertThat(paged.get("closingBalance").asString()).isEqualTo("16000000");
    }

    @Test
    @DisplayName("cash flow: no money came in with an old balance")
    void cashFlow() {
        for (String report : List.of("fs.cash-flow", "fs.cash-flow-direct")) {
            String column = report.equals("fs.cash-flow") ? "CURRENT" : "amount";
            bank(report, p -> {
                JsonNode answer = run(report, p);
                JsonNode rows = answer.get("rows");
                assertThat(answer.get("checks").toString()).as(report).doesNotContain("\"ok\":false");
                BigDecimal opening = new BigDecimal(by(rows, "id", "OPENING_CASH").get("values").get(column)
                        .asString());
                BigDecimal closing = new BigDecimal(by(rows, "id", "CLOSING_CASH").get("values").get(column)
                        .asString());
                return Figures.of(opening, by(rows, "id", "OLD_BALANCES").get("values").get(column), closing.subtract(
                        opening), closing);
            });
        }
        bank("cash flow statement", p -> {
            JsonNode c = get("/reports/accounting/cash-flow?" + p);
            assertThat(c.get("reconciled").asBoolean()).isTrue();
            assertThat(c.get("operating").asString()).isEqualTo(c.get("netCashFlow").asString());
            assertThat(c.get("financing").asString()).as("no money from the owners").isEqualTo("0");
            assertThat(c.get("actualClosingCash").asString()).isEqualTo(c.get("closingCash").asString());
            return Figures.of(c.get("openingCash"), c.get("oldBalances"), c.get("netCashFlow"), c.get("closingCash"));
        });
        bank("money page", p -> {
            JsonNode m = get("/accounts/cash-flow/report?" + p).get("summary");
            assertThat(m.get("movementCount").asInt()).isEqualTo(1);
            return Figures.of(m.get("openingBalance"), m.get("oldBalances"), m.get("netChange"),
                    m.get("closingBalance"));
        });
        bank("cash.cash-book", p -> {
            String account = account(s.books.org(), "1100");
            JsonNode rows = run("cash.cash-book", p).get("rows");
            JsonNode closing = by(rows, "id", "C:" + account).get("values");
            return Figures.of(by(rows, "id", "A:" + account).get("values").get("balance"),
                    by(rows, "id", "OLD:" + account).get("values").get("balance"), closing.get("debit"),
                    closing.get("balance"));
        });
    }

    // ------------------------------------------------------------------ the customer

    @Test
    @DisplayName("customer statement: old invoices are the balance brought forward, by their old number")
    void statement() {
        String buyer = s.partner("Buyer A");
        Map<String, String> was = new LinkedHashMap<>(Map.of(last, "OLD-001", thisOne, "OLD-009"));
        owed("customer statement", p -> {
            JsonNode st = get("/reports/ar/customers/" + buyer + "/statement?" + p);
            assertThat(st.get("lines")).as("an invoice and a payment").hasSize(2);
            assertThat(st.get("oldBalances").get("lines")).hasSize(1);
            assertThat(st.get("oldBalances").get("lines").get(0).get("oldNumber").asString()).isEqualTo(was.get(p));
            return Figures.of(st.get("openingBalance"), st.get("oldBalances").get("total"),
                    new BigDecimal(st.get("totalDebit").asString()).subtract(new BigDecimal(st.get("totalCredit")
                    .asString())), st.get("closingBalance"));
        });
        owed("sales statement", p -> {
            JsonNode st = get("/sales/statements/" + buyer + "?" + p);
            return Figures.of(st.get("openingBalance"), st.get("oldBalances").get("total"),
                    new BigDecimal(st.get("totalDebit").asString()).subtract(new BigDecimal(st.get("totalCredit")
                    .asString())), st.get("closingBalance"));
        });
        for (String report : List.of("ar.customer-statement", "ar.customer-ledger")) {
            owed(report, p -> {
                JsonNode rows = run(report, p, "partnerIds", List.of(buyer)).get("rows");
                JsonNode closing = by(rows, "id", "C:" + buyer).get("values");
                return Figures.of(by(rows, "id", "P:" + buyer).get("values").get("balance"),
                        by(rows, "id", "OLD:" + buyer).get("values").get("balance"), new BigDecimal(closing.get("debit")
                        .asString()).subtract(new BigDecimal(closing.get("credit").asString())),
                        closing.get("balance"));
            });
        }
        String all = get("/reports/ar/customers/" + buyer + "/statement?" + thisOne).get("aging").toString();
        assertThat(all).as("open items name the old invoice").contains("\"oldNumber\":\"OLD-001\"").contains(
                "\"oldNumber\":\"OLD-009\"");
    }

    // ------------------------------------------------------------------ equity, tax, balance sheet

    @Test
    @DisplayName("changes in equity: what the old books were worth is no contribution of the period")
    void equity() {
        // 10,000,000 + 2,500,000 − 540,000 at the cut-off; 3,000,000 + 333,000 found later
        for (Map.Entry<String, List<String>> e : Map.of(last, List.of("11960000", "11960000", "2000000", "13960000"),
                thisOne, List.of("17293000", "3333000", "1000000", "18293000")).entrySet()) {
            JsonNode rows = run("fs.changes-in-equity", e.getKey()).get("rows");
            BigDecimal opening = new BigDecimal(by(rows, "id", "OPENING").get("values").get("total").asString());
            BigDecimal closing = new BigDecimal(by(rows, "id", "CLOSING").get("values").get("total").asString());
            assertThat(Figures.of(opening, by(rows, "id", "OLD_BALANCES").get("values").get("total"), closing.subtract(
                    opening), closing)).as(e.getKey()).isEqualTo(Figures.of(e.getValue().get(0), e.getValue().get(1), e
                            .getValue().get(2), e.getValue().get(3)));
        }
    }

    @Test
    @DisplayName("VAT settlement and VAT report leave the VAT of the old books out")
    void vat() {
        assertThat(balance(s.books, codeOf(vatAccount()))).isEqualTo("-1080000"); // 540,000 old + 360,000 + 180,000
        for (String p : List.of(last, thisOne)) {
            String mine = p.equals(last) ? "360000" : "180000";
            assertThat(get("/tax-settlements/preview?" + p).get("outputTax").asString()).as(p).isEqualTo(mine);
        }
    }

    @Test
    @DisplayName("only balance sheet accounts change; sub-ledgers and ledger agree")
    void sound() {
        assertThat(balance(s.books, "1100")).isEqualTo("16000000");
        JsonNode pnl = pnl(s.books, lastMonth().toString(), today(s.books));
        assertThat(pnl.get("netProfit").asString()).as("two sales of 2,000,000 and 1,000,000").isEqualTo("3000000");
        nightlyTieOut(s);
        JsonNode tie = get("/reports/accounting/tieout");
        assertThat(tie.get("arBalanced").asBoolean() && tie.get("apBalanced").asBoolean()).as(tie.toString()).isTrue();
        assertThat(tie.get("arDetails").get("glBalance").asString()).isEqualTo("3373000");
        assertThat(tie.get("arDetails").get("subLedgerBalance").asString()).isEqualTo("3373000");
        ledgerIsSound(s.books);
    }

    // ------------------------------------------------------------------ helpers

    @FunctionalInterface
    private interface Read {
        Figures of(String period);
    }

    private void bank(String report, Read read) {
        holds(report, read, BANK_LAST_MONTH, BANK_THIS_MONTH, balance(s.books, "1100"));
    }

    private void owed(String report, Read read) {
        holds(report, read, OWED_LAST_MONTH, OWED_THIS_MONTH, balance(s.books, "1300"));
    }

    /**
     * The four figures of both months; the second closing is the ledger, and only late old balances lie between them.
     */
    private void holds(String report, Read read, Figures lastMonth, Figures thisMonth, String ledger) {
        Figures a = read.of(last);
        Figures b = read.of(thisOne);
        assertThat(List.of(a, b)).as(report).isEqualTo(List.of(lastMonth, thisMonth));
        for (Figures f : List.of(a, b)) {
            assertThat(f.opening().add(f.movement())).as(report + ": opening + movement = closing")
                    .isEqualByComparingTo(f.closing());
        }
        assertThat(b.closing()).as(report + ": closing = ledger").isEqualByComparingTo(ledger);
        assertThat(b.opening().subtract(a.closing())).as(report + ": what was entered late")
                .isEqualByComparingTo(b.old());
    }

    private JsonNode get(String path) {
        return okAs(s.books, 200, "GET", path, null);
    }

    private JsonNode run(String report, String period, Object... more) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (String part : period.split("&")) {
            body.put(part.substring(0, part.indexOf('=')), part.substring(part.indexOf('=') + 1));
        }
        for (int i = 0; i < more.length; i += 2) {
            body.put((String) more[i], more[i + 1]);
        }
        return okAs(s.books, 200, "POST", "/reports/run/" + report, body);
    }

    private static JsonNode row(JsonNode report, String column, String value) {
        for (JsonNode r : report.get("rows")) {
            if (value.equals(r.get("values").path(column).asString(""))) {
                return r;
            }
        }
        throw new AssertionError("no row " + value + " in " + report);
    }

    private static JsonNode by(JsonNode list, String field, String value) {
        List<String> have = new ArrayList<>();
        for (JsonNode r : list) {
            if (value.equals(r.path(field).asString(""))) {
                return r;
            }
            have.add(r.path(field).asString(""));
        }
        throw new AssertionError("no " + value + " in " + have);
    }

    private String vatAccount() {
        return mapped(s.books.org(), "tax_payable");
    }

    private String codeOf(String accountId) {
        return jdbc.sql("SELECT code FROM \"Account\" WHERE id = ?").param(accountId).query(String.class).single();
    }
}
