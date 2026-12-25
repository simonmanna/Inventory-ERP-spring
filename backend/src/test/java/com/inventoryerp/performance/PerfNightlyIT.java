package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The nightly run (OPS-1) of one company. */
class PerfNightlyIT extends PerfTestSupport {

    long values(String goalId) {
        return jdbc.sql("SELECT count(*) FROM \"PerfGoalValue\" WHERE \"goalId\" = ?").param(goalId).query(Long.class)
                .single();
    }

    @Test
    @DisplayName("OPS-1, EVA-1: calculates up to yesterday, moves ended periods to Review, and a second run adds nothing")
    void calculatesUpToYesterday() {
        String units = kpi("Units", "sum", "number");
        LocalDate month = today.minusMonths(1).withDayOfMonth(1);
        JsonNode ended = active("month", month, List.of(goal(units, 100)));
        JsonNode open = active("year", today, List.of(goal(units, 365)));
        enter(alice, goalId(ended, 0), month.plusDays(2), 60);
        enter(alice, goalId(open, 0), today, 7);
        num(card(lena, open.get("id").asString()).get("goals").get(0).get("actual"), "7"); // today included (OPS-2)

        // as if both were last calculated before the company's midnight
        jdbc.sql("UPDATE \"PerfScorecard\" SET \"figuresAt\" = \"figuresAt\" - interval '2 days' WHERE id IN (?, ?)")
                .params(ended.get("id").asString(), open.get("id").asString()).update();
        assertThat(night()).isEqualTo(today.getDayOfYear() == 1 ? 1 : 2);
        JsonNode review = card(lena, ended.get("id").asString());
        assertThat(review.get("status").asString()).isEqualTo("review");
        num(review.get("overall"), "60.0");
        assertThat(review.get("figuresTo").asString()).isEqualTo(month.plusMonths(1).minusDays(1).toString());
        assertThat(card(lena, open.get("id").asString()).get("status").asString()).isEqualTo("active");

        long before = values(goalId(ended, 0));
        assertThat(night()).as("everything was calculated since midnight").isZero();
        assertThat(values(goalId(ended, 0))).isEqualTo(before);
        // a forced second calculation of the same day replaces the value of that day
        req(lena, 200, "POST", CARDS + "/" + ended.get("id").asString() + "/refresh", null);
        assertThat(values(goalId(ended, 0))).isEqualTo(before);
    }

    @Test
    @DisplayName("CAL-9, CAL-10: progress against what is expected by now")
    void progress() {
        String units = kpi("Units", "sum", "number");
        LocalDate start = today.withDayOfYear(1);
        long days = start.lengthOfYear();
        long done = today.getDayOfYear() - 1;
        JsonNode card = active(brian, "year", today, List.of(goal(units, days * 10)));
        JsonNode goal = enter(brian, goalId(card, 0), today, done * 10 + done).get("goal");
        if (done * 10 < days) {
            assertThat(goal.get("progress").asString()).isEqualTo("too_early");
            return;
        }
        num(goal.get("expected"), String.valueOf(done * 10));
        num(goal.get("expectedVariance"), String.valueOf(done));
        assertThat(goal.get("progress").asString()).isEqualTo("ahead"); // 110 % of what is expected
    }
}
