package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The end of a period (docs/spec/performance.md section 11): explaining what was missed, figures that are fixed when the
 * evaluation is submitted, closing, opening again, the next period, and people who leave.
 */
class PerfEvaluationIT extends PerfTestSupport {

    String units;
    String revenue;
    String customers;
    String netSales;
    String staffing;
    /** First day of last month. */
    LocalDate month;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        revenue = kpi("Revenue", "sum", "money");
        customers = kpi("New customers", "count", "number");
        netSales = automatic("sales.net_sales").get("id").asString();
        staffing = find(req(boss, 200, "GET", "/performance/reasons", null), "name", "Staffing").get("id").asString();
        month = today.minusMonths(1).withDayOfMonth(1);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    List<Map<String, Object>> clientGoals() {
        return List.of(goal(units, 500), goal(revenue, 50000), goal(customers, 30));
    }

    P somebody(String name) {
        return person(name, sales, lena, staffRole);
    }

    /** Last month of {@code owner}, over and in review, with one typed-in figure per goal (null for none). */
    JsonNode review(P owner, List<?> goals, Object... typed) {
        JsonNode card = active(owner, "month", month, goals);
        for (int i = 0; i < typed.length; i++) {
            if (typed[i] != null) {
                enter(owner, goalId(card, i), month.plusDays(9), typed[i]);
            }
        }
        night();
        JsonNode now = card(lena, card.get("id").asString());
        assertThat(now.get("status").asString()).isEqualTo("review");
        return now;
    }

    static Map<String, Object> because(JsonNode card, int goal, String reasonId, String explanation, String noActionNote) {
        return body("goalId", goalId(card, goal), "reasonId", reasonId, "explanation", explanation, "noActionNote",
                noActionNote);
    }

    JsonNode write(P who, JsonNode card, String summary, Object... goals) {
        String id = card.get("id").asString();
        return req(who, 200, "PUT", CARDS + "/" + id + "/evaluation", body("version", card(who, id).get("version").asInt(),
                "summary", summary, "goals", List.of(goals)));
    }

