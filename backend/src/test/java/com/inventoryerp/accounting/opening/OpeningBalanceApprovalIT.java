package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** ADR-S108: who enters, approves, returns and reverses old balances, and what happens when two do it at once. */
class OpeningBalanceApprovalIT extends OpeningMigrationFixtures {

    static final String READ = "opening_balance:read";
    static final String CREATE = "opening_balance:create";
    static final String APPROVE = "opening_balance:approve";
    static final String CLOSE = "opening_balance:close";
    static final String REVERSE = "journal_entry:reverse";

    // ------------------------------------------------------------------ permissions

    /** A route, and the sets of permissions that open it (one of the sets is enough). */
    private record Route(String method, String path, Object body, List<List<String>> opens) {}

    @Test
    @DisplayName("each permission alone against every route: only the stated ones open it, 403 for all others")
    void permissions() {
        Books b = migrating();
        String customer = customer(b, "Matrix Ltd");
        String supplier = supplier(b, "Matrix Supplies Ltd");
        JsonNode waiting = enter(b, debt(customer, 100));
        List<List<String>> anyOf = List.of(List.of(READ), List.of(CREATE), List.of(APPROVE), List.of(CLOSE));
        Map<String, Object> line = lines(debt("nobody", 5));
        Map<String, Object> reason = Map.of("reason", "Test");
        String nowhere = ENTRIES + "/" + UUID.randomUUID();
        List<Route> routes = List.of(
                new Route("GET", "/opening-balances/migration", null, anyOf),
                new Route("PUT", "/opening-balances/migration", Map.of("cutOffDate", cutOffDay().toString()),
                        List.of(List.of(CLOSE))),
                new Route("POST", "/opening-balances/preview", line, List.of(List.of(CREATE), List.of(APPROVE))),
                new Route("GET", "/opening-balances/summary", null, anyOf),
                new Route("GET", "/opening-balances/customers/" + customer, null, List.of(List.of("invoice:read"))),
                new Route("GET", "/opening-balances/suppliers/" + supplier, null, List.of(List.of("expense:read"))),
                new Route("GET", "/opening-balances/accounts", null,
                        List.of(List.of("account:read"), List.of(READ), List.of(APPROVE), List.of(CLOSE))),
                new Route("GET", ENTRIES, null, anyOf),
                new Route("GET", ENTRIES + "/" + id(waiting), null, anyOf),
                new Route("POST", ENTRIES, line, List.of(List.of(CREATE))),
                new Route("PUT", nowhere, line, List.of(List.of(CREATE))),
                new Route("POST", nowhere + "/cancel", reason, List.of(List.of(CREATE))),
                new Route("POST", nowhere + "/approve", Map.of("version", 1), List.of(List.of(APPROVE))),
                new Route("POST", nowhere + "/return", reason, List.of(List.of(APPROVE))),
                new Route("POST", nowhere + "/reverse", reason, List.of(List.of(APPROVE, REVERSE))),
                new Route("POST", nowhere + "/lines/" + UUID.randomUUID() + "/vat", Map.of("status", "not_declared"),
                        List.of(List.of(APPROVE))));
        List<List<String>> people = List.of(List.of(), List.of(READ), List.of(CREATE), List.of(APPROVE), List.of(CLOSE),
                List.of("opening_balance:post"), List.of(REVERSE), List.of(APPROVE, REVERSE), List.of(CREATE, REVERSE),
                List.of("invoice:read"), List.of("expense:read"), List.of("account:read"),
                List.of("invoice:post", "invoice:cancel", "invoice:create", "partner:update"));
        List<String> wrong = new ArrayList<>();
        for (List<String> held : people) {
            Books p = person(b, held.toArray(String[]::new));
            for (Route r : routes) {
                boolean opens = r.opens().stream().anyMatch(held::containsAll);
                Res res = "GET".equals(r.method()) ? as(p, r.method(), r.path(), null)
                        : moneyAs(p, r.method(), r.path(), r.body());
                if (opens == (res.status() == 403)) {
                    wrong.add(held + " " + r.method() + " " + r.path() + " → " + res.status());
                }
            }
        }
        assertThat(wrong).isEmpty();
        assertThat(entry(b, id(waiting)).get("status").asString()).isEqualTo("waiting_approval");
    }

