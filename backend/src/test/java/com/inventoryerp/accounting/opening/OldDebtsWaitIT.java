package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.alerts.spi.AlertItem;
import com.inventoryerp.alerts.spi.AlertScan;
import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.invoicing.application.CreditLimitAlertSource;
import com.inventoryerp.sync.application.SyncSalesScopes;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108, step 2b: while a company is still moving from its old books, an old debt is owed and overdue like any
 * other, but nobody is reminded of it, charged for it or refused credit over it. An ordinary overdue invoice beside it,
 * and an old debt from the older Opening Balances page, are chased as always. When the move is finished the old debts
 * count.
 */
class OldDebtsWaitIT extends OpeningMigrationFixtures {

    private static final int OLD = 2_500_000;

    @Autowired
    CreditService credit;
    @Autowired
    CreditLimitAlertSource limitAlerts;
    @Autowired
    SyncSalesScopes offline;

    /** The company moved three months ago, so an ordinary invoice can be 45 days late. */
    private static LocalDate moved() {
        return cutOffDay().minusMonths(3);
    }

    private Books moving() {
        Books b = shop("letter");
        cutOff(b, moved());
        return b;
    }

    /** A company with reminders from the first day, which charge a fee and stop the customer's credit. */
    private Books shop(String channel) {
        Books b = company(KAMPALA);
        LocalDate m = moved();
        monthlyPeriods(b, m.minusMonths(1), m, m.plusMonths(1), m.plusMonths(2), m.plusMonths(3));
        okAs(b, 201, "POST", "/sales/collections/levels", Map.of("sequence", 1, "name", "Reminder", "daysOverdue", 1,
                "channel", channel, "subject", "Reminder", "body", "{{amount}}, {{days}} days", "feeAmount", 5_000,
                "setCreditHold", true));
        return b;
    }

    /** Old invoice of 2,500,000, due ten days before the move. */
    private JsonNode oldDebt(Books b, String customer) {
        return postOld(b, with(with(debt(customer, OLD, "OLD-001"), "oldDate", moved().minusDays(40).toString()),
                "dueDate", moved().minusDays(10).toString()));
    }

