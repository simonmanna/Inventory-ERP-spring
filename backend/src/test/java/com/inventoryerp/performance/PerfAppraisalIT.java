package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Closed scorecards as the goal score of an HR appraisal (docs/spec/performance.md section 14). */
class PerfAppraisalIT extends PerfTestSupport {

    static final String CYCLES = "/hr/talent/cycles";
    static final String APPRAISALS = "/hr/talent/appraisals/";

    String units;
    String teamwork;
    /** The first of three months that are over. */
    LocalDate first;
    LocalDate last;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        teamwork = req(boss, 201, "POST", "/hr/talent/competencies", body("code", "TW" + sfx(), "name", "Teamwork")).get("id")
                .asString();
        first = today.minusMonths(3).withDayOfMonth(1);
        last = first.plusMonths(3).minusDays(1);
    }

    String cycle(Object... more) {
        Map<String, Object> b = body("name", "Review " + sfx(), "periodStart", first.toString(), "periodEnd", last.toString(),
                "goalWeightPct", 60, "competencyIds", List.of(teamwork), "departmentId", sales, "peerReview", true);
        b.putAll(body(more));
        return req(boss, 201, "POST", CYCLES, b).get("id").asString();
    }

    String appraisal(String cycle, P employee, String reviewerType) {
        return req(boss, 200, "GET", CYCLES + "/" + cycle, null).get("appraisals").valueStream().filter(a -> employee
                .employeeId().equals(a.get("employeeId").asString()) && reviewerType.equals(a.get("reviewerType").asString()))
                .findFirst().orElseThrow().get("id").asString();
    }

    JsonNode read(String appraisal) {
        return req(boss, 200, "GET", APPRAISALS + appraisal, null);
    }

    static void decimal(JsonNode value, String expected) {
        assertThat(new BigDecimal(value.asString())).isEqualByComparingTo(expected);
    }

    @Test
    @DisplayName("HRA-2 to HRA-5: 92.2, 101.5 and 88.0 average 93.9, score 3, and with competencies of 4.00 give 3.40")
    void fromClosedScorecards() {
        P carl = person("Carl", sales, lena, staffRole);
        closed(carl, units, first, 922);
        closed(carl, units, first.plusMonths(1), 1015);
        // months beside the cycle do not count
        closed(carl, units, first.minusMonths(1), 10);

        String id = cycle("goalScoreSource", "performance", "goalPeriodType", "month");
        JsonNode launched = req(boss, 201, "POST", CYCLES + "/" + id + "/launch", null);
        assertThat(launched.get("goalScoreSource").asString()).isEqualTo("performance");
        String mine = appraisal(id, carl, "MANAGER");
        JsonNode p = read(mine).get("performance");
        assertThat(p.get("periods").asInt()).isEqualTo(3);
        assertThat(p.get("scorecards").size()).as("2 of 3 are closed").isEqualTo(2);
        decimal(p.get("average"), "96.9"); // (92.2 + 101.5) / 2 = 96.85

        JsonNode third = closed(carl, units, last, 880);
        p = read(mine).get("performance");
        assertThat(p.get("scorecards").valueStream().map(c -> new BigDecimal(c.get("overall").asString()).stripTrailingZeros()
                .toPlainString()).toList()).containsExactly("92.2", "101.5", "88");
        decimal(p.get("average"), "93.9");
        assertThat(p.get("rating").asString()).isEqualTo("Below target");
        assertThat(p.get("score").asInt()).isEqualTo(3);

        // a score typed by hand is refused, a colleague asked as a peer does not see the results
        String goal = req(boss, 201, "POST", "/hr/talent/goals", body("cycleId", id, "employeeId", carl.employeeId(), "title",
                "Old goal", "weight", 100)).get("id").asString();
        refused(boss, 400, "The goal score comes from the closed scorecards. Reload the appraisal", "POST", APPRAISALS + mine
                + "/submit", body("goalScores", Map.of(goal, 5), "competencyScores", Map.of(teamwork, 4)));
        String peer = req(boss, 201, "POST", CYCLES + "/" + id + "/peers", body("employeeId", carl.employeeId(), "reviewerId",
                brian.employeeId())).get("id").asString();
        assertThat(req(brian, 200, "GET", "/hr/me/appraisals/" + peer, null).get("performance").isNull()).isTrue();

        JsonNode done = req(lena, 201, "POST", "/hr/me/appraisals/" + mine + "/submit", body("goalScores", Map.of(),
                "competencyScores", Map.of(teamwork, 4), "comments", "Solid"));
        decimal(done.get("goalScore"), "3");
        decimal(done.get("overallScore"), "3.40");

        // the appraisal keeps its score when a scorecard is opened again, and says so
        String reopened = CARDS + "/" + third.get("id").asString();
        req(boss, 200, "POST", reopened + "/reopen", body("version", third.get("version").asInt(), "reason", "Wrong list"));
        JsonNode later = read(mine);
        decimal(later.get("overallScore"), "3.40");
        decimal(later.get("performance").get("average"), "93.9");
        assertThat(later.get("performance").get("scorecards").size()).isEqualTo(3);
        assertThat(later.get("performance").get("reopened").size()).isEqualTo(1);
        assertThat(later.get("performance").get("reopened").get(0).get("startDate").asString()).isEqualTo(last
                .withDayOfMonth(1).toString());
        JsonNode closed = req(boss, 201, "POST", CYCLES + "/" + id + "/close", null);
        assertThat(closed.get("finalized").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("HRA-4: without a closed scorecard, or with the module switched off, the reviewer scores the goals")
    void byHand() {
        P dora = person("Dora", sales, lena, staffRole);
        String id = cycle("goalScoreSource", "performance", "goalPeriodType", "quarter");
        String goal = req(boss, 201, "POST", "/hr/talent/goals", body("cycleId", id, "employeeId", dora.employeeId(), "title",
                "Sales", "weight", 100)).get("id").asString();
        req(boss, 201, "POST", CYCLES + "/" + id + "/launch", null);
        String hers = appraisal(id, dora, "MANAGER");
        JsonNode p = read(hers).get("performance");
        assertThat(p.get("available").asBoolean()).isTrue();
        assertThat(p.get("scorecards").size()).isZero();
        assertThat(p.get("score").isNull()).isTrue();
        JsonNode done = req(boss, 201, "POST", APPRAISALS + hers + "/submit", body("goalScores", Map.of(goal, 5),
                "competencyScores", Map.of(teamwork, 4)));
        decimal(done.get("goalScore"), "5");
        decimal(done.get("overallScore"), "4.60");

        P emil = person("Emil", sales, lena, staffRole);
        closed(emil, units, first, 1000);
        String monthly = cycle("goalScoreSource", "performance", "goalPeriodType", "month");
        req(boss, 201, "POST", CYCLES + "/" + monthly + "/launch", null);
        String his = appraisal(monthly, emil, "MANAGER");
        assertThat(read(his).get("performance").get("score").asInt()).isEqualTo(4);
        try {
            req(boss, 200, "PATCH", "/feature-flags/modules/performance/disable", null);
            JsonNode off = read(his).get("performance");
            assertThat(off.get("available").asBoolean()).isFalse();
            assertThat(off.get("score").isNull()).isTrue();
            refused(boss, 400, "Performance & Goals is switched off, so no scorecards can be used", "POST", CYCLES, body("name",
                    "Off", "periodStart", first.toString(), "periodEnd", last.toString(), "goalScoreSource", "performance",
                    "goalPeriodType", "month"));
            req(boss, 201, "POST", APPRAISALS + his + "/submit", body("competencyScores", Map.of(teamwork, 2)));
        } finally {
            req(boss, 201, "POST", "/feature-flags/modules/performance/enable", null);
        }
    }

    @Test
    @DisplayName("HRA-1: a cycle scored by the manager is as it was before, and only a draft changes who scores")
    void byManager() {
        P finn = person("Finn", sales, lena, staffRole);
        closed(finn, units, first, 500);
        String id = cycle();
        JsonNode plain = req(boss, 200, "GET", CYCLES + "/" + id, null);
        assertThat(plain.get("goalScoreSource").asString()).isEqualTo("manager");
        assertThat(plain.get("goalPeriodType").isNull()).isTrue();
        String g1 = req(boss, 201, "POST", "/hr/talent/goals", body("cycleId", id, "employeeId", finn.employeeId(), "title",
                "Sales", "weight", 70)).get("id").asString();
        String g2 = req(boss, 201, "POST", "/hr/talent/goals", body("cycleId", id, "employeeId", finn.employeeId(), "title",
                "Quality", "weight", 30)).get("id").asString();

        // performance needs the kind of scorecards; back to the manager forgets it
        assertThat(call("PATCH", CYCLES + "/" + id, body("goalScoreSource", "performance"), boss.token()).status())
                .isEqualTo(400);
        assertThat(call("PATCH", CYCLES + "/" + id, body("goalScoreSource", "someone"), boss.token()).status()).isEqualTo(400);
        JsonNode set = req(boss, 200, "PATCH", CYCLES + "/" + id, body("goalScoreSource", "performance", "goalPeriodType",
                "month"));
        assertThat(set.get("goalPeriodType").asString()).isEqualTo("month");
        assertThat(req(boss, 200, "PATCH", CYCLES + "/" + id, body("goalScoreSource", "manager")).get("goalPeriodType")
                .isNull()).isTrue();

        req(boss, 201, "POST", CYCLES + "/" + id + "/launch", null);
        refused(boss, 400, "Only a draft cycle can be edited", "PATCH", CYCLES + "/" + id, body("goalScoreSource",
                "performance", "goalPeriodType", "month"));
        String his = appraisal(id, finn, "MANAGER");
        assertThat(read(his).get("performance").isNull()).isTrue();
        // goals (4 × 70 + 5 × 30) / 100 = 4.3; overall 0.6 × 4.3 + 0.4 × 3 = 3.78, as in HrPeopleOpsIT
        JsonNode done = req(boss, 201, "POST", APPRAISALS + his + "/submit", body("goalScores", Map.of(g1, 4, g2, 5),
                "competencyScores", Map.of(teamwork, 3)));
        decimal(done.get("goalScore"), "4.3");
        decimal(done.get("overallScore"), "3.78");
    }
}
