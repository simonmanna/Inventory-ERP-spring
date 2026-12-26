package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/** What a company starts with and may change: KPI library, rating bands, settings, approval grid, module switch. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PerfSetupIT extends PerfTestSupport {

    @Test
    @Order(1)
    @DisplayName("a company starts with the automatic KPIs, five bands and an approval rule for every level")
    void startsWithDefaults() {
        // two first users at the same moment write it once
        assertThat(atOnce(4, i -> call("GET", "/performance/kpis?pageSize=200", null, boss.token())).stream()
                .map(Res::status).toList()).containsOnly(200);
        JsonNode kpis = req(boss, 200, "GET", "/performance/kpis?pageSize=200", null).get("data");
        assertThat(texts(kpis, "sourceKey")).doesNotHaveDuplicates().contains("sales.net_sales", "sales.units_sold",
                "sales.gross_profit", "sales.confirmed_orders", "sales.new_customers", "sales.cash_collected",
                "finance.revenue", "finance.expenses", "finance.net_profit", "finance.budget_variance",
                "finance.budget_used", "finance.department_spending", "finance.overdue_debt");
        assertThat(texts(kpis, "code")).doesNotHaveDuplicates();
        JsonNode bands = req(boss, 200, "GET", "/performance/rating-bands", null);
        assertThat(texts(bands, "name")).containsExactly("Exceeded", "On target", "Below target", "Well below", "Poor");
        JsonNode grid = req(boss, 200, "GET", "/performance/approval-setup", null);
        assertThat(grid.get("cells").size()).isEqualTo(12);
        grid.get("cells").forEach(c -> {
            boolean people = List.of("employee", "team").contains(c.get("level").asString());
            assertThat(c.get("steps").size()).as(c.toString()).isEqualTo(1);
            assertThat(c.get("steps").get(0).get("approver").asString()).as("APR-2, APR-13")
                    .isEqualTo(people ? "department_manager" : "permission");
            assertThat(c.get("problem").isNull()).isTrue();
        });
        assertThat(grid.get("approvers").size()).as("only the administrator holds the permission").isEqualTo(1);
        assertThat(grid.get("approvers").get(0).get("id").asString()).isEqualTo(boss.userId());
        assertThat(grid.get("approvers").get(0).get("own").asBoolean()).isTrue();
        assertThat(grid.get("missing").get("employeesWithoutLineManager").asInt()).isEqualTo(1); // Grace
        assertThat(jdbc.sql("SELECT count(*) FROM \"ApprovalWorkflow\" WHERE \"organizationId\" = ? AND \"entityType\" LIKE"
                + " 'performance%'").param(otherOrg).query(Long.class).single()).isEqualTo(12);
    }

    @Test
    @Order(2)
    @DisplayName("KPI-4, KPI-6: an automatic KPI keeps its definition, a used one its method, unit and direction")
    void library() {
        JsonNode sales = automatic("sales.net_sales");
        Map<String, Object> form = form(sales);
        JsonNode renamed = req(boss, 200, "PATCH", "/performance/kpis/" + sales.get("id").asString(), with(form, "name",
                "Turnover", "defaultTarget", 50000, "aheadLimit", 120, "ownerId", grace.employeeId()));
        assertThat(renamed.get("name").asString()).isEqualTo("Turnover");
        num(renamed.get("defaultTarget"), "50000");
        assertThat(renamed.get("owner").get("name").asString()).isEqualTo("Grace T");
        refused(boss, 400, "Method, unit, direction, shortest period and area of an automatic KPI come from its source",
                "PATCH", "/performance/kpis/" + sales.get("id").asString(), with(form, "unit", "number"));
        refused(boss, 400, "The limits must go down: ahead, on track, at risk", "PATCH", "/performance/kpis/"
                + sales.get("id").asString(), with(form, "onTrackLimit", 60));

        String visits = kpi("Visits", "sum", "other", "unitLabel", "visits");
        JsonNode v = req(boss, 200, "GET", "/performance/kpis/" + visits, null);
        refused(boss, 409, "Another KPI already has this code", "POST", "/performance/kpis", body("name", "Second",
                "code", v.get("code").asString().toLowerCase(), "area", "Sales", "method", "sum", "unit", "number"));
        refused(boss, 400, "Type the unit, for example visits", "POST", "/performance/kpis", body("name", "No unit",
                "area", "Sales", "method", "sum", "unit", "other"));
        req(boss, 200, "PATCH", "/performance/kpis/" + visits, with(form(v), "method", "count")); // not used yet

        LocalDate month = today.minusMonths(1);
        String id = draft(lena, "employee", alice.employeeId(), "month", month, List.of(goal(visits, 10))).get("id")
                .asString();
        JsonNode submitted = act(lena, id, "submit");
        refused(boss, 400, "This KPI is already used on a submitted scorecard, so its method, unit and direction cannot"
                + " change. Create a new KPI instead", "PATCH", "/performance/kpis/" + visits, with(form(v), "method", "sum"));
        // KPI-7: the goal keeps the name it was agreed under; switched off it stays on old scorecards only
        req(boss, 200, "PATCH", "/performance/kpis/" + visits, with(form(v), "method", "count", "name", "Calls", "isActive",
                false));
        assertThat(card(lena, id).get("goals").get(0).get("name").asString()).startsWith("Visits");
        Res off = call("POST", CARDS, body("level", "employee", "ownerId", brian.employeeId(), "periodType", "month",
                "date", month.toString(), "goals", List.of(goal(visits, 10))), lena.token());
        assertThat(off.status()).isEqualTo(400);
        assertThat(off.body().get("message").asString()).isEqualTo("Calls is switched off in the KPI library");
        assertThat(decide(samuel, submitted, "approved", null).status()).isEqualTo(201);

        assertThat(call("POST", "/performance/kpis", form(v), lena.token()).status()).as("needs performance:configure")
                .isEqualTo(403);
        Res unknown = call("POST", "/performance/kpis", body("name", "X", "area", "Sales", "method", "median", "unit",
                "number"), boss.token());
        assertThat(validationMessages(unknown)).containsExactly(
                "method must be one of the following values: sum, count, average, ratio, difference, closing");
    }

    static Map<String, Object> form(JsonNode kpi) {
        Map<String, Object> b = body();
        for (String k : List.of("code", "name", "description", "area", "method", "unit", "unitLabel", "minPeriod")) {
            b.put(k, kpi.get(k) == null || kpi.get(k).isNull() ? null : kpi.get(k).asString());
        }
        b.put("lowerIsBetter", kpi.get("lowerIsBetter").asBoolean());
        for (String k : List.of("aheadLimit", "onTrackLimit", "atRiskLimit")) {
            b.put(k, kpi.get(k).decimalValue());
        }
        b.put("isActive", kpi.get("isActive").asBoolean());
        return b;
    }

    static Map<String, Object> with(Map<String, Object> form, Object... changed) {
        Map<String, Object> b = body();
        b.putAll(form);
        b.putAll(body(changed));
        return b;
    }

    @Test
    @Order(3)
    @DisplayName("SEC-5: only somebody who may open the report puts an automatic KPI on a scorecard")
    void reportPermission() {
        String net = automatic("sales.net_sales").get("id").asString();
        LocalDate month = today.minusMonths(2);
        Res refused = call("POST", CARDS, body("level", "employee", "ownerId", alice.employeeId(), "periodType", "month",
                "date", month.toString(), "goals", List.of(goal(net, 1000))), lena.token());
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body().get("message").asString()).startsWith("You may add Turnover only if you may open the"
                + " report");
        assertThat(find(req(lena, 200, "GET", "/performance/kpis?pageSize=200", null).get("data"), "id", net)
                .get("allowed").asBoolean()).isFalse();
        JsonNode byBoss = draft(boss, "employee", alice.employeeId(), "month", month, List.of(goal(net, 1000)));
        assertThat(byBoss.get("goals").get(0).get("automatic").asBoolean()).isTrue();
        assertThat(byBoss.get("goals").get(0).get("scope").asString()).isEqualTo("people");
        // once it is on the scorecard the manager may change the target without that permission
        req(lena, 200, "PATCH", CARDS + "/" + byBoss.get("id").asString(), body("version", byBoss.get("version").asInt(),
                "goals", List.of(goal(net, 2000, "id", goalId(byBoss, 0)))));
    }

    @Test
    @Order(4)
    @DisplayName("CAL-8, PER-2: rating bands and settings are checked, saved and recorded")
    void bandsAndSettings() {
        refused(boss, 400, "The lowest band must start at 0", "PUT", "/performance/rating-bands", body("bands", List.of(
                body("name", "Good", "lowerLimit", 50, "score", 2))));
        refused(boss, 400, "A higher band needs a higher score", "PUT", "/performance/rating-bands", body("bands", List.of(
                body("name", "Low", "lowerLimit", 0, "score", 3), body("name", "High", "lowerLimit", 100, "score", 2))));
        JsonNode saved = req(boss, 200, "PUT", "/performance/rating-bands", body("bands", List.of(
                body("name", "Not met", "lowerLimit", 0, "score", 1), body("name", "Met", "lowerLimit", 99.5, "score", 4))));
        assertThat(texts(saved, "name")).containsExactly("Met", "Not met");

        JsonNode s = req(boss, 200, "GET", "/performance/settings", null);
        assertThat(s.get("firstWeekday").asInt()).isEqualTo(1);
        assertThat(validationMessages(call("PUT", "/performance/settings", PerfScorecardIT.settings(s, "firstWeekday", 8),
                boss.token()))).containsExactly("firstWeekday must be between 1 and 7");
        req(boss, 200, "PUT", "/performance/settings", PerfScorecardIT.settings(s, "firstWeekday", 7));
        LocalDate sunday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY));
        JsonNode week = req(lena, 200, "GET", "/performance/period?periodType=week", null);
        assertThat(week.get("start").asString()).isEqualTo(sunday.toString());
        assertThat(week.get("end").asString()).isEqualTo(sunday.plusDays(6).toString());
        assertThat(call("PUT", "/performance/settings", PerfScorecardIT.settings(s), samuel.token()).status()).isEqualTo(403);
        assertThat(call("GET", "/performance/settings", null, samuel.token()).status()).isEqualTo(403);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity IN"
                + " ('PerfSettings', 'PerfRatingBand')").param(otherOrg).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    @Order(5)
    @DisplayName("APR-12: changing who approves needs approvals:manage too; the grid writes ordinary approval rules")
    void grid() {
        Map<String, Object> change = body("cells", List.of(cell("team", TARGETS, "approver", "user", "userIds",
                List.of(samuel.userId()))));
        P configurer = login("Con", role("Configurer", "performance:configure"));
        assertThat(call("PUT", "/performance/approval-setup", change, configurer.token()).status()).isEqualTo(403);
        req(configurer, 200, "GET", "/performance/approval-setup", null);
        JsonNode grid = req(boss, 200, "PUT", "/performance/approval-setup", change);
        JsonNode cell = grid.get("cells").valueStream().filter(c -> "team".equals(c.get("level").asString())
                && TARGETS.equals(c.get("entityType").asString())).findFirst().orElseThrow();
        assertThat(cell.get("steps").get(0).get("userIds").get(0).asString()).isEqualTo(samuel.userId());
        // the same rule on the Approval Workflows screen
        JsonNode rule = req(boss, 200, "GET", "/approval-workflows/" + cell.get("workflowId").asString(), null);
        assertThat(rule.get("entityType").asString()).isEqualTo(TARGETS);
        // two steps in order
        JsonNode two = req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(body("level", "team",
                "entityType", TARGETS, "steps", List.of(body("approver", "department_manager"), body("approver", "user",
                        "userIds", List.of(grace.userId())))))));
        assertThat(two.get("held").asInt()).isZero();
        String id = draft(lena, "team", field, "month", today.minusMonths(1), List.of(goal(kpi("Units", "sum", "number"),
                5))).get("id").asString();
        JsonNode card = act(lena, id, "submit");
        assertThat(decide(grace, card, "approved", null).status()).as("the second step comes second").isEqualTo(400);
        assertThat(decide(samuel, card, "approved", null).status()).isEqualTo(201);
        assertThat(card(lena, id).get("status").asString()).isEqualTo("submitted");
        assertThat(approve(grace, id).get("status").asString()).isEqualTo("active");
        assertThat(card(lena, id).get("approvals").get(0).get("decisions").size()).isEqualTo(2);

        // emptied, and back to the holders of the permission
        JsonNode empty = req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(cell("company", TARGETS))));
        assertThat(of(empty, "company").get("problem").asString()).isEqualTo("to_be_chosen");
        JsonNode back = req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(cell("company", TARGETS,
                "approver", "permission"))));
        assertThat(of(back, "company").get("problem").isNull()).isTrue();
        assertThat(texts(of(back, "company").get("steps"), "approver")).containsExactly("permission");
        JsonNode company = req(boss, 200, "GET", "/approval-workflows/" + of(back, "company").get("workflowId").asString(),
                null);
        assertThat(company.get("steps").get(0).get("approverPermissions").get(0).asString()).isEqualTo("performance:approve");
    }

    /** The cell of a level for targets. */
    static JsonNode of(JsonNode grid, String level) {
        return grid.get("cells").valueStream().filter(c -> level.equals(c.get("level").asString())
                && TARGETS.equals(c.get("entityType").asString())).findFirst().orElseThrow();
    }

    @Test
    @Order(6)
    @DisplayName("SEC-8: switched off for the company the routes are refused and the data is kept")
    void switchedOff() {
        int before = req(boss, 200, "GET", CARDS + "?pageSize=1", null).get("meta").get("total").asInt();
        assertThat(before).isPositive();
        req(boss, 200, "PATCH", "/feature-flags/modules/performance/disable", null);
        refused(boss, 403, "Module 'performance' is not enabled for this organization", "GET", CARDS, null);
        refused(lena, 403, "Module 'performance' is not enabled for this organization", "GET", CARDS + "/x", null);
        req(boss, 200, "GET", "/hr/teams", null); // HR itself stays on
        req(boss, 201, "POST", "/feature-flags/modules/performance/enable", null);
        assertThat(req(boss, 200, "GET", CARDS + "?pageSize=1", null).get("meta").get("total").asInt()).isEqualTo(before);
    }
}
