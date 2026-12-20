package com.inventoryerp.hr;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S048 amendment of 2026-12-19: an appraisal scores the goals of its own employee in its own review cycle and the
 * competencies of that cycle, nothing else. A refused submission changes no score at all.
 */
class HrAppraisalOwnershipIT extends ApiTestSupport {

    /** A department with a manager and two reports in one launched review cycle. */
    record Cycle(String id, String department, String competency, String manager, String anna, String ben) {}

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    String employee(String name, Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("firstName", name + sfx()));
        body.putAll(extra);
        return ok(201, "POST", "/hr/employees", body).get("id").asString();
    }

    Cycle cycle() {
        String s = sfx();
        String dept = ok(201, "POST", "/hr/departments", Map.of("code", "AO" + s, "name", "Appraisal " + s)).get("id")
                .asString();
        String manager = employee("Manager", Map.of("departmentId", dept));
        String anna = employee("Anna", Map.of("departmentId", dept, "supervisorId", manager));
        String ben = employee("Ben", Map.of("departmentId", dept, "supervisorId", manager));
        String competency = competency();
        String id = ok(201, "POST", "/hr/talent/cycles", Map.of("name", "Own " + s, "periodStart", "2026-01-01",
                "periodEnd", "2026-06-30", "goalWeightPct", 60, "competencyIds", List.of(competency), "departmentId",
                dept)).get("id").asString();
        return new Cycle(id, dept, competency, manager, anna, ben);
    }

    String competency() {
        return ok(201, "POST", "/hr/talent/competencies", Map.of("code", "AO" + sfx(), "name", "Teamwork")).get("id")
                .asString();
    }

    String goal(String cycle, String employee, int weight) {
        return ok(201, "POST", "/hr/talent/goals", Map.of("cycleId", cycle, "employeeId", employee, "title",
                "Goal " + sfx(), "weight", weight)).get("id").asString();
    }

    void launch(Cycle c) {
        ok(201, "POST", "/hr/talent/cycles/" + c.id() + "/launch", null);
    }

    String managerAppraisal(Cycle c, String employee) {
        for (JsonNode a : ok(200, "GET", "/hr/talent/cycles/" + c.id(), null).get("appraisals")) {
            if (employee.equals(a.get("employeeId").asString()) && "MANAGER".equals(a.get("reviewerType").asString())) {
                return a.get("id").asString();
            }
        }
        throw new AssertionError("no manager appraisal");
    }

    /** The stored score of a goal, read through the API; {@code null} when it has none. */
    BigDecimal score(String cycle, String goal) {
        for (JsonNode g : ok(200, "GET", "/hr/talent/goals?cycleId=" + cycle, null).get("rows")) {
            if (goal.equals(g.get("id").asString())) {
                return g.hasNonNull("score") ? new BigDecimal(g.get("score").asString()) : null;
            }
        }
        throw new AssertionError("goal " + goal + " not listed");
    }

    void refused(Res r, int status, String message) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").asString()).isEqualTo(message);
    }

    static Map<String, Object> scores(Object... goalAndScore) {
        Map<String, Object> goals = new LinkedHashMap<>();
        for (int i = 0; i < goalAndScore.length; i += 2) {
            goals.put((String) goalAndScore[i], goalAndScore[i + 1]);
        }
        return new LinkedHashMap<>(Map.of("goalScores", goals));
    }

    @Test
    @DisplayName("HR: goals of a colleague or of another cycle are refused and nothing is written")
    void otherGoals() {
        Cycle c = cycle();
        Cycle other = cycle();
        String mine = goal(c.id(), c.anna(), 100);
        String colleague = goal(c.id(), c.ben(), 100);
        String otherCycle = goal(other.id(), c.anna(), 100);
        launch(c);
        String appraisal = managerAppraisal(c, c.anna());

        for (String foreign : List.of(colleague, otherCycle, UUID.randomUUID().toString())) {
            refused(as("POST", "/hr/talent/appraisals/" + appraisal + "/submit", scores(mine, 4, foreign, 1)), 400,
                    "Scores can only be given for the goals of this appraisal");
        }
        assertThat(score(c.id(), mine)).isNull();
        assertThat(score(c.id(), colleague)).isNull();
        assertThat(score(other.id(), otherCycle)).isNull();
        assertThat(ok(200, "GET", "/hr/talent/appraisals/" + appraisal, null).get("status").asString())
                .isEqualTo("PENDING");

        ok(201, "POST", "/hr/talent/appraisals/" + appraisal + "/submit", scores(mine, 4));
        assertThat(score(c.id(), mine)).isEqualByComparingTo("4");
        assertThat(score(c.id(), colleague)).isNull();
    }

    @Test
    @DisplayName("self-service: a reviewer can only score the goals of the employee under review")
    void reviewer() {
        Cycle c = cycle();
        String mine = goal(c.id(), c.anna(), 100);
        String colleague = goal(c.id(), c.ben(), 100);
        launch(c);
        String appraisal = managerAppraisal(c, c.anna());
        String token = signIn(c.manager());

        refused(call("POST", "/hr/me/appraisals/" + appraisal + "/submit", scores(mine, 5, colleague, 1), token), 400,
                "Scores can only be given for the goals of this appraisal");
        assertThat(score(c.id(), mine)).isNull();
        assertThat(score(c.id(), colleague)).isNull();

        assertThat(call("POST", "/hr/me/appraisals/" + appraisal + "/submit", scores(mine, 5), token).status())
                .isEqualTo(201);
        assertThat(score(c.id(), mine)).isEqualByComparingTo("5");

        refused(call("POST", "/hr/me/appraisals/" + appraisal + "/submit", scores(mine, 1), signIn(c.ben())), 403,
                "This appraisal is not yours to submit");
        assertThat(score(c.id(), mine)).isEqualByComparingTo("5");
    }

    /** Links a login without any permission to the employee and signs in. */
    String signIn(String employee) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "AO-" + role, new String[0]).update();
        String email = "appraisal-" + UUID.randomUUID() + "@demo.test";
        String user = createUser(demoOrg, email, "Review@12345", role);
        jdbc.sql("UPDATE \"HrEmployee\" SET \"userId\" = ? WHERE id = ?").params(user, employee).update();
        return login("DEMO", email, "Review@12345");
    }

    @Test
    @DisplayName("another company's goal is refused and keeps its score")
    void otherCompany() {
        Cycle c = cycle();
        String mine = goal(c.id(), c.anna(), 100);
        launch(c);
        String theirGoal = otherCompanyGoal();
        refused(as("POST", "/hr/talent/appraisals/" + managerAppraisal(c, c.anna()) + "/submit",
                scores(mine, 4, theirGoal, 1)), 400, "Scores can only be given for the goals of this appraisal");
        assertThat(score(c.id(), mine)).isNull();
        JsonNode theirs = call("GET", "/hr/talent/goals?cycleId=" + otherCycle, null, otherToken).body().get("rows");
        assertThat(theirs).hasSize(1);
        assertThat(theirs.get(0).hasNonNull("score")).isFalse();
    }

    String otherCycle;

    String otherCompanyGoal() {
        String employee = call("POST", "/hr/employees", Map.of("firstName", "Other" + sfx()), otherToken).body()
                .get("id").asString();
        otherCycle = call("POST", "/hr/talent/cycles", Map.of("name", "Other " + sfx(), "periodStart", "2026-01-01",
                "periodEnd", "2026-06-30"), otherToken).body().get("id").asString();
        return call("POST", "/hr/talent/goals", Map.of("cycleId", otherCycle, "employeeId", employee, "title", "Theirs",
                "weight", 100), otherToken).body().get("id").asString();
    }

    @Test
    @DisplayName("competencies outside the cycle are refused, they would move the average")
    void otherCompetencies() {
        Cycle c = cycle();
        String mine = goal(c.id(), c.anna(), 100);
        launch(c);
        String appraisal = managerAppraisal(c, c.anna());
        Map<String, Object> body = scores(mine, 4);
        body.put("competencyScores", Map.of(c.competency(), 2, competency(), 5));
        refused(as("POST", "/hr/talent/appraisals/" + appraisal + "/submit", body), 400,
                "Scores can only be given for the competencies of this review cycle");
        assertThat(score(c.id(), mine)).isNull();

        body.put("competencyScores", Map.of(c.competency(), 2));
        // 0.6 × 4 + 0.4 × 2
        assertThat(new BigDecimal(ok(201, "POST", "/hr/talent/appraisals/" + appraisal + "/submit", body)
                .get("overallScore").asString())).isEqualByComparingTo("3.2");
    }

    @Test
    @DisplayName("a goal cancelled after a draft was saved no longer counts and does not stop the submission")
    void cancelledAfterDraft() {
        Cycle c = cycle();
        String kept = goal(c.id(), c.anna(), 60);
        String cancelled = goal(c.id(), c.anna(), 40);
        launch(c);
        String appraisal = managerAppraisal(c, c.anna());
        Map<String, Object> draft = scores(kept, 4, cancelled, 1);
        draft.put("submit", false);
        ok(201, "POST", "/hr/talent/appraisals/" + appraisal + "/submit", draft);
        ok(200, "PATCH", "/hr/talent/goals/" + cancelled, Map.of("status", "CANCELLED"));

        // the screen sends the saved draft scores back together with the new ones
        JsonNode done = ok(201, "POST", "/hr/talent/appraisals/" + appraisal + "/submit",
                scores(kept, 5, cancelled, 1));
        assertThat(new BigDecimal(done.get("goalScore").asString())).isEqualByComparingTo("5");
        assertThat(done.get("goalScores").has(cancelled)).isFalse();
        assertThat(score(c.id(), kept)).isEqualByComparingTo("5");
        assertThat(score(c.id(), cancelled)).isNull();
    }

    @Test
    @DisplayName("goals and peer reviews only take employees of the company")
    void employeesOfTheCompany() {
        Cycle c = cycle();
        String stranger = call("POST", "/hr/employees", Map.of("firstName", "Stranger" + sfx()), otherToken).body()
                .get("id").asString();
        refused(as("POST", "/hr/talent/goals", Map.of("cycleId", c.id(), "employeeId", stranger, "title", "X",
                "weight", 10)), 404, "Employee not found");
        ok(200, "PATCH", "/hr/talent/cycles/" + c.id(), Map.of("peerReview", true));
        launch(c);
        refused(as("POST", "/hr/talent/cycles/" + c.id() + "/peers", Map.of("employeeId", c.anna(), "reviewerId",
                stranger)), 404, "Employee not found");
        ok(201, "POST", "/hr/talent/cycles/" + c.id() + "/peers", Map.of("employeeId", c.anna(), "reviewerId",
                c.ben()));
    }
}