    private String buyer(Books b, String name, int limit) {
        String id = okAs(b, 201, "POST", "/partners", Map.of("code", "W-" + UUID.randomUUID().toString()
                .substring(0, 6), "name", name, "isCustomer", true, "email", email(name))).get("id").asString();
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = ? WHERE id = ?").params(limit, id).update();
        });
        return id;
    }

    private static String email(String name) {
        return name.toLowerCase().replace(' ', '-') + "@old-debts.test";
    }

    /** An ordinary invoice that is 45 days late. */
    private String lateInvoice(Books b, String customer, int amount) {
        LocalDate due = LocalDate.parse(today(b)).minusDays(45);
        String id = good(moneyAs(b, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", due.minusDays(5)
                .toString(), "dueDate", due.toString(), "lines", List.of(Map.of("description", "Late one", "quantity",
                        1, "unitPrice", amount))))).get("id").asString();
        good(moneyAs(b, "POST", "/invoices/" + id + "/post", Map.of()));
        return id;
    }

    private int oldDays(Books b) {
        return (int) ChronoUnit.DAYS.between(moved().minusDays(10), LocalDate.parse(today(b)));
    }

    private JsonNode get(Books b, String path) {
        return okAs(b, 200, "GET", path, null);
    }

    private List<JsonNode> reminders(Books b, String customer) {
        List<JsonNode> out = new ArrayList<>();
        okAs(b, 201, "POST", "/sales/collections/runs", Map.of()).get("entries").forEach(e -> {
            if (customer.equals(e.get("partnerId").asString())) {
                out.add(e);
            }
        });
        return out;
    }

    private JsonNode worklist(Books b, String customer) {
        for (JsonNode r : get(b, "/sales/collections/worklist")) {
            if (customer.equals(r.get("partnerId").asString())) {
                return r;
            }
        }
        return null;
    }

    private JsonNode exposure(Books b, String customer) {
        return get(b, "/credit/partners/" + customer + "/exposure");
    }

    private JsonNode card(Books b, String customer) {
        return get(b, "/sales/collections/partners/" + customer + "/followup");
    }

    private long drafts(Books b, String customer) {
        return get(b, "/invoices?partnerId=" + customer + "&status=draft").get("meta").get("total").asLong();
    }

    private static void amount(JsonNode value, int expected) {
        assertThat(new BigDecimal(value.asString())).isEqualByComparingTo(BigDecimal.valueOf(expected));
    }

    // ------------------------------------------------------------------ reminders, fees, statements

    @Test
    @DisplayName("an old debt alone: overdue at once, but no reminder, fee, hold, worklist or statement")
    void nobodyIsRemindedOfAnOldDebt() {
        Books b = moving();
        String c = buyer(b, "Old debtor", 0);
        oldDebt(b, c);

        JsonNode aging = get(b, "/reports/ar/aging");
        assertThat(aging.toString()).as("it is shown as overdue at once").contains("OLD-001");
        assertThat(aging.get("rows").get(0).get("daysOverdue").asInt()).isEqualTo(oldDays(b));

        assertThat(reminders(b, c)).isEmpty();
        assertThat(drafts(b, c)).as("no late fee").isZero();
        assertThat(exposure(b, c).get("creditHold").asBoolean()).isFalse();
        assertThat(worklist(b, c)).isNull();

        JsonNode card = card(b, c);
        amount(card.get("amountDue"), OLD);
        amount(card.get("amountOverdue"), OLD);
        assertThat(card.get("daysOverdue").asInt()).isEqualTo(oldDays(b));
        amount(card.get("oldDebts"), OLD);
        assertThat(card.get("lines").get(0).get("oldDebt").asBoolean()).isTrue();
        assertThat(card.get("status").asString()).isEqualTo("no_action_needed");
        assertThat(card.get("suggestedLevel").isNull()).isTrue();

        JsonNode run = okAs(b, 200, "POST", "/sales/collections/statements", Map.of());
        assertThat(run.get("sent").asInt()).isZero();
        assertThat(run.get("oldDebts").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("with an ordinary overdue invoice beside it only that one is chased, and the fee is charged once")
    void onlyTheOrdinaryInvoiceIsChased() {
        Books b = moving();
        String c = buyer(b, "Late buyer", 0);
        oldDebt(b, c);
        String late = lateInvoice(b, c, 100_000);
        String other = buyer(b, "Other buyer", 0);
        invoice(b, other, 70_000);

        JsonNode card = card(b, c);
        amount(card.get("amountDue"), OLD + 100_000);
        assertThat(card.get("daysOverdue").asInt()).isEqualTo(oldDays(b));
        assertThat(card.get("status").asString()).isEqualTo("in_need_of_action");
        assertThat(card.get("suggestedLevel").get("sequence").asInt()).isEqualTo(1);
        JsonNode row = worklist(b, c);
        amount(row.get("open"), 100_000);
        amount(row.get("d60"), 100_000);
        amount(row.get("over90"), 0);

        List<JsonNode> sent = reminders(b, c);
        assertThat(sent).hasSize(1);
        amount(sent.getFirst().get("overdueAmount"), 100_000);
        assertThat(sent.getFirst().get("maxDaysOverdue").asInt()).isEqualTo(45);
        assertThat(sent.getFirst().get("invoices").toString()).contains(late).doesNotContain("OB-");
        assertThat(sent.getFirst().get("feeInvoiceId").asString()).isNotBlank();
        assertThat(drafts(b, c)).isEqualTo(1);

        JsonNode run = okAs(b, 200, "POST", "/sales/collections/statements", Map.of());
        assertThat(run.get("sent").asInt()).as("the customer without old debts gets a statement").isEqualTo(1);
        assertThat(run.get("oldDebts").asInt()).isEqualTo(1);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("a reminder by e-mail comes without the statement, which would ask for the old debt as well")
    void reminderByEmail(CapturedOutput mail) {
        Books b = shop("email");
        cutOff(b, moved());
        String c = buyer(b, "Mailed with old debt", 0);
        oldDebt(b, c);
        lateInvoice(b, c, 100_000);
        String other = buyer(b, "Mailed without", 0);
        lateInvoice(b, other, 70_000);

        assertThat(reminders(b, c)).hasSize(1);
        assertThat(mail.getAll()).contains(
                "to=" + email("Mailed with old debt") + " subject=Reminder attachment=-",
                "to=" + email("Mailed without") + " subject=Reminder attachment=statement.pdf");
    }

    @Test
    @DisplayName("statements to every customer leave out who has an old debt; to a customer somebody chose they go")
    void statementsToEverybody() {
        Books b = moving();
        String c = buyer(b, "Only old", 0);
        oldDebt(b, c);
        String both = buyer(b, "Old and new", 0);
        oldDebt(b, both);
        invoice(b, both, 40_000);
        String other = buyer(b, "Only new", 0);
        invoice(b, other, 70_000);

        JsonNode all = okAs(b, 200, "POST", "/sales/statements/send-bulk", Map.of());
        assertThat(all.get("total").asInt()).isEqualTo(1);
        assertThat(all.get("sent").asInt()).isEqualTo(1);
        assertThat(all.get("results").get(0).get("partnerId").asString()).isEqualTo(other);
        assertThat(all.get("oldDebts").asInt()).isEqualTo(2);
        JsonNode chosen = okAs(b, 200, "POST", "/sales/statements/send-bulk", Map.of("partnerIds", List.of(c)));
        assertThat(chosen.get("sent").asInt()).isEqualTo(1);
        assertThat(chosen.has("oldDebts")).isFalse();
    }

    @Test
    @DisplayName("a promise to pay is for what is asked for, or for the old debt when that is all the customer owes")
    void promises() {
        Books b = moving();
        String c = buyer(b, "Promises both", 0);
        oldDebt(b, c);
        lateInvoice(b, c, 100_000);
        String only = buyer(b, "Promises old", 0);
        oldDebt(b, only);
        String day = LocalDate.parse(today(b)).plusDays(3).toString();
        for (Map.Entry<String, Integer> e : Map.of(c, 100_000, only, OLD).entrySet()) {
            JsonNode card = okAs(b, 200, "PUT", "/sales/collections/partners/" + e.getKey() + "/followup", Map.of(
                    "promisedDate", day));
            amount(card.get("promise").get("amount"), e.getValue());
        }
    }

    // ------------------------------------------------------------------ credit

    @Test
    @DisplayName("credit in the office: an old debt uses no limit, and is no overdue invoice for a hard credit policy")
    void officeCredit() {
        Books b = moving();
        okAs(b, 200, "PUT", "/credit/policy", Map.of("overdueDays", 30, "overdueAction", "hard", "autoHold", true,
                "enforcePeriodAndReview", true));
        String c = buyer(b, "Credit buyer", 1_000_000);
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("UPDATE \"Partner\" SET \"creditPeriodDays\" = 0 WHERE id = ?").param(c).update();
        });
        JsonNode old = oldDebt(b, c);

        JsonNode e = exposure(b, c);
        amount(e.get("exposure"), 0);
        amount(e.get("headroom"), 1_000_000);
        amount(e.get("overdue").get("amount"), 0);
        amount(e.get("oldDebts").get("amount"), OLD);
        amount(e.get("oldDebts").get("overdue"), OLD);
        assertThat(e.get("oldDebts").get("maxDays").asInt()).isEqualTo(oldDays(b));
        JsonNode control = get(b, "/credit-control/customers/" + c);
        assertThat(control.get("exceeded").asBoolean()).isFalse();
        amount(control.get("openReceivables"), 0);
        amount(control.get("oldDebts"), OLD);
        assertThat(get(b, "/credit/review-queue").toString()).doesNotContain(c);
        JsonNode compared = null;
        for (JsonNode r : get(b, "/credit/reconciliation")) {
            compared = c.equals(r.get("partnerId").asString()) ? r : compared;
        }
        amount(compared.get("difference"), 0);

        JsonNode order = confirmed(b, c, 400_000);
        assertThat(order.get("onHold").asBoolean()).as(order.toString()).isFalse();
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(credit.autoHold()).as("the daily hold").isEmpty();
            assertThat(limitAlerts.collect(new AlertScan(b.org(), LocalDate.parse(today(b)), new BigDecimal("80")))
                    .stream().map(AlertItem::title)).as("the alert near the limit").isEmpty();
        });

        // a payment on the old debt is taken off it, and changes nothing else
        good(moneyAs(b, "POST", "/payments", Map.of("partnerId", c, "paymentDate", today(b), "amount", 750_000,
                "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", line(old, 1).get("document")
                        .get("id").asString(), "amount", 750_000)))));
        e = exposure(b, c);
        amount(e.get("exposure"), 400_000);
        amount(e.get("oldDebts").get("amount"), OLD - 750_000);

        // an ordinary invoice that is late is another matter
        lateInvoice(b, c, 100_000);
        order = confirmed(b, c, 10_000);
        assertThat(order.get("onHold").asBoolean()).isTrue();
        assertThat(order.get("holdReason").asString()).contains("Invoices overdue by 45 days",
                "An invoice is older than the customer's credit period");
        inTenant(b.org(), b.ownerId(), () -> assertThat(credit.autoHold()).containsExactly(c));
    }

    @Test
    @DisplayName("the limit of a group, a quotation, the offline till and the advice leave the old debt out as well")
    void groupQuotationOfflineAndAdvice() {
        Books b = moving();
        String head = buyer(b, "Head office", 1_000_000);
        String c = buyer(b, "Its shop", 600_000);
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("UPDATE \"Partner\" SET \"parentId\" = ? WHERE id = ?").params(head, c).update();
        });
        oldDebt(b, c);

        amount(exposure(b, c).get("group").get("exposure"), 0);
        JsonNode order = confirmed(b, c, 500_000);
        assertThat(order.get("onHold").asBoolean()).as(order.toString()).isFalse();
        amount(exposure(b, c).get("group").get("exposure"), 500_000);

        JsonNode quoted = good(moneyAs(b, "POST", "/sales/quotations", Map.of("partnerId", c, "lines", List.of(Map.of(
                "productId", service(b, 50_000), "quantity", 1, "unitPrice", 50_000))))).get("id");
        JsonNode credit = get(b, "/sales/quotations/" + quoted.asString()).get("credit");
        amount(credit.get("openReceivables"), 0);
        amount(credit.get("overdueReceivables"), 0);
        amount(credit.get("oldDebts"), OLD);
        assertThat(credit.get("exceeded").asBoolean()).isFalse();

        inTenant(b.org(), b.ownerId(), () -> {
            Map<String, Object> till = offline.read("customerCredit", null).stream().filter(r -> c.equals(r.get("id")))
                    .findFirst().orElseThrow();
            assertThat(new BigDecimal(till.get("exposure").toString())).as("an offline till takes the same figure")
                    .isEqualByComparingTo("500000");
            assertThat(new BigDecimal(till.get("overdue").toString())).isEqualByComparingTo("0");
        });

        String advice = get(b, "/sales/advisor").toString();
        assertThat(advice).as("no advice to stop their order").doesNotContain("overdue_with_open_orders");
        lateInvoice(b, c, 70_000);
        advice = get(b, "/sales/advisor").toString();
        assertThat(advice).contains("overdue_with_open_orders").contains("70000 overdue");
    }

    @Test
    @DisplayName("pages about the customer show all they owe; the use of the credit limit is without the old debt")
    void whatPagesAndReportsShow() {
        Books b = moving();
        String c = buyer(b, "Shown buyer", 1_000_000);
        oldDebt(b, c);
        lateInvoice(b, c, 100_000);

        JsonNode page = get(b, "/crm/customers/" + c).get("credit");
        amount(page.get("openReceivables"), OLD + 100_000);
        amount(page.get("overdueReceivables"), OLD + 100_000);
        amount(page.get("headroom"), 900_000);
        amount(page.get("oldDebts"), OLD);
        JsonNode till = get(b, "/pos/customers/" + c + "/statement");
        amount(till.get("outstanding"), 100_000);
        amount(till.get("oldDebts"), OLD);

        JsonNode use = okAs(b, 200, "POST", "/reports/run/ar.credit-utilization", Map.of("asOf", today(b)));
        JsonNode row = use.get("rows").get(0).get("values");
        amount(row.get("outstanding"), OLD + 100_000);
        amount(row.get("oldDebts"), OLD);
        amount(row.get("available"), 900_000);
        amount(row.get("utilization"), 10);
        assertThat(use.get("checks").get(0).get("ok").asBoolean()).as("nobody is over the limit").isTrue();
        JsonNode owed = get(b, "/sales/report-center/run/outstanding-balances");
        amount(owed.get("rows").get(0).get("net"), OLD + 100_000);
        amount(owed.get("rows").get(0).get("limitUsed"), 10);
        assertThat(owed.get("rows").get(0).has("waiting")).isFalse();
        assertThat(owed.get("notes").toString()).contains("Old debts use no credit limit");
        String day = today(b);
        JsonNode deck = get(b, "/sales/analytics/presentation?from=" + day + "&to=" + day).get("receivables");
        amount(deck.get("overdue"), OLD + 100_000);
        amount(deck.get("overdueWaiting"), OLD);
    }

    @Test
    @DisplayName("an old debt in dollars counts in shillings at its own rate, and without a due date it is never late")
    void dollarsWithoutDueDate() {
        Books b = moving();
        String c = buyer(b, "Dollar buyer", 1_000_000);
        postOld(b, with(with(debt(c, 1_000, "OLD-USD"), "currencyCode", "USD"), "exchangeRate", 3_700));

        JsonNode old = exposure(b, c).get("oldDebts");
        amount(old.get("amount"), 3_700_000);
        amount(old.get("overdue"), 0);
        assertThat(old.get("maxDays").asInt()).isZero();
        String quote = good(moneyAs(b, "POST", "/sales/quotations", Map.of("partnerId", c, "lines", List.of(Map.of(
                "productId", service(b, 50_000), "quantity", 1, "unitPrice", 50_000))))).get("id").asString();
        amount(get(b, "/sales/quotations/" + quote).get("credit").get("oldDebts"), 3_700_000);
        assertThat(reminders(b, c)).isEmpty();
    }

    private String service(Books b, int price) {
        return okAs(b, 201, "POST", "/products", Map.of("code", "S-" + UUID.randomUUID().toString().substring(0, 6),
                "name", "Service", "productType", "service", "salesPrice", price, "costPrice", 0, "trackInventory",
                false)).get("id").asString();
    }

    private JsonNode confirmed(Books b, String customer, int amount) {
        String id = good(moneyAs(b, "POST", "/sales/orders", Map.of("partnerId", customer, "lines", List.of(Map.of(
                "productId", service(b, amount), "quantity", 1, "unitPrice", amount))))).get("id").asString();
        return good(moneyAs(b, "POST", "/sales/orders/" + id + "/confirm", null));
    }

    @Test
    @DisplayName("credit at the till: the old debt is shown beside what counts, and the limit is there to be used")
    void tillCredit() {
        Books b = moving();
        String c = buyer(b, "Till buyer", 1_000_000);
        oldDebt(b, c);
        Till till = new Till(b);

        JsonNode standing = get(b, "/pos/customers/" + c + "/credit");
        amount(standing.get("outstanding"), 0);
        amount(standing.get("available"), 1_000_000);
        amount(standing.get("oldDebts"), OLD);
        good(till.onAccount(c, 900));
        assertThat(refused(400, till.onAccount(c, 200))).isEqualTo(
                "Credit limit exceeded: outstanding 900000 + 200000 > limit 1000000");
        amount(get(b, "/pos/customers/" + c + "/credit").get("oldDebts"), OLD);
    }

    /** A till that sells a service. */
    private final class Till {
        final Books books;
        final String service;
        final String session;

        Till(Books b) {
            books = b;
            service = okAs(b, 201, "POST", "/products", Map.of("code", "TILL", "name", "Counter service", "productType",
                    "service", "salesPrice", 1_000, "costPrice", 0, "trackInventory", false)).get("id").asString();
            String register = okAs(b, 201, "POST", "/cash-registers", Map.of("code", "T1", "name", "Till 1")).get("id")
                    .asString();
            session = good(moneyAs(b, "POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat",
                    0))).get("id").asString();
        }

        /** Sells on account, for so many times the price of 1,000. */
        Res onAccount(String customer, int thousands) {
            Map<String, Object> sale = new LinkedHashMap<>(Map.of("partnerId", customer, "cashSessionId", session,
                    "settleMode", "credit", "lines", List.of(Map.of("productId", service, "description", "Service",
                            "quantity", thousands, "unitPrice", 1_000))));
            return moneyAs(books, "POST", "/pos/checkout", sale);
        }
    }

    // ------------------------------------------------------------------ companies in which old debts count

    @Test
    @DisplayName("an old debt from the older page is chased and counted as before, in a company without a cut-off date")
    void theOlderPageStaysAsItIs() {
        Books b = shop("letter");
        String c = buyer(b, "Older page", 1_000_000);
        good(moneyAs(b, "POST", "/opening-balances", Map.of("date", moved().toString(), "customers", List.of(Map.of(
                "partnerId", c, "amount", OLD, "dueDate", moved().plusDays(5).toString(), "reference", "OLD-001")))));

        JsonNode e = exposure(b, c);
        amount(e.get("exposure"), OLD);
        assertThat(e.has("oldDebts")).isFalse();
        assertThat(get(b, "/credit-control/customers/" + c).get("exceeded").asBoolean()).isTrue();
        amount(worklist(b, c).get("open"), OLD);
        JsonNode card = card(b, c);
        assertThat(card.get("status").asString()).isEqualTo("in_need_of_action");
        assertThat(card.has("oldDebts")).isFalse();
        assertThat(card.get("lines").get(0).has("oldDebt")).isFalse();
        JsonNode standing = get(b, "/pos/customers/" + c + "/credit");
        amount(standing.get("available"), 0);
        assertThat(standing.has("oldDebts")).isFalse();
        assertThat(reminders(b, c)).hasSize(1);
        JsonNode run = okAs(b, 200, "POST", "/sales/collections/statements", Map.of());
        assertThat(run.get("sent").asInt()).isEqualTo(1);
        assertThat(run.has("oldDebts")).isFalse();
    }

    @Test
    @DisplayName("entered on the older page first, then a cut-off date: that debt still counts, the later one waits")
    void olderPageThenTheMove() {
        Books b = shop("letter");
        String c = buyer(b, "Entered before", 1_000_000);
        good(moneyAs(b, "POST", "/opening-balances", Map.of("date", moved().toString(), "customers", List.of(Map.of(
                "partnerId", c, "amount", 800_000, "dueDate", moved().plusDays(5).toString(), "reference", "OLD-1")))));
        cutOff(b, moved());
        oldDebt(b, c);

        JsonNode e = exposure(b, c);
        amount(e.get("exposure"), 800_000);
        amount(e.get("oldDebts").get("amount"), OLD);
        amount(worklist(b, c).get("open"), 800_000);
        List<JsonNode> sent = reminders(b, c);
        assertThat(sent).hasSize(1);
        amount(sent.getFirst().get("overdueAmount"), 800_000);
    }

    @Test
    @DisplayName("once the move is finished the old debts count; opened again, only those of the new round wait")
    void afterTheMove() {
        Books b = moving();
        String c = buyer(b, "First round", 1_000_000);
        oldDebt(b, c);
        round(b, "finished", 1);
        amount(exposure(b, c).get("exposure"), OLD);
        assertThat(exposure(b, c).has("oldDebts")).isFalse();
        amount(worklist(b, c).get("open"), OLD);

        round(b, "open", 2);
        String late = buyer(b, "Second round", 1_000_000);
        oldDebt(b, late);
        amount(exposure(b, c).get("exposure"), OLD);
        amount(exposure(b, late).get("exposure"), 0);
        amount(exposure(b, late).get("oldDebts").get("amount"), OLD);
        assertThat(worklist(b, late)).isNull();
        List<JsonNode> sent = reminders(b, c);
        assertThat(sent).hasSize(1);
        amount(sent.getFirst().get("overdueAmount"), OLD);
    }

    /** Finishing and opening again come with a later step; until then the state is written here. */
    private void round(Books b, String status, int round) {
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(jdbc.sql("UPDATE \"OpeningBalanceMigration\" SET status = ?, round = ? WHERE \"organizationId\""
                    + " = ?").params(status, round, b.org()).update()).isEqualTo(1);
        });
    }
}