    @Test
    @DisplayName("the roles a company starts with: bookkeeper enters, finance manager approves without invoice rights")
    void rolesOfANewCompany() {
        Books b = migrating();
        String c = customer(b, "Roles Ltd");
        Books bookkeeper = withRole(b, "Bookkeeper");
        Books manager = withRole(b, "Finance Manager");
        Books accountant = withRole(b, "Accountant");
        JsonNode waiting = enter(bookkeeper, debt(c, 300_000, "OLD-1"), advance(c, 20_000, "unknown"));
        assertThat(tryApprove(bookkeeper, waiting).status()).isEqualTo(403);

        JsonNode posted = approve(manager, waiting);
        assertThat(posted.get("status").asString()).isEqualTo("posted");
        assertThat(posted.get("createdById").asString()).isEqualTo(bookkeeper.ownerId());
        assertThat(posted.get("approvedById").asString()).isEqualTo(manager.ownerId());
        Map<String, Object> document = jdbc.sql("SELECT * FROM \"Document\" WHERE id = ?").param(line(posted, 1).get(
                "document").get("id").asString()).query().singleRow();
        assertThat(document.get("postedBy")).isEqualTo(manager.ownerId());
        String id = line(posted, 1).get("document").get("id").asString();
        assertThat(moneyAs(manager, "POST", "/invoices/" + id + "/cancel", Map.of("reason", "x")).status())
                .as("the entry is their business, invoices are not").isEqualTo(403);
        assertThat(moneyAs(accountant, "PUT", "/opening-balances/migration", Map.of("cutOffDate", cutOffDay()
                .toString())).status()).isEqualTo(403);
        assertThat(good(tryReverse(accountant, posted)).get("status").asString()).isEqualTo("reversed");
        assertThat(balance(b, "1300")).isEqualTo("0");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("who only enters old balances sees suppliers and the company's own accounts with the right to see them"
            + " elsewhere, and enters them only then; a sales manager looks after customers")
    void onlyWhatTheyMaySee() {
        Books b = migrating();
        String s = supplier(b, "Quiet Supplies Ltd");
        Map<String, Object> bill = with(debt(s, 700, "B-1"), "area", "supplier_debt");
        Map<String, Object> bank = with(with(with(debt("", 9_000), "area", "bank"), "partnerId", null), "accountId",
                account(b.org(), "1200"));
        bank.put("side", "debit");
        JsonNode ofCustomer = enter(b, debt(customer(b, "Buyer Ltd"), 100, "OLD-1"));
        JsonNode ofSupplier = approve(b, enter(b, bill));
        JsonNode ofBank = approve(b, enter(b, bank));
        JsonNode waiting = enter(b, with(bill, "reference", "B-2"));

        record Person(Books who, Set<String> sees, List<String> figures) {}
        List<String> suppliers = List.of("suppliers", "payables", "supplierAdvances");
        List<String> accounts = List.of("accounts", "money", "otherAssets", "otherLiabilities");
        List<String> all = Stream.concat(suppliers.stream(), accounts.stream()).toList();
        Set<String> everything = Set.of(id(ofCustomer), id(ofSupplier), id(ofBank), id(waiting));
        for (Person p : List.of(
                new Person(withRole(b, "Sales Manager"), Set.of(id(ofCustomer)), List.of()),
                new Person(person(b, CREATE, "expense:read"), Set.of(id(ofCustomer), id(ofSupplier), id(waiting)),
                        suppliers),
                new Person(person(b, CREATE, "account:read"), Set.of(id(ofCustomer), id(ofBank)), accounts),
                new Person(withRole(b, "Bookkeeper"), everything, all),
                new Person(person(b, APPROVE), everything, all), new Person(person(b, CLOSE), everything, all),
                new Person(person(b, READ), everything, all))) {
            JsonNode list = okAs(p.who(), 200, "GET", ENTRIES, null);
            assertThat(list.get("data")).extracting(e -> e.get("id").asString()).as(p.toString())
                    .containsExactlyInAnyOrderElementsOf(p.sees());
            assertThat(list.get("meta").get("total").asInt()).isEqualTo(p.sees().size());
            for (JsonNode e : List.of(ofCustomer, ofSupplier, ofBank, waiting)) {
                Res one = as(p.who(), "GET", ENTRIES + "/" + id(e), null);
                assertThat(one.status()).as(p + " opens " + e.get("number")).isEqualTo(p.sees().contains(id(e)) ? 200
                        : 403);
            }
            JsonNode summary = okAs(p.who(), 200, "GET", "/opening-balances/summary", null);
            assertThat(all.stream().filter(summary::has)).containsExactlyElementsOf(p.figures());
            assertThat(summary.get("customers").asInt()).isZero();
            assertThat(summary.get("waiting").asInt()).isEqualTo(p.sees().contains(id(waiting)) ? 2 : 1);
            assertThat(plain(new BigDecimal(summary.get("waitingAmount").asString()))).isEqualTo(p.sees().contains(
                    id(waiting)) ? "800" : "100");
        }

        Books manager = withRole(b, "Sales Manager");
        assertThat(refused(403, tryEnter(manager, with(bill, "reference", "B-3")))).isEqualTo("You cannot enter old"
                + " balances of suppliers, because you may not see supplier bills");
        assertThat(refused(403, tryEnter(manager, bank))).contains("the company's own accounts");
        assertThat(refused(403, moneyAs(manager, "POST", "/opening-balances/preview", lines(bank)))).contains(
                "the company's own accounts");
        assertThat(refused(403, moneyAs(manager, "PUT", ENTRIES + "/" + id(ofCustomer), Map.of("version", 1, "lines",
                List.of(bill))))).contains("old balances of suppliers");
        assertThat(refused(403, moneyAs(manager, "POST", ENTRIES + "/" + id(waiting) + "/cancel", Map.of("reason",
                "Not mine")))).isEqualTo("You cannot open " + waiting.get("number").asString() + ". It holds old"
                        + " balances of suppliers, because you may not see supplier bills");
        assertThat(entry(b, id(waiting)).get("status").asString()).isEqualTo("waiting_approval");
        assertThat(tryEnter(manager, debt(customer(b, "Second Ltd"), 100, "OLD-2")).status()).isEqualTo(201);

        // an advance that stands in one entry with the cash is in no list of theirs either
        approve(b, enter(b, advance(customer(b, "Third Ltd"), 50, "unknown"), with(with(bank, "area", "cash"),
                "accountId", account(b.org(), "1100"))));
        assertThat(okAs(b, 200, "GET", "/opening-balances/summary", null).get("vatToDecide").asInt()).isEqualTo(1);
        assertThat(okAs(manager, 200, "GET", "/opening-balances/summary", null).get("vatToDecide").asInt()).isZero();
    }

    @Test
    @DisplayName("whoever a workflow asks to decide on an entry can read that one, whatever it holds, and changes"
            + " nothing in it")
    void whoeverDecidesCanRead() {
        Books b = migrating();
        Books asked = withRole(b, "Sales Manager");
        Books colleague = withRole(b, "Sales Manager");
        okAs(b, 201, "POST", "/approval-workflows", Map.of("name", "Old balances", "entityType", "opening_balance",
                "steps", List.of(Map.of("stepOrder", 1, "name", "Head of sales", "approverScope", "user",
                        "approverPermissions", List.of(), "approverUserIds", List.of(asked.ownerId()), "requiredCount",
                        1))));
        Map<String, Object> bank = with(with(with(debt("", 9_000), "area", "bank"), "partnerId", null), "accountId",
                account(b.org(), "1200"));
        bank.put("side", "debit");
        JsonNode waiting = enter(b, bank);
        String path = ENTRIES + "/" + id(waiting);

        assertThat(amount(line(okAs(asked, 200, "GET", path, null), 1))).isEqualTo("9000");
        assertThat(okAs(asked, 200, "GET", ENTRIES, null).get("data")).as("their list stays as it is").isEmpty();
        assertThat(refused(403, moneyAs(asked, "POST", path + "/cancel", Map.of("reason", "Not mine")))).contains(
                "the company's own accounts");
        assertThat(as(colleague, "GET", path, null).status()).as("nobody asks them").isEqualTo(403);

        good(decide(asked, waiting, "approved", "Agreed"));
        drainOutboxFully();
        assertThat(okAs(asked, 200, "GET", path, null).get("status").asString()).as("they still see what they approved")
                .isEqualTo("posted");
        assertThat(as(colleague, "GET", path, null).status()).isEqualTo(403);
        assertThat(balance(b, "1200")).isEqualTo("9000");
    }

    private static String amount(JsonNode line) {
        return plain(new BigDecimal(line.get("amount").asString()));
    }

    // ------------------------------------------------------------------ one person or two

    @Test
    @DisplayName("the two-person rule is off at first; switched on, nobody who entered or corrected an entry approves"
            + " it")
    void twoPersonRule() {
        Books b = migrating();
        String c = customer(b, "Two Persons Ltd");
        postOld(b, debt(c, 100, "OLD-1"));

        okAs(b, 200, "PUT", "/approval-controls/sod-rules/opening_balance", Map.of("isActive", true));
        Books second = person(b, CREATE, APPROVE);
        Books third = person(b, APPROVE);
        JsonNode waiting = enter(b, debt(c, 200, "OLD-2"));
        assertThat(refused(403, tryApprove(b, waiting))).contains("Separation of duties").contains("Opening balance");
        Map<String, Object> body = lines(debt(c, 250, "OLD-2"));
        body.put("version", 1);
        JsonNode corrected = good(moneyAs(second, "PUT", ENTRIES + "/" + id(waiting), body));
        assertThat(corrected.get("makerIds")).hasSize(2);
        assertThat(tryApprove(second, corrected).status()).as("corrected it").isEqualTo(403);
        assertThat(tryApprove(b, corrected).status()).as("entered it").isEqualTo(403);
        assertThat(balance(b, "1300")).isEqualTo("100");
        assertThat(approve(third, corrected).get("status").asString()).isEqualTo("posted");
        assertThat(balance(b, "1300")).isEqualTo("350");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an entry is sent back with a reason, corrected and approved, or cancelled")
    void sentBack() {
        Books b = migrating();
        String c = customer(b, "Sent Back Ltd");
        Books clerk = person(b, CREATE);
        JsonNode waiting = enter(clerk, debt(c, 700, "OLD-1"));
        String path = ENTRIES + "/" + id(waiting);
        assertThat(moneyAs(b, "POST", path + "/return", Map.of("reason", " ")).status()).isEqualTo(400);
        JsonNode returned = good(moneyAs(b, "POST", path + "/return", Map.of("reason", "The amount is 800")));
        assertThat(returned.get("status").asString()).isEqualTo("returned");
        assertThat(returned.get("returnReason").asString()).isEqualTo("The amount is 800");
        assertThat(refused(409, tryApprove(b, returned))).contains("returned for correction");
        assertThat(refused(400, tryEnter(clerk, debt(c, 800, "OLD-1")))).as("its number is still taken")
                .contains("was entered already");
        Map<String, Object> body = lines(debt(c, 800, "OLD-1"));
        body.put("version", 1);
        approve(b, good(moneyAs(clerk, "PUT", path, body)));
        assertThat(balance(b, "1300")).isEqualTo("800");

        JsonNode dropped = enter(clerk, debt(c, 1, "OLD-2"));
        good(moneyAs(b, "POST", ENTRIES + "/" + id(dropped) + "/return", Map.of("reason", "Paid long ago")));
        JsonNode cancelled = good(moneyAs(clerk, "POST", ENTRIES + "/" + id(dropped) + "/cancel", Map.of("reason",
                "Right")));
        assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");
        assertThat(line(cancelled, 1).get("status").asString()).isEqualTo("cancelled");
        assertThat(tryEnter(clerk, debt(c, 1, "OLD-2")).status()).isEqualTo(201);
    }

    // ------------------------------------------------------------------ approval workflow

    /** From now on an opening balance needs an approval with one step per permission. */
    private void entriesNeedApproval(Books b, String... permissions) {
        workflow(b, "opening_balance", permissions);
    }

    private void workflow(Books b, String type, String... permissions) {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (String p : permissions) {
            steps.add(Map.of("stepOrder", steps.size() + 1, "name", "Step " + (steps.size() + 1), "approverPermissions",
                    List.of(p), "requiredCount", 1));
        }
        okAs(b, 201, "POST", "/approval-workflows", Map.of("name", "Old balances", "entityType", type, "steps", steps));
    }

    private Res decide(Books by, JsonNode entry, String status, String comment) {
        return as(by, "POST", "/approvals/" + entry.get("approvalRequestId").asString() + "/decide", Map.of("status",
                status, "comment", comment));
    }

    @Test
    @DisplayName("with an approval workflow both steps are needed, on the page or in the inbox, and the approver posts"
            + " it")
    void approvalWorkflow() {
        Books b = migrating();
        String c = customer(b, "Workflow Ltd");
        entriesNeedApproval(b, APPROVE, CLOSE);
        Books clerk = person(b, CREATE);
        Books first = person(b, APPROVE);
        Books second = person(b, APPROVE, CLOSE);
        JsonNode waiting = enter(clerk, debt(c, 1_000, "OLD-1"));
        assertThat(waiting.get("approvalStatus").asString()).isEqualTo("pending");

        JsonNode half = approve(first, waiting);
        assertThat(half.get("status").asString()).as("the second step is missing").isEqualTo("waiting_approval");
        assertThat(journalEntries(b)).isZero();
        assertThat(tryApprove(first, waiting).status()).as("not twice").isBetween(400, 403);
        assertThat(approve(second, waiting).get("status").asString()).isEqualTo("posted");
        assertThat(balance(b, "1300")).isEqualTo("1000");

        JsonNode inbox = enter(clerk, debt(c, 500, "OLD-2"));
        good(decide(first, inbox, "approved", "Seen"));
        good(decide(second, inbox, "approved", "Agreed"));
        drainOutboxFully();
        JsonNode posted = entry(b, id(inbox));
        assertThat(posted.get("status").asString()).isEqualTo("posted");
        assertThat(posted.get("approvedById").asString()).isEqualTo(second.ownerId());
        assertThat(balance(b, "1300")).isEqualTo("1500");
        drainOutboxFully();
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("refused in the inbox: it goes back with the comment; a corrected entry needs a new decision")
    void refusedInTheInbox() {
        Books b = migrating();
        String c = customer(b, "Refused Ltd");
        entriesNeedApproval(b, APPROVE);
        Books clerk = person(b, CREATE);
        Books approver = person(b, APPROVE);
        JsonNode waiting = enter(clerk, debt(c, 1_000, "OLD-1"));
        good(decide(approver, waiting, "rejected", "Not on our list"));
        drainOutboxFully();
        JsonNode returned = entry(b, id(waiting));
        assertThat(returned.get("status").asString()).isEqualTo("returned");
        assertThat(returned.get("returnReason").asString()).isEqualTo("Not on our list");

        Map<String, Object> body = lines(debt(c, 900, "OLD-1"));
        body.put("version", 1);
        JsonNode corrected = good(moneyAs(clerk, "PUT", ENTRIES + "/" + id(waiting), body));
        assertThat(corrected.get("approvalRequestId")).isNotEqualTo(waiting.get("approvalRequestId"));
        // Approved, then corrected before anybody posted it: that approval was about other figures.
        body.put("version", 2);
        body.put("lines", List.of(debt(c, 950, "OLD-1")));
        JsonNode again = good(moneyAs(clerk, "PUT", ENTRIES + "/" + id(waiting), body));
        assertThat(decide(approver, corrected, "approved", "Fine").status()).as("the request was withdrawn")
                .isEqualTo(400);
        good(decide(approver, again, "approved", "Fine"));
        drainOutboxFully();
        assertThat(balance(b, "1300")).isEqualTo("950");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("before the cut-off date an entry can be entered and approved in the inbox; it is posted from that day"
            + " on")
    void beforeTheCutOffDate() {
        Books b = company(KAMPALA);
        LocalDate today = LocalDate.now(ZoneId.of(KAMPALA));
        cutOff(b, today.plusDays(1));
        String c = customer(b, "Early Ltd");
        entriesNeedApproval(b, APPROVE);
        Books clerk = person(b, CREATE);
        Books approver = person(b, APPROVE);
        JsonNode waiting = enter(clerk, debt(c, 1_000, "OLD-1"));
        assertThat(refused(400, tryApprove(approver, waiting))).contains("can be posted from").contains(
                today.plusDays(1).toString());
        assertThat(entry(b, id(waiting)).get("approvalStatus").asString()).as("nothing was decided")
                .isEqualTo("pending");

        good(decide(approver, waiting, "approved", "Good"));
        drainOutboxFully();
        JsonNode approved = entry(b, id(waiting));
        assertThat(approved.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(approved.get("approvalStatus").asString()).isEqualTo("approved");
        assertThat(journalEntries(b)).isZero();

        theDayArrives(b, today);
        assertThat(approve(approver, approved).get("status").asString()).isEqualTo("posted");
        assertThat(balance(b, "1300")).isEqualTo("1000");
        assertThat(jdbc.sql("SELECT \"consumedAt\" IS NOT NULL FROM \"ApprovalRequest\" WHERE id = ?").param(
                waiting.get("approvalRequestId").asString()).query(Boolean.class).single()).as("used once").isTrue();
    }

    @Test
    @DisplayName("what stands in the way of the posting is found before the decision: nobody is told it was approved")
    void refusedBeforeTheDecision() {
        Books b = company(KAMPALA);
        LocalDate day = cutOffDay();
        String month = monthlyPeriods(b, day.minusMonths(1), day).getLast();
        cutOff(b, day);
        entriesNeedApproval(b, APPROVE);
        Books approver = person(b, APPROVE);
        JsonNode waiting = enter(b, debt(customer(b, "Not Yet Ltd"), 1_000, "OLD-1"));

        // An entry of the old time came in since the date was set.
        Instant evening = start(day, KAMPALA).minusSeconds(60);
        String late = ordinary(b, evening);
        assertThat(refused(409, tryApprove(approver, waiting))).contains("1 entry is dated before " + day);
        assertUndecided(b, waiting);
        takeOut(b, late, evening);
        // The cut-off date is closed, and so is today.
        periodStatus(b, month, "locked");
        assertThat(refused(400, tryApprove(approver, waiting))).contains("is locked");
        assertUndecided(b, waiting);
        assertThat(good(as(b, "POST", "/opening-balances/preview", lines(debt(customer(b, "Look Ltd"), 5)))).get(
                "canPostNow").asBoolean()).isFalse();

        periodStatus(b, month, "open");
        assertThat(approve(approver, waiting).get("status").asString()).isEqualTo("posted");
        drainOutboxFully();
        assertThat(decisionsAnnounced(b)).isEqualTo(1);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an account that was closed since the entry was saved is found before the decision too")
    void accountClosedMeanwhile() {
        Books b = migrating();
        entriesNeedApproval(b, APPROVE);
        Books approver = person(b, APPROVE);
        JsonNode waiting = enter(b, debt(customer(b, "Closed Account Ltd"), 1_000, "OLD-1"));
        active(b, "1300", false);
        assertThat(refused(400, tryApprove(approver, waiting))).contains("Account 1300 is inactive");
        assertUndecided(b, waiting);
        active(b, "1300", true);
        assertThat(approve(approver, waiting).get("status").asString()).isEqualTo("posted");
        ledgerIsSound(b);
    }

    private void active(Books b, String account, boolean active) {
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(jdbc.sql("UPDATE \"Account\" SET \"isActive\" = ? WHERE id = ?").params(active, account(b.org(),
                    account)).update()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("whatever stops the posting: a decision is announced together with what it posted, or not at all")
    void announcedWithThePosting() {
        Books b = migrating();
        entriesNeedApproval(b, APPROVE);
        Books approver = person(b, APPROVE);
        String c = customer(b, "Number Taken Ltd");
        JsonNode waiting = enter(b, debt(c, 1_000, "OLD-1"));
        // Another document has the number already. No check looks for that; the database refuses the second one.
        String other = id(good(moneyAs(b, "POST", "/invoices", Map.of("partnerId", c, "issueDate", today(b), "lines",
                List.of(Map.of("description", "New sale", "quantity", 1, "unitPrice", 5))))));
        documentNumber(b, other, waiting.get("number").asString() + "-1");
        assertThat(tryApprove(approver, waiting).status()).isEqualTo(409);
        assertUndecided(b, waiting);
        assertThat(balance(b, "1300")).isEqualTo("0");

        documentNumber(b, other, "DRAFT-" + UUID.randomUUID());
        assertThat(approve(approver, waiting).get("status").asString()).isEqualTo("posted");
        drainOutboxFully();
        assertThat(decisionsAnnounced(b)).isEqualTo(1);
        ledgerIsSound(b);
    }

    private void documentNumber(Books b, String document, String number) {
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(jdbc.sql("UPDATE \"Document\" SET \"documentNumber\" = ? WHERE id = ?").params(number, document)
                    .update()).isEqualTo(1);
        });
    }

    private void assertUndecided(Books b, JsonNode waiting) {
        drainOutboxFully();
        assertThat(entry(b, id(waiting)).get("approvalStatus").asString()).isEqualTo("pending");
        assertThat(decisionsAnnounced(b)).as("nobody hears of a decision that was not taken").isZero();
    }

    private long decisionsAnnounced(Books b) {
        return jdbc.sql("SELECT count(*) FROM \"EventOutbox\" WHERE \"organizationId\" = ? AND \"eventName\" ="
                + " 'approval.decided'").param(b.org()).query(Long.class).single();
    }

    private void periodStatus(Books b, String period, String status) {
        inTenant(b.org(), b.ownerId(), () -> {
            assertThat(jdbc.sql("UPDATE \"FiscalPeriod\" SET status = ?::\"FiscalPeriodStatus\" WHERE id = ?")
                    .params(status, period).update()).isEqualTo(1);
        });
    }

    /** The day after: what was entered for tomorrow is now for today. */
    private void theDayArrives(Books b, LocalDate today) {
        inTenant(b.org(), b.ownerId(), () -> {
            for (String table : List.of("OpeningBalanceMigration", "OpeningBalanceBatch")) {
                jdbc.sql("UPDATE \"" + table + "\" SET \"cutOffDate\" = ? WHERE \"organizationId\" = ?").params(today,
                        b.org()).update();
            }
        });
    }

    @Test
    @DisplayName("a workflow that is set up after an entry was saved is not passed by")
    void workflowSetUpLater() {
        Books b = migrating();
        String c = customer(b, "Later Ltd");
        Books clerk = person(b, CREATE);
        Books approver = person(b, APPROVE);
        JsonNode waiting = enter(clerk, debt(c, 1_000, "OLD-1"));
        entriesNeedApproval(b, CLOSE);
        assertThat(refused(409, tryApprove(approver, waiting))).contains("Save it again");
        Map<String, Object> body = lines(debt(c, 1_000, "OLD-1"));
        body.put("version", 1);
        JsonNode saved = good(moneyAs(clerk, "PUT", ENTRIES + "/" + id(waiting), body));
        assertThat(tryApprove(approver, saved).status()).as("not the approver of the workflow").isBetween(400, 403);
        assertThat(journalEntries(b)).isZero();
    }

    @Test
    @DisplayName("where reversals are approved, an approval covers the lines it was given for: not the next ones")
    void eachReversalIsApproved() {
        Books b = migrating();
        String c = customer(b, "Line By Line Ltd");
        JsonNode posted = postOld(b, debt(c, 500, "OLD-1"), debt(c, 400, "OLD-2"), debt(c, 500, "OLD-3"),
                debt(c, 100, "OLD-4"));
        workflow(b, "invoice_cancel", APPROVE);
        Books manager = person(b, APPROVE);
        String[] line = {null, id(line(posted, 1)), id(line(posted, 2)), id(line(posted, 3)), id(line(posted, 4))};

        String asked = refused(403, tryReverse(b, posted, line[1]));
        assertThat(refused(403, tryReverse(b, posted, line[1]))).as("asked again, not asked twice").isEqualTo(asked);
        allow(manager, asked);
        good(tryReverse(b, posted, line[1]));

        // Smaller than what was approved, but nobody approved these.
        String next = refused(403, tryReverse(b, posted, line[2]));
        assertThat(asked).contains(posted.get("number").asString() + ", line 1 requires approval");
        assertThat(next).contains(posted.get("number").asString() + ", line 2 requires approval");
        String two = refused(403, tryReverse(b, posted, line[4], line[2]));
        assertThat(two).contains(", lines 2, 4 requires approval");
        String last = refused(403, tryReverse(b, posted, line[3]));
        assertThat(last).contains(", line 3 requires approval");
        allow(manager, last);
        allow(manager, two);
        good(tryReverse(b, posted, line[2], line[4]));
        assertThat(balance(b, "1300")).isEqualTo("500");
        // Line 3 is all that is left by now: what was approved for it still counts.
        assertThat(good(tryReverse(b, posted, line[3])).get("status").asString()).isEqualTo("reversed");
        assertThat(balance(b, "1300")).isEqualTo("0");

        // Without naming lines the approval is for the whole entry.
        JsonNode whole = postOld(b, debt(c, 300, "OLD-6"), debt(c, 200, "OLD-7"));
        String all = refused(403, tryReverse(b, whole));
        assertThat(all).contains(whole.get("number").asString() + " requires approval");
        allow(manager, all);
        assertThat(good(tryReverse(b, whole)).get("status").asString()).isEqualTo("reversed");
        // Nothing left to reverse, or nothing posted yet: refused at once, without a request nobody can use.
        long requests = approvalRequests(b);
        assertThat(refused(409, tryReverse(b, posted))).contains("is reversed");
        assertThat(refused(409, tryReverse(b, enter(b, debt(c, 700, "OLD-5"))))).contains("waiting for approval");
        assertThat(approvalRequests(b)).isEqualTo(requests);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("each kind of balance is reversed with the approval a new document of its kind would need")
    void reversalApprovedByKind() {
        Books b = migrating();
        String s = supplier(b, "Kinds Ltd");
        String cash = account(b.org(), "1100");
        JsonNode posted = postOld(b, with(debt(s, 300, "B-1"), "area", "supplier_debt"), with(debt(s, 200), "area",
                "supplier_advance"), with(with(with(debt(null, 100), "area", "cash"), "accountId", cash), "side",
                        "debit"));
        workflow(b, "vendor_bill_cancel", APPROVE);
        workflow(b, "payment_void", APPROVE);
        Books manager = person(b, APPROVE);

        good(tryReverse(b, posted, id(line(posted, 3))));
        assertThat(balance(b, "1100")).as("a journal line needs no document's approval").isEqualTo("0");
        String bill = refused(403, tryReverse(b, posted));
        assertThat(bill).contains(posted.get("number").asString() + " requires approval");
        allow(manager, bill);
        String advance = refused(403, tryReverse(b, posted));
        assertThat(advance).as("the advance is a request of its own").contains("requires approval").isNotEqualTo(bill);
        assertThat(balance(b, "2100")).as("nothing is reversed in part").isEqualTo("-100");
        allow(manager, advance);
        assertThat(good(tryReverse(b, posted)).get("status").asString()).isEqualTo("reversed");
        assertThat(balance(b, "2100")).isEqualTo("0");
        assertThat(balance(b, "3900")).isEqualTo("0");
        ledgerIsSound(b);
    }

    private long approvalRequests(Books b) {
        return jdbc.sql("SELECT count(*) FROM \"ApprovalRequest\" WHERE \"organizationId\" = ?").param(b.org())
                .query(Long.class).single();
    }

    /** Approve the request a refusal names. */
    private void allow(Books by, String refusal) {
        Matcher request = Pattern.compile("Request ID: ([0-9a-f-]{36})").matcher(refusal);
        assertThat(request.find()).as(refusal).isTrue();
        good(as(by, "POST", "/approvals/" + request.group(1) + "/decide", Map.of("status", "approved", "comment",
                "Fine")));
    }

    // ------------------------------------------------------------------ at the same time

    @Test
    @DisplayName("two people approve one entry at once: it is posted once")
    void twoApprovals() {
        Books b = migrating();
        String c = customer(b, "At Once Ltd");
        Books other = person(b, APPROVE);
        JsonNode waiting = enter(b, debt(c, 1_000, "OLD-1"), debt(c, 2_000, "OLD-2"));
        List<Res> both = atOnce(2, i -> tryApprove(i == 0 ? b : other, waiting));
        assertThat(both.stream().map(Res::status)).containsExactlyInAnyOrder(200, 409);
        assertThat(journalEntries(b)).isEqualTo(2);
        assertThat(balance(b, "1300")).isEqualTo("3000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("two people enter the same old invoices at once: one entry is saved")
    void twoIdenticalEntries() {
        Books b = migrating();
        String c = customer(b, "Same Moment Ltd");
        Books other = person(b, CREATE);
        List<Res> both = atOnce(2, i -> i == 0 ? tryEnter(b, debt(c, 5, "X-1"), debt(c, 6, "X-2"))
                : tryEnter(other, debt(c, 6, "x-2"), debt(c, 5, "x-1")));
        assertThat(both.stream().filter(r -> r.status() == 201)).as(both.toString()).hasSize(1);
        Res refused = both.stream().filter(r -> r.status() != 201).findFirst().orElseThrow();
        assertThat(refused.status()).as(refused.raw().body()).isIn(400, 409);
        assertThat(refused.raw().body()).contains("entered");
        assertThat(okAs(b, 200, "GET", ENTRIES, null).get("meta").get("total").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("the first two entries of a company are approved at once: both are posted, the books are locked once")
    void firstEntriesAtOnce() {
        Books b = migrating();
        JsonNode one = enter(b, debt(customer(b, "First Ltd"), 1_000, "A"));
        JsonNode two = enter(b, debt(customer(b, "Second Ltd"), 2_000, "B"));
        List<Res> both = atOnce(2, i -> tryApprove(b, i == 0 ? one : two));
        both.forEach(r -> assertThat(r.status()).as(r.raw().body()).isEqualTo(200));
        assertThat(balance(b, "1300")).isEqualTo("3000");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity = 'Organization'"
                + " AND \"newValues\"::text LIKE '%booksLockDate%'").param(b.org()).query(Long.class).single())
                .isEqualTo(1);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("the cut-off date is changed while an entry is approved: whichever comes first, the two dates agree")
    void cutOffDateChangedMeanwhile() {
        for (int round = 0; round < 3; round++) {
            Books b = migrating();
            JsonNode waiting = enter(b, debt(customer(b, "Moving Ltd"), 1_000, "A"));
            LocalDate other = cutOffDay().minusDays(1);
            List<Res> both = atOnce(2, i -> i == 0 ? tryApprove(b, waiting) : moneyAs(b, "PUT",
                    "/opening-balances/migration", Map.of("cutOffDate", other.toString())));
            assertThat(both.stream().map(Res::status)).as(both.get(0).raw().body() + both.get(1).raw().body())
                    .containsExactlyInAnyOrder(200, 409);
            boolean posted = both.get(0).status() == 200;
            assertThat(journalEntries(b)).isEqualTo(posted ? 1 : 0);
            assertThat(okAs(b, 200, "GET", "/opening-balances/migration", null).get("cutOffDate").asString())
                    .isEqualTo((posted ? cutOffDay() : other).toString());
            ledgerIsSound(b);
        }
    }

    @Test
    @DisplayName("an old invoice is reversed and paid at the same moment: one of the two is refused")
    void reversedAndPaidAtOnce() {
        for (int round = 0; round < 3; round++) {
            Books b = migrating();
            String c = customer(b, "Race Ltd");
            JsonNode posted = postOld(b, debt(c, 1_000, "OLD-1"));
            String document = line(posted, 1).get("document").get("id").asString();
            List<Res> both = atOnce(2, i -> i == 0 ? tryReverse(b, posted) : moneyAs(b, "POST", "/payments", Map.of(
                    "partnerId", c, "paymentDate", today(b), "amount", 1_000, "paymentMethod", "cash", "allocations",
                    List.of(Map.of("documentId", document, "amount", 1_000)))));
            assertThat(both.stream().filter(r -> r.status() < 300)).as(both.get(0).raw().body() + both.get(1).raw()
                    .body()).hasSize(1);
            assertThat(balance(b, "1300")).isEqualTo("0");
            assertThat(balance(b, "3900")).isEqualTo(both.get(0).status() < 300 ? "0" : "-1000");
            ledgerIsSound(b);
        }
    }

    @Test
    @DisplayName("an entry is reversed while its invoice is cancelled on its own: the second waits and is refused")
    void reversedAndCancelledAtOnce() {
        for (boolean entryFirst : List.of(false, true)) {
            Books b = migrating();
            JsonNode posted = postOld(b, debt(customer(b, "Both Ways Ltd"), 1_000, "OLD-1"));
            String document = id(line(posted, 1).get("document"));
            Supplier<Res> entry = () -> tryReverse(b, posted);
            Supplier<Res> alone = () -> moneyAs(b, "POST", "/invoices/" + document + "/cancel", Map.of("reason", "x"));
            Crossed<Res> both = crossing("\"JournalEntry\" WHERE id = '" + journalId(line(posted, 1)) + "'",
                    entryFirst ? entry : alone, entryFirst ? alone : entry);
            assertThat(both.first().status()).as(both.first().raw().body()).isBetween(200, 201);
            assertThat(refused(409, both.second())).as("told what happened, not that two requests collided")
                    .contains("reversed");
            assertThat(entry(b, id(posted)).get("status").asString()).isEqualTo("reversed");
            assertThat(balance(b, "1300")).isEqualTo("0");
            assertThat(balance(b, "3900")).isEqualTo("0");
            ledgerIsSound(b);
        }
    }

    @Test
    @DisplayName("an old bill or supplier advance is voided on its own page while its entry is reversed: once only")
    void reversedAndVoidedAtOnce() {
        for (String kind : List.of("supplier_debt", "supplier_advance")) {
            for (boolean entryFirst : List.of(false, true)) {
                Books b = migrating();
                JsonNode posted = postOld(b, with(debt(supplier(b, "Two Ways Ltd"), 1_000, "OLD-1"), "area", kind));
                JsonNode line = line(posted, 1);
                String page = "supplier_debt".equals(kind) ? "/vendor-bills/" + id(line.get("document")) + "/cancel"
                        : "/payments/" + id(line.get("payment")) + "/void";
                Supplier<Res> entry = () -> tryReverse(b, posted);
                Supplier<Res> alone = () -> moneyAs(b, "POST", page, Map.of("reason", "x"));
                Crossed<Res> both = crossing("\"JournalEntry\" WHERE id = '" + journalId(line) + "'",
                        entryFirst ? entry : alone, entryFirst ? alone : entry);
                String which = kind + (entryFirst ? ", entry first: " : ", page first: ");
                assertThat(both.first().status()).as(which + both.first().raw().body()).isBetween(200, 201);
                assertThat(both.second().status()).as(which + both.second().raw().body()).isBetween(400, 409);
                assertThat(entry(b, id(posted)).get("status").asString()).as(which).isEqualTo("reversed");
                assertThat(balance(b, "2100")).as(which).isEqualTo("0");
                assertThat(balance(b, "3900")).as(which).isEqualTo("0");
                ledgerIsSound(b);
            }
        }
    }

    @Test
    @DisplayName("an old supplier advance is used while its entry is reversed: one of the two is refused")
    void usedAndReversedAtOnce() {
        for (boolean useFirst : List.of(true, false)) {
            Books b = migrating();
            String s = supplier(b, "Same Moment Ltd");
            JsonNode posted = postOld(b, with(debt(s, 1_000), "area", "supplier_advance"), with(debt(s, 600, "B-1"),
                    "area", "supplier_debt"));
            String advance = id(line(posted, 1).get("payment"));
            Supplier<Res> use = () -> moneyAs(b, "POST", "/payments/" + advance + "/allocations", Map.of("allocations",
                    List.of(Map.of("documentId", id(line(posted, 2).get("document")), "amount", 600))));
            Supplier<Res> reverse = () -> tryReverse(b, posted, id(line(posted, 1)));
            Crossed<Res> both = crossing("\"Payment\" WHERE id = '" + advance + "'", useFirst ? use : reverse, useFirst
                    ? reverse : use);
            String which = useFirst ? "used first: " : "reversed first: ";
            assertThat(both.first().status()).as(which + both.first().raw().body()).isBetween(200, 201);
            assertThat(both.second().status()).as(which + both.second().raw().body()).isBetween(400, 409);
            assertThat(balance(b, "2100")).as(which).isEqualTo(useFirst ? "400" : "-600");
            assertThat(line(entry(b, id(posted)), 1).get("status").asString()).as(which).isEqualTo(useFirst ? "posted"
                    : "reversed");
            ledgerIsSound(b);
        }
    }

    @Test
    @DisplayName("the same old bill and the same account entered by two people at once: one is taken")
    void enteredAtOnce() {
        Books b = migrating();
        String s = supplier(b, "Twice Ltd");
        String cash = account(b.org(), "1100");
        for (Map<String, Object> line : List.of(with(debt(s, 1_000, "B-1"), "area", "supplier_debt"), with(debt(s,
                500), "area", "supplier_advance"), with(with(with(debt(null, 100), "area", "cash"), "accountId", cash),
                        "side", "debit"))) {
            List<Res> both = atOnce(2, i -> tryEnter(b, line));
            assertThat(both.stream().filter(r -> r.status() < 300)).as(line.get("area") + ": " + both.get(0).raw()
                    .body() + both.get(1).raw().body()).hasSize(1);
        }
        assertThat(rows(b).get("OpeningBalanceLine")).isEqualTo(3);
    }

    @Test
    @DisplayName("the books are opened again while the first balance is being approved: they stay locked")
    void booksOpenedMeanwhile() {
        Books b = migrating();
        String c = customer(b, "Held Up Ltd");
        good(tryLockBooks(b, cutOffDay().minusDays(1)));
        JsonNode waiting = enter(b, debt(c, 1_000, "OLD-1"));
        Crossed<Res> both = crossing("\"Partner\" WHERE id = '" + c + "'", () -> tryApprove(b, waiting),
                () -> tryLockBooks(b, null));
        assertThat(both.first().status()).as(both.first().raw().body()).isEqualTo(200);
        assertThat(refused(409, both.second())).contains("stay locked through " + cutOffDay().minusDays(1));
        assertThat(booksLockedThrough(b)).isEqualTo(cutOffDay().minusDays(1).toString());
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ an ordinary entry at the same moment

    @Test
    @DisplayName("an ordinary entry of the old time that ends while the first balance is being posted is refused")
    void entryDuringTheFirstBalance() {
        Books b = migrating();
        JsonNode waiting = enter(b, debt(customer(b, "Same Moment Ltd"), 1_000, "OLD-1"));
        // The balance has looked for such entries already. It stops where it writes its lines.
        Crossed<String> both = crossing(accountRow(b, "3900"), () -> approval(b, waiting), () -> tryOrdinary(b,
                lastEvening()));
        assertThat(both.heldUp()).isTrue();
        assertThat(both.first()).isEqualTo("done");
        assertThat(both.second()).contains("Books are locked through " + cutOffDay().minusDays(1));
        assertOneEntry(b);
    }

    @Test
    @DisplayName("an ordinary entry of the old time that was written before the cut-off date was even set, and ends"
            + " after the first balance, is refused")
    void entryFromBeforeTheDate() {
        Books b = company(KAMPALA);
        String c = customer(b, "Long Run Ltd");
        Crossed<String> both = crossing(accountRow(b, "5200"), () -> tryOrdinary(b, lastEvening()), () -> {
            cutOff(b, cutOffDay());
            return approval(b, enter(b, debt(c, 1_000, "OLD-1")));
        });
        assertThat(both.first()).contains("Books are locked through " + cutOffDay().minusDays(1));
        assertThat(both.second()).isEqualTo("done");
        assertOneEntry(b);
    }

    @Test
    @DisplayName("an ordinary entry of the old time that is just ending is waited for, and stops the first balance")
    void entryAtItsEnd() {
        Books b = migrating();
        JsonNode waiting = enter(b, debt(customer(b, "Just Ending Ltd"), 1_000, "OLD-1"));
        String held = accountRow(b, "3900");
        Crossed<String> both = crossing(held, () -> inTenant(b.org(), b.ownerId(), () -> {
            ordinary(b, lastEvening());
            // What the database checks when a transaction ends, a moment before it ends.
            jdbc.sql("SET CONSTRAINTS journal_entry_opening_lock IMMEDIATE").update();
            return jdbc.sql("SELECT 'done' FROM " + held + " FOR KEY SHARE").query(String.class).single();
        }), () -> approval(b, waiting));
        assertThat(both.heldUp()).isTrue();
        assertThat(both.first()).isEqualTo("done");
        assertThat(both.second()).contains("1 entry is dated before " + cutOffDay());
        assertOneEntry(b);
    }

    @Test
    @DisplayName("while the first balance is being posted, the work of the day goes on: a new customer, an invoice with"
            + " VAT, a journal")
    void workOfTheDay() {
        Books b = migrating();
        JsonNode waiting = enter(b, debt(customer(b, "Long List Ltd"), 1_000, "OLD-1"));
        String tax = vat(b);
        Crossed<String> both = crossing(accountRow(b, "3900"), () -> approval(b, waiting), () -> {
            Map<String, Object> sale = Map.of("description", "New sale", "quantity", 1, "unitPrice", 100, "taxId", tax);
            String invoice = id(good(moneyAs(b, "POST", "/invoices", Map.of("partnerId", customer(b, "Today Ltd"),
                    "issueDate", today(b), "lines", List.of(sale)))));
            good(moneyAs(b, "POST", "/invoices/" + invoice + "/post", Map.of()));
            return tryOrdinary(b, Instant.now());
        });
        assertThat(both.heldUp()).isFalse();
        assertThat(both.first()).isEqualTo("done");
        assertThat(both.second()).isEqualTo("done");
        assertThat(balance(b, "1300")).isEqualTo("1118");
        ledgerIsSound(b);
    }

    private static Instant lastEvening() {
        return start(cutOffDay(), KAMPALA).minusSeconds(60);
    }

    private String accountRow(Books b, String code) {
        return "\"Account\" WHERE id = '" + account(b.org(), code) + "'";
    }

    /** "done", or why not. */
    private String approval(Books b, JsonNode waiting) {
        Res r = tryApprove(b, waiting);
        return r.status() == 200 ? "done" : refused(409, r);
    }

    private void assertOneEntry(Books b) {
        assertThat(journalEntries(b)).isEqualTo(1);
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ companies, branches, repeats

    @Test
    @DisplayName("another company sees nothing, changes nothing, and its customers cannot be used")
    void otherCompany() {
        Books b = migrating();
        Books stranger = migrating();
        String c = customer(b, "Mine Ltd");
        JsonNode waiting = enter(b, debt(c, 1_000, "OLD-1"));
        JsonNode posted = postOld(b, debt(c, 1_000, "OLD-2"));
        assertThat(okAs(stranger, 200, "GET", ENTRIES, null).get("data")).isEmpty();
        assertThat(okAs(stranger, 200, "GET", ENTRIES + "?partnerId=" + c, null).get("data")).isEmpty();
        assertThat(as(stranger, "GET", ENTRIES + "/" + id(waiting), null).status()).isEqualTo(404);
        for (String partner : List.of(c, customer(stranger, "Theirs Ltd"))) {
            Map<String, Object> body = lines(debt(partner, 5, "OLD-1"));
            body.put("version", 1);
            assertThat(moneyAs(stranger, "PUT", ENTRIES + "/" + id(waiting), body).status()).isEqualTo(404);
        }
        assertThat(tryApprove(stranger, waiting).status()).isEqualTo(404);
        for (String action : List.of("return", "cancel")) {
            assertThat(moneyAs(stranger, "POST", ENTRIES + "/" + id(waiting) + "/" + action, Map.of("reason", "x"))
                    .status()).as(action).isEqualTo(404);
        }
        assertThat(tryReverse(stranger, posted).status()).isEqualTo(404);
        assertThat(refused(400, tryEnter(stranger, debt(c, 5)))).contains("Customer not found");
        assertThat(journalEntries(stranger)).isZero();
        assertThat(balance(b, "1300")).isEqualTo("1000");
    }

    @Test
    @DisplayName("somebody limited to a branch enters for that branch and sees no other entries")
    void branches() {
        Books b = migrating();
        String c = customer(b, "Branch Ltd");
        String north = okAs(b, 201, "POST", "/branches", Map.of("code", "NORTH", "name", "North")).get("id").asString();
        String south = okAs(b, 201, "POST", "/branches", Map.of("code", "SOUTH", "name", "South")).get("id").asString();
        Books inNorth = person(b, CREATE, APPROVE);
        Books inSouth = person(b, CREATE, APPROVE, REVERSE);
        okAs(b, 200, "PUT", "/user-data-scopes/" + inNorth.ownerId(), Map.of("branchIds", List.of(north)));
        okAs(b, 200, "PUT", "/user-data-scopes/" + inSouth.ownerId(), Map.of("branchIds", List.of(south)));
        JsonNode waiting = enter(inNorth, debt(c, 1_000, "OLD-1"));
        assertThat(waiting.get("branchId").asString()).isEqualTo(north);
        assertThat(okAs(inSouth, 200, "GET", ENTRIES, null).get("data")).isEmpty();
        assertThat(as(inSouth, "GET", ENTRIES + "/" + id(waiting), null).status()).isIn(403, 404);
        assertThat(tryApprove(inSouth, waiting).status()).isIn(403, 404);
        JsonNode posted = approve(inNorth, waiting);
        assertThat(tryReverse(inSouth, posted).status()).isIn(403, 404);
        assertThat(jdbc.sql("SELECT \"branchId\" FROM \"Document\" WHERE id = ?").param(line(posted, 1).get("document")
                .get("id").asString()).query(String.class).single()).isEqualTo(north);
        assertThat(okAs(b, 200, "GET", ENTRIES, null).get("data")).hasSize(1);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("every write needs a key, and the same request sent twice counts once")
    void repeats() {
        Books b = migrating();
        String c = customer(b, "Twice Sent Ltd");
        Map<String, String> key = new LinkedHashMap<>(Map.of("Authorization", "Bearer " + b.token(), "Idempotency-Key",
                UUID.randomUUID().toString()));
        Map<String, Object> body = lines(debt(c, 1_000));
        assertThat(as(b, "POST", ENTRIES, body).status()).as("no key").isEqualTo(400);
        Res first = call("POST", ENTRIES, body, key);
        Res second = call("POST", ENTRIES, body, key);
        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        assertThat(id(second.body())).isEqualTo(id(first.body()));

        String path = ENTRIES + "/" + id(first.body());
        for (String action : List.of("approve", "return", "cancel", "reverse")) {
            assertThat(as(b, "POST", path + "/" + action, "approve".equals(action) ? Map.of("version", 1)
                    : Map.of("reason", "x")).status()).as(action + " without a key").isEqualTo(400);
        }
        assertThat(as(b, "PUT", "/opening-balances/migration", Map.of("cutOffDate", cutOffDay().toString())).status())
                .isEqualTo(400);
        key.put("Idempotency-Key", UUID.randomUUID().toString());
        good(call("POST", path + "/approve", Map.of("version", 1), key));
        assertThat(good(call("POST", path + "/approve", Map.of("version", 1), key)).get("status").asString())
                .isEqualTo("posted");
        assertThat(journalEntries(b)).isEqualTo(1);
        assertThat(balance(b, "1300")).isEqualTo("1000");
    }
}
