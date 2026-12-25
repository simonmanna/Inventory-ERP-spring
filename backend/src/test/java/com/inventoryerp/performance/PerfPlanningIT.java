package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Targets that come from somewhere else (docs/spec/performance.md LIF-10, LIF-11): handed down from the level above, or
 * copied from a sales target.
 */
class PerfPlanningIT extends PerfTestSupport {

    String units;
    String days;
    /** First day of last month. */
    LocalDate month;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        days = kpi("Days to process", "average", "days", "lowerIsBetter", true);
        month = today.minusMonths(1).withDayOfMonth(1);
        req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(
                cell("department", TARGETS, "approver", "user", "userIds", List.of(grace.userId())))));
    }

    static Map<String, Object> share(String level, String ownerId, Object target) {
        return body("level", level, "ownerId", ownerId, "target", target);
    }

    JsonNode handDown(P who, JsonNode card, int goal, Object... shares) {
        return req(who, 200, "POST", "/performance/goals/" + goalId(card, goal) + "/hand-down", body("targets",
                List.of(shares)));
    }

    /** The scorecard of one owner for a period, as {@code who} finds it in the list. */
    JsonNode of(P who, String ownerId, LocalDate start) {
        JsonNode rows = req(who, 200, "GET", CARDS + "?periodType=month&startDate=" + start + "&ownerId=" + ownerId, null)
                .get("data");
        assertThat(rows.size()).as("one scorecard of the owner").isEqualTo(1);
        return card(who, rows.get(0).get("id").asString());
    }

    // ---- handing down ----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("LIF-10: 450 of 500 are handed down to the team and on to its members; the gap warns and blocks nothing")
    void handDown() {
        LocalDate now = today.withDayOfMonth(1);
        JsonNode dept = draft(samuel, "department", sales, "month", today, List.of(goal(units, 500, "expectation",
                "Two shops")));
        String path = "/performance/goals/" + goalId(dept, 0) + "/hand-down";
        JsonNode below = req(samuel, 200, "GET", path, null);
        assertThat(texts(below.get("owners"), "id")).contains(field, lena.employeeId(), alice.employeeId(),
                brian.employeeId()).doesNotContain(samuel.employeeId(), grace.employeeId());
        assertThat(below.get("owners").get(0).get("level").asString()).as("teams first").isEqualTo("team");
        assertThat(below.get("owners").get(0).get("target").isNull()).isTrue();
        refused(samuel, 400, "This goal can be handed down only to the people below Sales", "POST", path, body("targets",
                List.of(share("employee", grace.employeeId(), 10))));
        refused(lena, 404, "Scorecard not found", "POST", path, body("targets", List.of(share("team", field, 10))));

        JsonNode split = handDown(samuel, dept, 0, share("team", field, 450)).get("goals").get(0).get("handedDown");
        num(split.get("total"), "450");
        num(split.get("gap"), "50");
        assertThat(split.get("owners").get(0).get("owner").asString()).isEqualTo("Field sales");
        assertThat(split.get("owners").get(0).get("status").asString()).isEqualTo("draft");
        assertThat(act(samuel, dept.get("id").asString(), "submit").get("status").asString()).as("a warning, not a refusal")
                .isEqualTo("submitted");

        JsonNode team = of(lena, field, now);
        assertThat(team.get("status").asString()).isEqualTo("draft");
        JsonNode goal = team.get("goals").get(0);
        num(goal.get("target"), "450");
        num(goal.get("weight"), "100");
        assertThat(goal.get("expectation").asString()).isEqualTo("Two shops");
        assertThat(goal.get("handedDownFrom").get("owner").asString()).isEqualTo("Sales");
        assertThat(goal.get("handedDownFrom").get("scorecardId").isNull()).as("she cannot open it yet").isTrue();
        assertThat(goal.get("canHandDown").asBoolean()).isTrue();

        JsonNode members = req(lena, 200, "GET", "/performance/goals/" + goalId(team, 0) + "/hand-down", null).get("owners");
        assertThat(texts(members, "id")).contains(alice.employeeId(), brian.employeeId()).doesNotContain(lena.employeeId());
        JsonNode both = handDown(lena, team, 0, share("employee", alice.employeeId(), 200), share("employee",
                brian.employeeId(), 250));
        num(both.get("goals").get(0).get("handedDown").get("gap"), "0");
        // a second time changes the share and adds nothing
        handDown(lena, team, 0, share("employee", alice.employeeId(), 220));
        JsonNode hers = of(lena, alice.employeeId(), now);
        assertThat(hers.get("goals").size()).isEqualTo(1);
        num(hers.get("goals").get(0).get("target"), "220");
        num(req(lena, 200, "GET", "/performance/goals/" + goalId(team, 0) + "/hand-down", null).get("owners").valueStream()
                .filter(o -> alice.employeeId().equals(o.get("id").asString())).findFirst().orElseThrow().get("target"), "220");

        act(lena, hers.get("id").asString(), "submit");
        refused(lena, 400, "The targets of Alice T were already submitted. Ask for a target change there instead", "POST",
                "/performance/goals/" + goalId(team, 0) + "/hand-down", body("targets", List.of(share("employee",
                        alice.employeeId(), 230))));
        // Samuel named the team's number and still is the one who approves what Lena made of it (APR-4)
        act(lena, team.get("id").asString(), "submit");
        assertThat(approve(samuel, team.get("id").asString()).get("status").asString()).isEqualTo("active");
        JsonNode active = approve(samuel, hers.get("id").asString());
        assertThat(active.get("status").asString()).isEqualTo("active");
        refused(lena, 400, "Nothing can be handed down from the scorecard of an employee", "POST", "/performance/goals/"
                + goalId(active, 0) + "/hand-down", body("targets", List.of(share("employee", brian.employeeId(), 1))));
        // an employee sees where the number comes from, not how the others were measured
        JsonNode own = card(alice, hers.get("id").asString()).get("goals").get(0);
        assertThat(own.get("handedDownFrom").get("owner").asString()).isEqualTo("Field sales");
        assertThat(card(alice, team.get("id").asString()).get("goals").get(0).get("handedDown").isNull()).isTrue();
    }

    @Test
    @DisplayName("LIF-10, KPI-3: typed-in goals add up what the people below typed, through two levels, from their parts")
    void rollUp() {
        LocalDate start = month.minusMonths(2);
        JsonNode dept = draft(samuel, "department", sales, "month", start, List.of(goal(units, 300, "rollUp", true, "weight",
                50), goal(days, 3, "rollUp", true, "weight", 50)));
        handDown(samuel, dept, 0, share("team", field, 300));
        handDown(samuel, dept, 1, share("team", field, 3));
        JsonNode team = of(lena, field, start);
        assertThat(team.get("goals").valueStream().map(g -> g.get("rollUp").asBoolean()).toList()).containsExactly(false,
                false);
        team = req(lena, 200, "PATCH", CARDS + "/" + team.get("id").asString(), body("version", team.get("version").asInt(),
                "goals", List.of(goal(units, 300, "id", goalId(team, 0), "rollUp", true, "weight", 50), goal(days, 3, "id",
                        goalId(team, 1), "rollUp", true, "weight", 50))));
        for (int i = 0; i < 2; i++) {
            handDown(lena, team, i, share("employee", alice.employeeId(), i == 0 ? 100 : 3), share("employee",
                    brian.employeeId(), i == 0 ? 200 : 3));
        }
        String a = of(lena, alice.employeeId(), start).get("id").asString();
        String b = of(lena, brian.employeeId(), start).get("id").asString();
        for (String id : List.of(a, b, team.get("id").asString())) {
            act(lena, id, "submit");
            approve(samuel, id);
        }
        act(samuel, dept.get("id").asString(), "submit");
        approve(grace, dept.get("id").asString());

        // 10 orders in 20 days and 2 orders in 16 days are 3.0 days for the team, not 5.0
        enter(alice, goalId(card(alice, a), 0), start.plusDays(3), 100);
        enter(alice, goalId(card(alice, a), 1), start.plusDays(3), 20, "whole", 10);
        enter(brian, goalId(card(brian, b), 0), start.plusDays(5), 150);
        enter(brian, goalId(card(brian, b), 1), start.plusDays(5), 16, "whole", 2);
        for (JsonNode above : List.of(req(lena, 200, "POST", CARDS + "/" + team.get("id").asString() + "/refresh", null),
                req(samuel, 200, "POST", CARDS + "/" + dept.get("id").asString() + "/refresh", null))) {
            num(above.get("goals").get(0).get("actual"), "250");
            num(above.get("goals").get(1).get("actual"), "3");
            num(above.get("goals").get(1).get("whole"), "12");
            num(above.get("goals").get(1).get("handedDown").get("total"), null); // days do not add up
        }
        refused(lena, 400, card(lena, team.get("id").asString()).get("goals").get(0).get("name").asString()
                + " is added up from the goals handed down from it", "POST", "/performance/goals/" + goalId(team, 0)
                        + "/entries", body("date", start.toString(), "part", 1));
    }

    @Test
    @DisplayName("LIF-10: what the system measures is measured for the team itself, not added up from its members")
    void automaticDoesNotRollUp() {
        String netSales = automatic("sales.net_sales").get("id").asString();
        Res r = call("POST", CARDS, body("level", "team", "ownerId", field, "periodType", "month", "date", month.minusMonths(4)
                .toString(), "goals", List.of(goal(netSales, 100, "rollUp", true))), boss.token());
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).isEqualTo(
                "Net sales is measured by the system and cannot be added up from other goals");
        Res single = call("POST", CARDS, body("level", "employee", "ownerId", alice.employeeId(), "periodType", "month",
                "date", month.minusMonths(4).toString(), "goals", List.of(goal(units, 100, "rollUp", true))), boss.token());
        assertThat(single.status()).isEqualTo(400);
        assertThat(single.body().get("message").asString()).isEqualTo(
                "Nothing can be handed down from the scorecard of an employee");
    }

    // ---- copied from a sales target ---------------------------------------------------------------------------------

    @Test
    @DisplayName("LIF-11: a target copied from a sales target names it and says when it has changed since")
    void salesTarget() {
        String netSales = automatic("sales.net_sales").get("id").asString();
        P carl = person("Carl", sales, lena, staffRole);
        LocalDate start = today.withDayOfMonth(1);
        Map<String, Object> target = body("month", start.toString().substring(0, 7), "metric", "revenue", "salespersonId",
                carl.userId(), "amount", 40000);
        String id = req(boss, 201, "POST", "/sales/targets", target).get("id").asString();
        req(boss, 201, "POST", "/sales/targets", body("month", start.toString().substring(0, 7), "metric", "new_customers",
                "salespersonId", carl.userId(), "amount", 30));
        String path = "/performance/existing-targets?level=employee&ownerId=" + carl.employeeId() + "&periodType=month&date="
                + today + "&kpiId=" + netSales;
        JsonNode offers = req(boss, 200, "GET", path, null);
        assertThat(offers.size()).as("the one with the same measure, person and month").isEqualTo(1);
        assertThat(offers.get(0).get("kind").asString()).isEqualTo("sales_target");
        num(offers.get(0).get("amount"), "40000");
        assertThat(req(boss, 200, "GET", path.replace("periodType=month", "periodType=quarter"), null).size()).isZero();
        assertThat(req(boss, 200, "GET", path.replace(carl.employeeId(), brian.employeeId()), null).size()).isZero();
        assertThat(req(lena, 200, "GET", path, null).size()).as("she may not open the sales reports").isZero();
        refused(samuel, 403, "Only the manager of this department can prepare its scorecard", "GET",
                "/performance/existing-targets?level=department&ownerId=" + finance + "&periodType=month&date=" + today
                        + "&kpiId=" + netSales, null);

        JsonNode card = draft(boss, "employee", carl.employeeId(), "month", today, List.of(goal(netSales, 40000, "source",
                body("kind", "sales_target", "id", id))));
        JsonNode source = card.get("goals").get(0).get("source");
        num(source.get("amount"), "40000");
        assertThat(source.get("now").isNull()).isTrue();
        assertThat(source.get("gone").asBoolean()).isFalse();

        req(boss, 200, "PUT", "/sales/targets/" + id, body("amount", 45000));
        JsonNode later = card(boss, card.get("id").asString()).get("goals").get(0);
        num(later.get("target"), "40000");
        num(later.get("source").get("amount"), "40000");
        num(later.get("source").get("now"), "45000");
        // saving the form again keeps the target and the warning
        JsonNode saved = req(boss, 200, "PATCH", CARDS + "/" + card.get("id").asString(), body("version", card.get("version")
                .asInt(), "goals", List.of(goal(netSales, 40000, "id", goalId(card, 0), "source", body("kind", "sales_target",
                        "id", id)))));
        num(saved.get("goals").get(0).get("source").get("now"), "45000");
        // another number is somebody's own target
        JsonNode typed = req(boss, 200, "PATCH", CARDS + "/" + card.get("id").asString(), body("version", saved.get("version")
                .asInt(), "goals", List.of(goal(netSales, 42000, "id", goalId(card, 0), "source", body("kind", "sales_target",
                        "id", id)))));
        assertThat(typed.get("goals").get(0).get("source").isNull()).isTrue();

        JsonNode copied = req(boss, 200, "PATCH", CARDS + "/" + card.get("id").asString(), body("version", typed.get("version")
                .asInt(), "goals", List.of(goal(netSales, 45000, "id", goalId(card, 0), "source", body("kind", "sales_target",
                        "id", id)))));
        num(copied.get("goals").get(0).get("source").get("amount"), "45000");

        // the source stays with the target when it is approved, and with the next one when that is approved
        String cardId = card.get("id").asString();
        act(boss, cardId, "submit");
        approve(samuel, cardId);
        num(card(boss, cardId).get("goals").get(0).get("source").get("amount"), "45000");
        req(boss, 200, "PUT", "/sales/targets/" + id, body("amount", 50000));
        act(boss, cardId, "target-changes", "reason", "The sales target was raised", "goals", List.of(goal(netSales, 50000,
                "weight", 100, "id", goalId(card, 0), "source", body("kind", "sales_target", "id", id))));
        approve(samuel, cardId);
        JsonNode raised = card(boss, cardId).get("goals").get(0);
        num(raised.get("target"), "50000");
        num(raised.get("source").get("amount"), "50000");
        assertThat(raised.get("source").get("now").isNull()).isTrue();
        req(boss, 200, "DELETE", "/sales/targets/" + id, null);
        assertThat(card(boss, card.get("id").asString()).get("goals").get(0).get("source").get("gone").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("SEC-1, SEC-3: the planning routes need a manager and show nothing to another company")
    void permissions() {
        JsonNode dept = draft(samuel, "department", sales, "quarter", month, List.of(goal(units, 500)));
        String path = "/performance/goals/" + goalId(dept, 0) + "/hand-down";
        Map<String, Object> b = body("targets", List.of(share("team", field, 450)));
        String offers = "/performance/existing-targets?level=team&ownerId=" + field + "&periodType=month&date=" + today
                + "&kpiId=" + units;
        for (P who : List.of(alice, login("Nobody", null))) {
            assertThat(call("GET", path, null, who.token()).status()).isEqualTo(403);
            assertThat(call("POST", path, b, who.token()).status()).isEqualTo(403);
            assertThat(call("GET", offers, null, who.token()).status()).isEqualTo(403);
        }
        P demo = new P(null, null, adminToken, "Demo");
        refused(demo, 404, "Goal not found", "GET", path, null);
        refused(demo, 404, "Goal not found", "POST", path, b);
        assertThat(call("GET", offers, null, demo.token()).status()).isIn(403, 404);
        assertThat(req(lena, 200, "GET", offers, null).size()).as("a typed-in KPI has no other target").isZero();
    }
}
