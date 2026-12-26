package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Scorecards from draft to review: targets, approvals, changes, typed-in figures and who may see what. */
class PerfScorecardIT extends PerfTestSupport {

    String units;
    String revenue;
    String customers;
    LocalDate lastMonth;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        revenue = kpi("Revenue", "sum", "money");
        customers = kpi("New customers", "count", "number");
        lastMonth = today.minusMonths(1).withDayOfMonth(1);
    }

    /** A month nobody else in this suite uses, so that every test has Alice's scorecard to itself. */
    private int monthsBack = 1;

    LocalDate freeMonth() {
        return today.minusMonths(++monthsBack).withDayOfMonth(1);
    }

    List<Map<String, Object>> clientGoals() {
        return List.of(goal(units, 500), goal(revenue, 50000), goal(customers, 30));
    }

    // ---- the client's example ---------------------------------------------------------------------------------------

    @Test
    @DisplayName("CAL-4, LIF-1, APR-2: the client's month from draft to 92.2 %, below target")
    void clientsMonth() {
        JsonNode card = draft(lena, "employee", alice.employeeId(), "month", lastMonth.plusDays(9), clientGoals());
        String id = card.get("id").asString();
        assertThat(card.get("status").asString()).isEqualTo("draft");
        assertThat(card.get("startDate").asString()).isEqualTo(lastMonth.toString());
        assertThat(card.get("endDate").asString()).isEqualTo(lastMonth.plusMonths(1).minusDays(1).toString());
        assertThat(card.get("owner").get("name").asString()).isEqualTo("Alice T");
        assertThat(card.get("goals").valueStream().map(g -> g.get("weight").asString()).toList())
                .containsExactly("33.33", "33.33", "33.34");
        assertThat(card.get("actions").valueStream().map(JsonNode::asString).toList())
                .containsExactly("edit", "submit", "delete");
        refused(alice, 404, "Scorecard not found", "GET", CARDS + "/" + id, null); // SEC-2: not before Active

        JsonNode submitted = act(lena, id, "submit");
        assertThat(submitted.get("status").asString()).isEqualTo("submitted");
        assertThat(decide(lena, submitted, "approved", null).status()).isEqualTo(400);
        assertThat(decide(alice, submitted, "approved", null).status()).isEqualTo(400);
        assertThat(decide(grace, submitted, "approved", null).status()).isEqualTo(400);
        P everythingElse = login("Ida", role("Back office", "performance:read", "performance:manage_all",
                "performance:approve_own", "approvals:manage"));
        assertThat(decide(everythingElse, submitted, "approved", null).status()).as("seeing it is not deciding")
                .isEqualTo(400);
        assertThat(card(lena, id).get("status").asString()).isEqualTo("submitted");

        JsonNode active = approve(samuel, id);
        assertThat(active.get("status").asString()).isEqualTo("active");
        assertThat(active.get("setAfterPeriod").asBoolean()).as("PER-7").isTrue();
        num(active.get("overall"), null); // CAL-5, CAL-6: nothing typed in is no data
        assertThat(texts(active.get("goals"), "progress")).containsOnly("no_data");

        enter(alice, goalId(active, 0), lastMonth.plusDays(3), 200);
        enter(alice, goalId(active, 0), lastMonth.plusDays(20), 180, "note", "Late delivery");
        enter(alice, goalId(active, 1), lastMonth.plusDays(20), 42000);
        JsonNode list = enter(lena, goalId(active, 2), lastMonth.plusDays(27), 35);
        num(list.get("goal").get("achievement"), "116.7");

        JsonNode done = card(lena, id);
        num(done.get("goals").get(0).get("actual"), "380");
        num(done.get("goals").get(0).get("achievement"), "76.0");
        num(done.get("goals").get(0).get("variance"), "-120");
        assertThat(done.get("goals").get(0).get("favourable").asBoolean()).isFalse();
        num(done.get("goals").get(1).get("achievement"), "84.0");
        num(done.get("goals").get(2).get("achievement"), "116.7");
        num(done.get("goals").get(2).get("variance"), "5");
        assertThat(done.get("goals").get(2).get("favourable").asBoolean()).isTrue();
        num(done.get("overall"), "92.2");
        assertThat(done.get("rating").asString()).isEqualTo("Below target");

        JsonNode own = card(alice, id);
        num(own.get("overall"), "92.2");
        assertThat(own.get("rating").isNull()).as("the rating is shown once it is approved (SEC-2)").isTrue();

        night();
        assertThat(card(alice, id).get("status").asString()).as("Active → Review").isEqualTo("review");
    }

    // ---- approvals ---------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("APR-6, APR-7, APR-11: a rejection needs a reason, goes back to draft and stays in the history")
    void rejection() {
        String id = draft(lena, "employee", alice.employeeId(), "month", freeMonth(), clientGoals()).get("id").asString();
        JsonNode first = act(lena, id, "submit");
        Res silent = decide(samuel, first, "rejected", " ");
        assertThat(silent.status()).isEqualTo(400);
        assertThat(silent.body().get("message").asString()).isEqualTo("Give the reason for the rejection");
        assertThat(decide(samuel, first, "rejected", "500 units is too low").status()).isEqualTo(201);

        JsonNode back = card(lena, id);
        assertThat(back.get("status").asString()).isEqualTo("draft");
        assertThat(back.get("targets").get(0).get("state").asString()).isEqualTo("rejected");
        JsonNode decision = back.get("approvals").get(0).get("decisions").get(0);
        assertThat(decision.get("comment").asString()).isEqualTo("500 units is too low");
        assertThat(decision.get("decidedBy").asString()).isEqualTo("T");

        JsonNode changed = req(lena, 200, "PATCH", CARDS + "/" + id, body("version", back.get("version").asInt(), "goals",
                List.of(goal(units, 600, "id", goalId(back, 0)), goal(customers, 30, "id", goalId(back, 2)))));
        assertThat(changed.get("goals").size()).isEqualTo(2);
        JsonNode second = act(lena, id, "submit");
        assertThat(second.get("requestId").asString()).isNotEqualTo(first.get("requestId").asString());
        JsonNode active = approve(samuel, id);
        assertThat(active.get("status").asString()).isEqualTo("active");
        num(active.get("goals").get(0).get("target"), "600");
        assertThat(texts(active.get("approvals"), "status")).containsExactly("rejected", "approved");
        assertThat(texts(active.get("targets"), "state")).containsExactly("in_force", "rejected");
        assertThat(active.get("targets").get(1).get("goals").size()).as("the goal taken off is still in its version")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("APR-3, APR-4: the department manager's own proposal goes one level up, never to themselves")
    void ownProposalGoesUp() {
        String id = draft(samuel, "employee", lena.employeeId(), "month", lastMonth, clientGoals()).get("id").asString();
        JsonNode card = act(samuel, id, "submit");
        Res own = decide(samuel, card, "approved", null);
        assertThat(own.status()).isEqualTo(400);
        assertThat(decide(lena, card, "approved", null).status()).as("the person being measured").isEqualTo(400);
        assertThat(approve(grace, id).get("status").asString()).isEqualTo("active");
    }

    @Test
    @DisplayName("APR-5, APR-13: department targets go to the holders of the permission until somebody is chosen")
    void departmentTargets() {
        String first = draft(samuel, "department", sales, "year", lastMonth, clientGoals()).get("id").asString();
        assertThat(decide(samuel, act(samuel, first, "submit"), "approved", null).status()).isEqualTo(400);
        assertThat(approve(boss, first).get("status").asString()).isEqualTo("active");

        // the cell is emptied: nobody is asked, not even a holder of the permission
        req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(cell("department", TARGETS))));
        String id = draft(samuel, "department", sales, "quarter", lastMonth, clientGoals()).get("id").asString();
        Res refused = call("POST", CARDS + "/" + id + "/submit", body("version", card(samuel, id).get("version").asInt()),
                samuel.token());
        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body().get("message").asString()).startsWith("Nobody can approve this yet. Ask your administrator"
                + " to choose an approver for department scorecards in Performance setup.");
        assertThat(card(samuel, id).get("status").asString()).isEqualTo("draft");

        JsonNode grid = req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(
                cell("department", TARGETS, "approver", "user", "userIds", List.of(grace.userId())))));
        JsonNode cell = grid.get("cells").valueStream().filter(c -> "department".equals(c.get("level").asString())
                && TARGETS.equals(c.get("entityType").asString())).findFirst().orElseThrow();
        assertThat(cell.get("problem").isNull()).isTrue();
        act(samuel, id, "submit");
        assertThat(approve(grace, id).get("status").asString()).isEqualTo("active");

        // taken away again while something waits: nobody can decide, and Setup lists it (APR-10)
        String waiting = draft(samuel, "department", sales, "month", lastMonth, clientGoals()).get("id").asString();
        JsonNode card = act(samuel, waiting, "submit");
        JsonNode empty = req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(
                cell("department", TARGETS))));
        assertThat(texts(empty.get("stuck"), "entityId")).contains(waiting);
        assertThat(decide(grace, card, "approved", null).status()).isEqualTo(400);
        assertThat(act(samuel, waiting, "withdraw").get("status").asString()).isEqualTo("draft");
        JsonNode cancelled = act(samuel, waiting, "cancel", "reason", "Not needed");
        assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");
    }

    @Test
    @DisplayName("ORG-7: the company's scorecard belongs to the general manager chosen in Setup")
    void companyScorecard() {
        refused(grace, 403, "Only the general manager chosen in Performance setup can prepare the company's scorecard",
                "POST", CARDS, body("level", "company", "periodType", "year", "date", lastMonth.toString()));
        JsonNode s = req(boss, 200, "GET", "/performance/settings", null);
        req(boss, 200, "PUT", "/performance/settings", settings(s, "generalManagerId", grace.employeeId()));
        String director = role("Director", "performance:self");
        req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(
                cell("company", TARGETS, "approver", "role", "roleIds", List.of(director)))));
        String id = draft(grace, "company", null, "year", lastMonth, List.of(goal(revenue, 900000))).get("id").asString();
        act(grace, id, "submit");
        assertThat(card(boss, id).get("actions").toString()).as("APR-14: nobody has that role yet").contains("decide");
        act(grace, id, "withdraw");
        P dan = login("Dan", director);
        act(grace, id, "submit");
        assertThat(approve(dan, id).get("status").asString()).isEqualTo("active");
        // SEC-2: the approver keeps what they decided; the staff do not see the company's scorecard
        assertThat(card(dan, id).get("level").asString()).isEqualTo("company");
        refused(alice, 404, "Scorecard not found", "GET", CARDS + "/" + id, null);
        JsonNode view = req(grace, 200, "GET", "/performance/company?periodType=year&date=" + lastMonth, null);
        assertThat(view.get("company").get("id").asString()).isEqualTo(id);
    }

    void refusedStart(P who, String id, String start) {
        Res r = call("POST", CARDS + "/" + id + "/submit", body("version", card(who, id).get("version").asInt()),
                who.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).startsWith(start);
    }

    static Map<String, Object> settings(JsonNode s, Object... changed) {
        Map<String, Object> b = body("firstWeekday", s.get("firstWeekday").asInt(), "achievementCap",
                s.get("achievementCap").decimalValue(), "actionBelow", s.get("actionBelow").decimalValue(),
                "entryReminderDays", s.get("entryReminderDays").asInt(), "evaluationReminderDays",
                s.get("evaluationReminderDays").asInt(), "trendPeriods", s.get("trendPeriods").asInt(), "trendPoints",
                s.get("trendPoints").decimalValue(), "generalManagerId",
                s.get("generalManager").isNull() ? null : s.get("generalManager").get("id").asString());
        b.putAll(body(changed));
        return b;
    }

    @Test
    @DisplayName("APR-8: a delegate decides in the name of the department manager, for these documents and days only")
    void delegation() {
        P dora = person("Dora", finance, grace, staffRole);
        JsonNode options = req(samuel, 200, "GET", "/approvals/delegations/options", null);
        assertThat(options.get("entityTypes").valueStream().map(JsonNode::asString).toList())
                .contains(TARGETS, TARGET_CHANGE, "performance_evaluation");
        String id = draft(lena, "employee", alice.employeeId(), "month", freeMonth(), clientGoals()).get("id").asString();
        JsonNode card = act(lena, id, "submit");
        refused(dora, 404, "Scorecard not found", "GET", CARDS + "/" + id, null);
        req(samuel, 201, "POST", "/approvals/delegations", body("delegateId", dora.userId(), "startDate", today.toString(),
                "endDate", today.plusDays(5).toString(), "entityTypes", List.of(TARGETS), "reason", "Leave"));
        JsonNode mine = req(dora, 200, "GET", "/performance/me", null);
        assertThat(texts(mine.get("decide"), "id")).containsExactly(id);
        assertThat(card(dora, id).get("actions").valueStream().map(JsonNode::asString).toList()).contains("decide");
        assertThat(decide(dora, card, "approved", null).status()).isEqualTo(201);
        JsonNode decision = card(lena, id).get("approvals").get(0).get("decisions").get(0);
        assertThat(decision.get("onBehalfOf").isNull()).isFalse();
        // not for a target change
        JsonNode change = act(lena, id, "target-changes", "reason", "More staff", "goals", List.of(
                goal(units, 700, "id", goalId(card, 0), "weight", 100)));
        assertThat(decide(dora, change, "approved", null).status()).isEqualTo(400);
        assertThat(act(lena, id, "withdraw").get("change").isNull()).isTrue();
    }

    // ---- target changes ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("LIF-3: a target change waits for approval while the old targets stay in force")
    void targetChange() {
        JsonNode card = active("month", freeMonth(), clientGoals());
        String id = card.get("id").asString();
        List<Map<String, Object>> asked = List.of(goal(units, 450, "id", goalId(card, 0), "weight", 40),
                goal(revenue, 50000, "id", goalId(card, 1), "weight", 40),
                goal(kpi("Visits", "sum", "other", "unitLabel", "visits"), 12, "weight", 20));
        Res noReason = call("POST", CARDS + "/" + id + "/target-changes", body("version", card.get("version").asInt(),
                "reason", " ", "goals", asked), lena.token());
        assertThat(noReason.status()).isEqualTo(400);
        JsonNode waiting = act(lena, id, "target-changes", "reason", "Two weeks without stock", "goals", asked);
        assertThat(waiting.get("status").asString()).isEqualTo("active");
        num(waiting.get("goals").get(0).get("target"), "500");
        assertThat(waiting.get("goals").size()).isEqualTo(3);
        JsonNode change = waiting.get("change");
        assertThat(change.get("reason").asString()).isEqualTo("Two weeks without stock");
        assertThat(change.get("goals").valueStream().filter(g -> g.get("removed").asBoolean()).count()).isEqualTo(1);
        assertThat(change.get("goals").valueStream().filter(g -> g.get("isNew").asBoolean()).count()).isEqualTo(1);
        refused(lena, 400, "Something is already waiting for a decision. Withdraw it first", "POST",
                CARDS + "/" + id + "/target-changes", body("version", waiting.get("version").asInt(), "reason", "Again",
                        "goals", asked));
        assertThat(decide(lena, waiting, "approved", null).status()).isEqualTo(400);

        JsonNode after = approve(samuel, id);
        assertThat(after.get("change").isNull()).isTrue();
        num(after.get("goals").get(0).get("target"), "450");
        assertThat(after.get("goals").size()).isEqualTo(3);
        assertThat(after.get("goals").get(2).get("unitLabel").asString()).isEqualTo("visits");
        assertThat(texts(after.get("targets"), "state")).containsExactly("in_force", "replaced");
        assertThat(after.get("targets").get(0).get("reason").asString()).isEqualTo("Two weeks without stock");

        refused(lena, 400, "Nothing is different from the targets in force", "POST", CARDS + "/" + id + "/target-changes",
                body("version", card(lena, id).get("version").asInt(), "reason", "None", "goals", List.of(
                        goal(units, 450, "id", goalId(after, 0), "weight", 40),
                        goal(revenue, 50000, "id", goalId(after, 1), "weight", 40),
                        goal(after.get("goals").get(2).get("kpiId").asString(), 12, "id", goalId(after, 2), "weight", 20))));
    }

    @Test
    @DisplayName("LIF-2, KPI-9, KPI-11: what a scorecard must look like before it is submitted")
    void completeBeforeSubmit() {
        LocalDate month = freeMonth();
        String id = draft(lena, "employee", alice.employeeId(), "month", month, List.of()).get("id").asString();
        refusedStart(lena, id, "Add at least one goal");
        save(id, List.of(goal(units, 500, "weight", 60), goal(revenue, 100, "weight", 30)));
        refusedStart(lena, id, "The weights total 90 and must total 100");
        save(id, List.of(goal(units, null, "weight", 100)));
        assertThat(call("POST", CARDS + "/" + id + "/submit", body("version", card(lena, id).get("version").asInt()),
                lena.token()).body().get("message").asString()).endsWith("has no target");
        Res twice = call("PATCH", CARDS + "/" + id, body("version", card(lena, id).get("version").asInt(), "goals",
                List.of(goal(units, 1), goal(units, 2))), lena.token());
        assertThat(twice.status()).isEqualTo(400);
        assertThat(twice.body().get("message").asString()).contains("is on the scorecard twice");

        String yearly = kpi("Audit score", "ratio", "percent", "minPeriod", "quarter");
        Res tooShort = call("PATCH", CARDS + "/" + id, body("version", card(lena, id).get("version").asInt(), "goals",
                List.of(goal(yearly, 90))), lena.token());
        assertThat(tooShort.status()).isEqualTo(400);
        assertThat(tooShort.body().get("message").asString()).endsWith("needs a period of at least a quarter");
        Res unknown = call("PATCH", CARDS + "/" + id, body("version", card(lena, id).get("version").asInt(), "goals",
                List.of(goal(units, 1, "filters", Map.of("budgetId", "x")))), lena.token());
        assertThat(unknown.body().get("message").asString()).endsWith("cannot be limited to a budget");

        // a draft that was never submitted can be deleted; the month is free again (PER-5)
        refused(lena, 409, "There is already a scorecard for this owner and period", "POST", CARDS, body("level",
                "employee", "ownerId", alice.employeeId(), "periodType", "month", "date", month.plusDays(3).toString()));
        req(lena, 200, "DELETE", CARDS + "/" + id, null);
        draft(lena, "employee", alice.employeeId(), "month", month, List.of());
    }

    void save(String id, List<?> goals) {
        req(lena, 200, "PATCH", CARDS + "/" + id, body("version", card(lena, id).get("version").asInt(), "goals", goals));
    }

    @Test
    @DisplayName("LIF-9: the second of two savers is told to reload, and of two creators one wins")
    void versions() {
        LocalDate month = freeMonth();
        Map<String, Object> b = body("level", "employee", "ownerId", alice.employeeId(), "periodType", "month", "date",
                month.toString());
        assertThat(atOnce(4, i -> call("POST", CARDS, b, lena.token())).stream().map(Res::status).sorted().toList())
                .containsExactly(201, 409, 409, 409);
        JsonNode card = req(lena, 200, "GET", CARDS + "?periodType=month&startDate=" + month + "&ownerId="
                + alice.employeeId(), null).get("data").get(0);
        String id = card.get("id").asString();
        int version = card(lena, id).get("version").asInt();
        req(lena, 200, "PATCH", CARDS + "/" + id, body("version", version, "expectations", "Visit the north"));
        refused(lena, 409, "This scorecard was changed by someone else. Reload it and try again.", "PATCH",
                CARDS + "/" + id, body("version", version, "expectations", "Something else"));
        assertThat(card(lena, id).get("expectations").asString()).isEqualTo("Visit the north");
        Map<String, Object> goals = body("version", card(lena, id).get("version").asInt(), "goals", clientGoals());
        assertThat(atOnce(3, i -> call("PATCH", CARDS + "/" + id, goals, lena.token())).stream().map(Res::status).sorted()
                .toList()).containsExactly(200, 409, 409);
    }

    // ---- typed-in figures -----------------------------------------------------------------------------------------

    @Test
    @DisplayName("KPI-5: who types figures, for which days, and what corrections do")
    void entries() {
        String days = kpi("Days to process", "average", "days", "lowerIsBetter", true);
        String stock = kpi("Open complaints", "closing", "number", "lowerIsBetter", true);
        LocalDate month = freeMonth();
        JsonNode card = active("month", month, List.of(goal(days, 3, "weight", 50), goal(stock, 5, "weight", 50)));
        String average = goalId(card, 0);
        String closing = goalId(card, 1);
        String path = "/performance/goals/" + average + "/entries";
        refused(brian, 404, "Goal not found", "POST", path, body("date", month.toString(), "part", 1, "whole", 1));
        refused(samuel, 400, "The date must be inside the period of the scorecard", "POST", path, body("date",
                month.minusDays(1).toString(), "part", 1, "whole", 1));
        refused(alice, 400, "Type both parts of the figure", "POST", path, body("date", month.toString(), "part", 1));

        // KPI-3: 10 orders in 20 days and 2 orders in 16 days are 3.0 days, not 5.0
        enter(alice, average, month.plusDays(4), 20, "whole", 10);
        JsonNode list = enter(alice, average, month.plusDays(9), 16, "whole", 2);
        num(list.get("goal").get("actual"), "3");
        num(list.get("goal").get("achievement"), "100");
        assertThat(list.get("entries").size()).isEqualTo(2);
        assertThat(list.get("canEnter").asBoolean()).isTrue();

        // the latest entry of a closing balance counts, whatever the order of typing
        enter(alice, closing, month.plusDays(20), 4);
        num(enter(alice, closing, month.plusDays(10), 9).get("goal").get("actual"), "4");

        String entry = list.get("entries").get(0).get("id").asString();
        JsonNode corrected = req(alice, 200, "PATCH", path + "/" + entry, body("date", month.plusDays(9).toString(),
                "part", 4, "whole", 2));
        num(corrected.get("goal").get("actual"), "2");
        JsonNode removed = req(alice, 200, "DELETE", path + "/" + entry, null);
        num(removed.get("goal").get("actual"), "2");
        assertThat(jdbc.sql("SELECT action::text FROM \"AuditLog\" WHERE entity = 'PerfEntry' AND \"entityId\" = ?"
                + " ORDER BY \"createdAt\"").param(entry).query(String.class).list())
                .containsExactly("create", "update", "delete");

        JsonNode future = active("year", today, List.of(goal(units, 10)));
        LocalDate tomorrow = today.plusDays(1);
        if (tomorrow.getYear() == today.getYear()) {
            refused(alice, 400, "The date cannot be in the future", "POST", "/performance/goals/" + goalId(future, 0)
                    + "/entries", body("date", tomorrow.toString(), "part", 1));
        }
    }

    // ---- who sees what --------------------------------------------------------------------------------------------

    @Test
    @DisplayName("SEC-1 to SEC-4: colleagues, readers, people limited to a branch and other companies")
    void visibility() {
        LocalDate month = freeMonth();
        String employee = active("month", month, clientGoals()).get("id").asString();
        String team = draft(lena, "team", field, "month", month, clientGoals()).get("id").asString();
        String period = "?periodType=month&startDate=" + month;

        refused(brian, 404, "Scorecard not found", "GET", CARDS + "/" + employee, null);
        refused(brian, 404, "Scorecard not found", "GET", CARDS + "/" + team, null); // still a draft
        act(lena, team, "submit");
        approve(samuel, team);
        assertThat(card(brian, team).get("level").asString()).isEqualTo("team");
        assertThat(texts(req(brian, 200, "GET", CARDS + period, null).get("data"), "id")).containsExactly(team);
        assertThat(texts(req(alice, 200, "GET", CARDS + period, null).get("data"), "id"))
                .containsExactlyInAnyOrder(team, employee);
        assertThat(texts(req(samuel, 200, "GET", CARDS + period, null).get("data"), "id")).contains(team, employee);
        // Brian prepares nothing; Omar does, for others
        assertThat(call("PATCH", CARDS + "/" + employee, body("version", 1), brian.token()).status()).isEqualTo(403);
        P other = person("Omar", finance, grace, managerRole);
        refused(other, 404, "Scorecard not found", "PATCH", CARDS + "/" + employee, body("version", 1));

        P reader = login("Reader", role("Reader", "performance:read"));
        assertThat(texts(req(reader, 200, "GET", CARDS + period, null).get("data"), "id")).contains(team, employee);
        assertThat(card(reader, employee).get("rating").isNull()).isTrue();
        assertThat(call("PATCH", CARDS + "/" + employee, body("version", 1), reader.token()).status()).isEqualTo(403);

        String branch = jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?,"
                + " ?, 'North', now()) RETURNING id").params("perf-" + sfx(), otherOrg, "N" + sfx()).query(String.class)
                .single();
        jdbc.sql("INSERT INTO \"UserDataScope\" (id, \"organizationId\", \"userId\", \"branchId\") VALUES (?, ?, ?, ?)")
                .params("perf-" + sfx(), otherOrg, reader.userId(), branch).update();
        assertThat(req(reader, 200, "GET", CARDS + period, null).get("data").size()).isZero();
        refused(reader, 404, "Scorecard not found", "GET", CARDS + "/" + employee, null);

        P nobody = login("Nobody", null);
        assertThat(call("GET", CARDS, null, nobody.token()).status()).isEqualTo(403);
        refused(nobody, 404, "Scorecard not found", "GET", CARDS + "/" + employee, null);
        P demo = new P(null, null, adminToken, "Demo");
        refused(demo, 404, "Scorecard not found", "GET", CARDS + "/" + employee, null);
        assertThat(texts(req(demo, 200, "GET", CARDS + period, null).get("data"), "id")).doesNotContain(employee, team);
    }

    @Test
    @DisplayName("SEC-1, ORG-9: a manager prepares for everybody below them and for nobody else")
    void whoPrepares() {
        LocalDate month = freeMonth();
        Map<String, Object> forAlice = body("level", "employee", "ownerId", alice.employeeId(), "periodType", "month",
                "date", month.toString());
        assertThat(call("POST", CARDS, forAlice, alice.token()).status()).isEqualTo(403);
        P other = person("Omar", finance, grace, managerRole);
        refused(other, 403, "Only the line manager of this employee can prepare a scorecard for them", "POST", CARDS,
                forAlice);
        refused(lena, 403, "Only the manager of this department can prepare its scorecard", "POST", CARDS, body("level",
                "department", "ownerId", sales, "periodType", "month", "date", month.toString()));
        assertThat(texts(req(lena, 200, "GET", "/performance/owners?level=employee", null), "id"))
                .containsExactlyInAnyOrder(alice.employeeId(), brian.employeeId());
        assertThat(texts(req(samuel, 200, "GET", "/performance/owners?level=employee&search=ali", null), "id"))
                .containsExactly(alice.employeeId());
        assertThat(req(other, 200, "GET", "/performance/owners?level=team", null).size()).isZero();
        draft(samuel, "employee", alice.employeeId(), "month", month, List.of()); // two levels up
        P everybody = login("Eve", role("HR", "performance:manage_all"));
        draft(everybody, "employee", brian.employeeId(), "month", month, List.of());
        refused(everybody, 404, "The owner of the scorecard was not found", "POST", CARDS, body("level", "employee",
                "ownerId", "nobody", "periodType", "month", "date", month.toString()));
    }

    @Test
    @DisplayName("LIF-1: an active scorecard is cancelled only with performance:approve and a reason")
    void cancelActive() {
        JsonNode card = active("month", freeMonth(), clientGoals());
        String id = card.get("id").asString();
        Map<String, Object> b = body("version", card(lena, id).get("version").asInt(), "reason", "Wrong month");
        refused(lena, 403, "Missing required permission(s): performance:approve", "POST", CARDS + "/" + id + "/cancel", b);
        refused(lena, 400, "Only a draft can be edited. Ask for a target change instead", "PATCH", CARDS + "/" + id,
                body("version", card(lena, id).get("version").asInt(), "expectations", "x"));
        req(boss, 200, "POST", CARDS + "/" + id + "/cancel", b);
        JsonNode gone = card(lena, id);
        assertThat(gone.get("status").asString()).isEqualTo("cancelled");
        assertThat(gone.get("cancelReason").asString()).isEqualTo("Wrong month");
        assertThat(gone.get("actions").size()).isZero();
    }
}