    String submitRefused(P who, JsonNode card) {
        String id = card.get("id").asString();
        Res r = call("POST", CARDS + "/" + id + "/evaluation/submit", body("version", card(who, id).get("version").asInt()),
                who.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        return r.body().get("message").asString();
    }

    /** One posted sales document; the rows are written by SQL, because this company keeps no accounts. */
    void document(String type, P seller, LocalDate day, int amount) {
        String customer = jdbc.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" = ? AND code = 'EVAL'").param(otherOrg)
                .query(String.class).optional().orElseGet(() -> {
                    String id = UUID.randomUUID().toString();
                    jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\")"
                            + " VALUES (?, ?, 'EVAL', 'Evaluation', true, now())").params(id, otherOrg).update();
                    return id;
                });
        String product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\", \"updatedAt\")"
                + " VALUES (?, ?, ?, 'Survey', 'service', 100, now())").params(product, otherOrg, "P" + sfx()).update();
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Document\" (id, \"organizationId\", \"documentNumber\", \"documentType\", \"partnerId\","
                + " \"issueDate\", status, subtotal, \"totalAmount\", \"salespersonId\", \"sourceKind\", \"updatedAt\","
                + " \"documentTypeId\") VALUES (?, ?, ?, ?::\"DocumentType\", ?, ?::date + interval '9 hours', 'posted', ?, ?,"
                + " ?, 'manual', now(), (SELECT id FROM \"DocumentTypeDef\" WHERE code = ?))").params(id, otherOrg,
                        "EVA-" + sfx(), type, customer, day.toString(), amount, amount, seller.userId(), type).update();
        jdbc.sql("INSERT INTO \"DocumentLine\" (id, \"organizationId\", \"documentId\", \"productId\", description, quantity,"
                + " \"unitPrice\", subtotal, total) VALUES (?, ?, ?, ?, 'Survey', 1, ?, ?, ?)").params(UUID.randomUUID()
                        .toString(), otherOrg, id, product, amount, amount, amount).update();
    }

    // ---- evaluating ------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("EVA-1 to EVA-7, SEC-2: the client's month is explained, decided by the next level and closed at 92.2 %")
    void clientsMonth() {
        P carl = somebody("Carl");
        JsonNode card = review(carl, clientGoals(), 380, 42000, 35);
        String id = card.get("id").asString();
        assertThat(card.get("actions").valueStream().map(JsonNode::asString).toList()).contains("evaluate", "add_action");
        assertThat(submitRefused(lena, card)).startsWith("Units sold").endsWith(
                " is below its target. Choose a reason and explain it");

        // half an evaluation can be saved, not submitted
        write(lena, card, "A slow month", because(card, 0, staffing, "Two people were ill", null));
        assertThat(submitRefused(lena, card)).startsWith("Units sold").endsWith(
                " is below 80%. Add a corrective action, or say why none is needed");
        req(lena, 201, "POST", "/performance/actions", body("goalId", goalId(card, 0), "title", "Train a stand-in", "ownerId",
                carl.employeeId(), "dueDate", today.plusDays(20).toString()));
        assertThat(submitRefused(lena, card)).startsWith("Revenue").endsWith("Choose a reason and explain it");
        JsonNode written = write(lena, card, "A slow month", because(card, 1, staffing, "Follows from the units", null));
        JsonNode open = written.get("evaluations").get(0);
        assertThat(open.get("state").asString()).isEqualTo("open");
        assertThat(open.get("goals").size()).as("a goal that is left out keeps its text").isEqualTo(2);
        assertThat(open.get("goals").get(0).get("reason").asString()).isEqualTo("Staffing");

        // the person concerned sees the figures, not what is being written about them
        JsonNode own = card(carl, id);
        num(own.get("overall"), "92.2");
        assertThat(own.get("rating").isNull()).isTrue();
        assertThat(own.get("evaluations").toString()).doesNotContain("Two people were ill").doesNotContain("A slow month");
        assertThat(own.get("correctiveActions").size()).as("an action of their own").isEqualTo(1);
        refused(brian, 404, "Scorecard not found", "PUT", CARDS + "/" + id + "/evaluation/comment", body("comment", "x"));
        refused(lena, 403, "Only the responsible person can add this comment", "PUT", CARDS + "/" + id
                + "/evaluation/comment", body("comment", "x"));
        int version = card(lena, id).get("version").asInt();
        JsonNode commented = req(carl, 200, "PUT", CARDS + "/" + id + "/evaluation/comment", body("comment",
                "The stand-in starts in January"));
        assertThat(commented.get("evaluations").get(0).get("ownerComment").asString()).isEqualTo(
                "The stand-in starts in January");
        assertThat(card(lena, id).get("version").asInt()).as("the manager's open form can still be saved").isEqualTo(version);

        JsonNode evaluated = act(lena, id, "evaluation/submit");
        assertThat(evaluated.get("status").asString()).isEqualTo("evaluated");
        for (P nobody : List.of(lena, carl, grace, boss)) {
            assertThat(decide(nobody, evaluated, "approved", null).status()).as(nobody.name()).isEqualTo(400);
        }
        refused(carl, 400, "Figures can be typed while the scorecard is active or in review", "POST",
                "/performance/goals/" + goalId(card, 0) + "/entries", body("date", month.toString(), "part", 100));
        assertThat(card(carl, id).get("rating").isNull()).as("not before it is approved").isTrue();
        JsonNode judged = card(samuel, id);
        assertThat(judged.get("rating").asString()).isEqualTo("Below target");
        assertThat(judged.get("actions").valueStream().map(JsonNode::asString).toList()).contains("decide");

        JsonNode done = approve(samuel, id);
        assertThat(done.get("status").asString()).isEqualTo("closed");
        JsonNode result = card(carl, id);
        num(result.get("overall"), "92.2");
        assertThat(result.get("rating").asString()).isEqualTo("Below target");
        JsonNode e = result.get("evaluations").get(0);
        assertThat(e.get("state").asString()).isEqualTo("approved");
        assertThat(e.get("summary").asString()).isEqualTo("A slow month");
        num(e.get("overall"), "92.2");
        num(e.get("goals").get(0).get("actual"), "380");
        num(e.get("goals").get(0).get("achievement"), "76.0");
        assertThat(e.get("goals").get(0).get("explanation").asString()).isEqualTo("Two people were ill");
        assertThat(e.get("goals").get(2).get("reason").isNull()).isTrue();
        assertThat(texts(result.get("approvals"), "status")).containsExactly("approved", "approved");
    }

    @Test
    @DisplayName("EVA-2, CAL-6: a goal without data needs an explanation and does not count as zero")
    void noData() {
        P dora = somebody("Dora");
        JsonNode card = review(dora, List.of(goal(units, 100, "weight", 60), goal(revenue, 100, "weight", 40)), 110);
        assertThat(submitRefused(lena, card)).startsWith("Revenue").endsWith(" has no data. Explain why");
        write(lena, card, null, because(card, 1, null, "The till was not connected yet", null));
        JsonNode done = close(card);
        num(done.get("overall"), "110.0");
        num(done.get("basis"), "60");
        num(done.get("evaluations").get(0).get("goals").get(1).get("actual"), null);
        assertThat(done.get("rating").asString()).isEqualTo("Exceeded");
    }

    @Test
    @DisplayName("LIF-4, APR-6: a rejected evaluation is open again, figures included, and is submitted once more")
    void rejected() {
        P emil = somebody("Emil");
        JsonNode card = review(emil, List.of(goal(units, 100)), 90);
        String id = card.get("id").asString();
        write(lena, card, null, because(card, 0, staffing, "Not enough people", null));
        JsonNode first = act(lena, id, "evaluation/submit");
        assertThat(decide(samuel, first, "rejected", "Ten units are missing in the list").status()).isEqualTo(201);
        JsonNode back = card(lena, id);
        assertThat(back.get("status").asString()).isEqualTo("review");
        assertThat(back.get("evaluations").get(0).get("state").asString()).isEqualTo("open");
        assertThat(back.get("evaluations").get(0).get("goals").get(0).get("explanation").asString()).isEqualTo(
                "Not enough people");
        assertThat(back.get("approvals").get(1).get("decisions").get(0).get("comment").asString()).isEqualTo(
                "Ten units are missing in the list"); // the first decision was about the targets
        assertThat(card(emil, id).get("approvals").toString()).as("SEC-2").doesNotContain("Ten units");

        enter(lena, goalId(card, 0), month.plusDays(12), 10);
        JsonNode done = close(card);
        num(done.get("overall"), "100.0");
        num(done.get("evaluations").get(0).get("goals").get(0).get("actual"), "100");
        assertThat(texts(done.get("approvals"), "status")).containsExactly("approved", "rejected", "approved");
    }

    @Test
    @DisplayName("LIF-4: withdrawing an evaluation, and two people who submit in the same moment")
    void withdrawn() {
        P finn = somebody("Finn");
        JsonNode card = review(finn, List.of(goal(units, 100)), 100);
        String id = card.get("id").asString();
        Map<String, Object> b = body("version", card(lena, id).get("version").asInt());
        assertThat(atOnce(3, i -> call("POST", CARDS + "/" + id + "/evaluation/submit", b, lena.token())).stream()
                .map(Res::status).sorted().toList()).containsExactly(200, 409, 409);
        assertThat(act(lena, id, "withdraw").get("status").asString()).isEqualTo("review");
        assertThat(card(lena, id).get("evaluations").get(0).get("state").asString()).isEqualTo("open");
        num(close(card).get("overall"), "100.0");
    }

    @Test
    @DisplayName("LIF-3, LIF-4: an evaluation waits until a target change is decided")
    void targetChangeWaits() {
        P gina = somebody("Gina");
        JsonNode card = active(gina, "month", month, List.of(goal(units, 100)));
        String id = card.get("id").asString();
        enter(gina, goalId(card, 0), month.plusDays(9), 100);
        act(lena, id, "target-changes", "reason", "The shop was closed for two weeks", "goals", List.of(goal(units, 50, "id",
                goalId(card, 0), "weight", 100)));
        night();
        assertThat(card(lena, id).get("status").asString()).isEqualTo("review");
        assertThat(submitRefused(lena, card)).isEqualTo(
                "A target change is still waiting for a decision. Have it decided or withdraw it first");
        approve(samuel, id);
        JsonNode done = close(card);
        num(done.get("goals").get(0).get("target"), "50");
        num(done.get("evaluations").get(0).get("goals").get(0).get("target"), "50");
        num(done.get("overall"), "120.0"); // CAL-4: at most 120 % of one goal counts
    }

    // ---- after closing -----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("LIF-5: a credit note posted after closing leaves the result unchanged and is shown beside it")
    void lateCreditNote() {
        P hana = somebody("Hana");
        document("sales_invoice", hana, month.plusDays(4), 1000);
        String id = draft(boss, "employee", hana.employeeId(), "month", month, List.of(goal(netSales, 1000))).get("id")
                .asString();
        act(boss, id, "submit");
        approve(samuel, id);
        night();
        JsonNode card = card(lena, id);
        num(card.get("overall"), "100.0");
        JsonNode done = close(card);
        JsonNode goal = done.get("evaluations").get(0).get("goals").get(0);
        num(goal.get("actual"), "1000");
        assertThat(goal.get("now").isNull()).as("nothing has changed").isTrue();

        document("credit_note", hana, month.plusDays(20), 250);
        night();
        JsonNode later = card(lena, id);
        num(later.get("overall"), "100.0");
        num(later.get("goals").get(0).get("actual"), "1000");
        assertThat(later.get("rating").asString()).isEqualTo("On target");
        JsonNode beside = later.get("evaluations").get(0).get("goals").get(0);
        num(beside.get("actual"), "1000");
        num(beside.get("achievement"), "100.0");
        num(beside.get("now").get("actual"), "750");
        num(beside.get("now").get("achievement"), "75.0");
        assertThat(card(hana, id).get("evaluations").get(0).get("goals").get(0).get("now").isNull()).isFalse();

        // 90 days later the job no longer asks; whoever wants to know presses Refresh
        jdbc.sql("UPDATE \"PerfEvaluation\" SET \"approvedAt\" = \"approvedAt\" - interval '91 days', \"checkedAt\" ="
                + " \"checkedAt\" - interval '2 days' WHERE \"scorecardId\" = ?").param(id).update();
        document("credit_note", hana, month.plusDays(21), 50);
        night();
        num(card(lena, id).get("evaluations").get(0).get("goals").get(0).get("now").get("actual"), "750");
        JsonNode refreshed = req(lena, 200, "POST", CARDS + "/" + id + "/refresh", null);
        num(refreshed.get("evaluations").get(0).get("goals").get(0).get("now").get("actual"), "700");
        num(refreshed.get("overall"), "100.0");
    }

    @Test
    @DisplayName("LIF-6: opening again needs the right and a reason, starts a new evaluation and keeps the old one")
    void reopened() {
        P ivan = somebody("Ivan");
        JsonNode card = review(ivan, clientGoals(), 380, 42000, 35);
        write(lena, card, "A slow month", because(card, 0, staffing, "Two people were ill", "Both are back"),
                because(card, 1, staffing, "Follows from the units", null));
        JsonNode done = close(card);
        String id = card.get("id").asString();
        Map<String, Object> b = body("version", done.get("version").asInt(), "reason", "120 units were booked elsewhere");
        refused(lena, 403, "Missing required permission(s): performance:approve", "POST", CARDS + "/" + id + "/reopen", b);
        assertThat(call("POST", CARDS + "/" + id + "/reopen", body("version", done.get("version").asInt(), "reason", " "),
                boss.token()).status()).isEqualTo(400);
        JsonNode open = req(boss, 200, "POST", CARDS + "/" + id + "/reopen", b);
        assertThat(open.get("status").asString()).isEqualTo("review");
        assertThat(open.get("evaluations").size()).isEqualTo(2);
        assertThat(open.get("evaluations").get(0).get("revision").asInt()).isEqualTo(2);
        assertThat(open.get("evaluations").get(0).get("goals").get(0).get("explanation").asString()).isEqualTo(
                "Two people were ill");
        JsonNode first = open.get("evaluations").get(1);
        assertThat(first.get("state").asString()).isEqualTo("reopened");
        assertThat(first.get("reopenReason").asString()).isEqualTo("120 units were booked elsewhere");
        num(first.get("overall"), "92.2");

        enter(lena, goalId(card, 0), month.plusDays(11), 120);
        JsonNode again = close(card);
        num(again.get("overall"), "100.2"); // (100 + 84 + 116.7) / 3
        assertThat(again.get("rating").asString()).isEqualTo("On target");
        num(again.get("evaluations").get(1).get("overall"), "92.2");
        num(again.get("evaluations").get(1).get("goals").get(0).get("actual"), "380");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'PerfScorecard' AND \"entityId\" = ? AND"
                + " action = 'reopen'").param(id).query(Long.class).single()).isEqualTo(1);
    }

    // ---- the next period -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("LIF-7, TRD-2: the next period starts with the same goals, no targets and the closed result beside them")
    void nextPeriod() {
        P jana = somebody("Jana");
        String retired = kpi("Visits", "sum", "number");
        LocalDate before = month.minusMonths(1);
        JsonNode card = active(jana, "month", before, List.of(goal(units, 1000, "weight", 70, "expectation",
                "Mostly in the north"), goal(retired, 10, "weight", 30)));
        enter(jana, goalId(card, 0), before.plusDays(3), 880);
        enter(jana, goalId(card, 1), before.plusDays(3), 12);
        JsonNode visits = req(boss, 200, "GET", "/performance/kpis/" + retired, null);
        req(boss, 200, "PATCH", "/performance/kpis/" + retired, PerfSetupIT.with(PerfSetupIT.form(visits), "isActive", false));
        night();
        write(lena, card, null, because(card, 0, staffing, "One week without a car", null));
        JsonNode done = close(card);
        String id = card.get("id").asString();

        P omar = person("Omar", finance, grace, managerRole);
        refused(omar, 404, "Scorecard not found", "POST", CARDS + "/" + id + "/next-period", null);
        JsonNode next = req(lena, 200, "POST", CARDS + "/" + id + "/next-period", null);
        assertThat(next.get("created").asBoolean()).isTrue();
        assertThat(next.get("skipped").size()).isEqualTo(1);
        assertThat(next.get("skipped").get(0).get("name").asString()).startsWith("Visits");
        JsonNode draft = card(lena, next.get("id").asString());
        assertThat(draft.get("status").asString()).isEqualTo("draft");
        assertThat(draft.get("startDate").asString()).isEqualTo(month.toString());
        assertThat(draft.get("goals").size()).isEqualTo(1);
        num(draft.get("goals").get(0).get("target"), null);
        assertThat(draft.get("goals").get(0).get("expectation").asString()).isEqualTo("Mostly in the north");
        JsonNode previous = draft.get("goals").get(0).get("comparison").get("previous");
        num(previous.get("actual"), "880");
        assertThat(previous.get("origin").asString()).isEqualTo("closed");
        assertThat(done.get("status").asString()).isEqualTo("closed");

        JsonNode twice = req(lena, 200, "POST", CARDS + "/" + id + "/next-period", null);
        assertThat(twice.get("created").asBoolean()).isFalse();
        assertThat(twice.get("id").asString()).isEqualTo(next.get("id").asString());
        refused(lena, 400, "Only a scorecard whose targets were approved can be copied to the next period", "POST",
                CARDS + "/" + next.get("id").asString() + "/next-period", null);
    }

    @Test
    @DisplayName("LIF-7: pressed by several people at once there is one draft")
    void nextPeriodAtOnce() {
        P kim = somebody("Kim");
        JsonNode card = active(kim, "month", month, List.of(goal(units, 100)));
        List<Res> all = atOnce(4, i -> call("POST", CARDS + "/" + card.get("id").asString() + "/next-period", null,
                lena.token()));
        assertThat(all.stream().map(Res::status).toList()).containsOnly(200);
        assertThat(all.stream().map(r -> r.body().get("id").asString()).distinct().toList()).hasSize(1);
        assertThat(all.stream().filter(r -> r.body().get("created").asBoolean()).count()).isEqualTo(1);
    }

    // ---- somebody leaves ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("LIF-8: the scorecard of somebody who left ends early, with the figures up to their last working day")
    void endEarly() {
        LocalDate last = today.minusDays(1);
        assumeTrue(last.getYear() == today.getYear(), "on 1 January nobody can have left during this year yet");
        P luca = somebody("Luca");
        JsonNode card = active(luca, "year", today, List.of(goal(units, 10)));
        String id = card.get("id").asString();
        enter(luca, goalId(card, 0), last, 10);
        enter(luca, goalId(card, 0), today, 7);
        num(card(lena, id).get("goals").get(0).get("actual"), "17");
        assertThat(card.get("actions").valueStream().map(JsonNode::asString).toList()).doesNotContain("end_early");
        Res early = call("POST", CARDS + "/" + id + "/end-early", body("version", card(lena, id).get("version").asInt()),
                lena.token());
        assertThat(early.status()).isEqualTo(400);
        assertThat(early.body().get("message").asString()).startsWith(
                "This ends only the scorecard of somebody who left during the period");

        req(boss, 201, "POST", "/hr/employees/" + luca.employeeId() + "/terminate", body("terminationDate", last.toString(),
                "reason", "New job", "disableAccount", false, "resigned", true));
        assertThat(card(lena, id).get("actions").valueStream().map(JsonNode::asString).toList()).contains("end_early");
        JsonNode ended = act(lena, id, "end-early");
        assertThat(ended.get("status").asString()).isEqualTo("review");
        assertThat(ended.get("lastDay").asString()).isEqualTo(last.toString());
        num(ended.get("goals").get(0).get("actual"), "10");
        assertThat(ended.get("figuresTo").asString()).isEqualTo(last.toString());
        JsonNode done = close(ended);
        num(done.get("overall"), "100.0");
        refused(lena, 400, "This person has left before the next period", "POST", CARDS + "/" + id + "/next-period", null);
    }

    @Test
    @DisplayName("SEC-1, SEC-3: what the commands of an evaluation need, and nothing for another company")
    void permissions() {
        P mia = somebody("Mia");
        JsonNode card = closed(mia, units, month, 1000);
        String id = CARDS + "/" + card.get("id").asString();
        Map<String, Object> version = body("version", 1);
        Map<String, Object> reason = body("version", 1, "reason", "Because");
        P nobody = login("Nobody", null);
        P demo = new P(null, null, adminToken, "Demo");
        for (String[] c : new String[][] {{"PUT", "/evaluation"}, {"PUT", "/evaluation/comment"}, {"POST",
            "/evaluation/submit"}, {"POST", "/reopen"}, {"POST", "/end-early"}, {"POST", "/next-period"}}) {
            Map<String, Object> b = "/reopen".equals(c[1]) ? reason : "/evaluation/comment".equals(c[1]) ? body("comment", "x")
                    : "/next-period".equals(c[1]) ? null : version;
            assertThat(call(c[0], id + c[1], b, nobody.token()).status()).as(c[1]).isEqualTo(403);
            refused(demo, 404, "Scorecard not found", c[0], id + c[1], b);
        }
        // staff comment on their own scorecard and do nothing else
        for (String path : List.of("/evaluation/submit", "/end-early", "/next-period", "/reopen")) {
            assertThat(call("POST", id + path, "/reopen".equals(path) ? reason : version, mia.token()).status()).as(path)
                    .isEqualTo(403);
        }
        refused(mia, 400, "Comments can be added while the scorecard is in review", "PUT", id + "/evaluation/comment",
                body("comment", "x"));
        refused(lena, 400, "The evaluation is written while the scorecard is in review", "PUT", id + "/evaluation",
                body("version", card.get("version").asInt(), "goals", List.of()));
    }
}
