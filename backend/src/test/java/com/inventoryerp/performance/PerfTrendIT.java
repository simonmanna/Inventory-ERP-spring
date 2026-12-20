package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Trends over closed scorecards (docs/spec/performance.md section 12, TRD-4 to TRD-8): every figure equals the closed
 * scorecard it comes from, and nobody learns more than they could by opening the scorecards one by one.
 */
class PerfTrendIT extends PerfTestSupport {

    static final String TRENDS = "/performance/trends";

    /** The last complete month; {@code back(1)} is the one before it. */
    YearMonth last;
    String units;
    String visits;

    @BeforeAll
    void closedMonths() {
        last = YearMonth.from(today).minusMonths(1);
        units = kpi("Units", "sum", "number");
        visits = kpi("Visits", "sum", "number");
        // Alice: 78, 82, 80 and then 86 %; her first month has another reason
        closed(alice, units, back(3), 780, "Price or competition");
        closed(alice, units, back(2), 820, "Staffing");
        closed(alice, units, back(1), 800, "Staffing");
        closed(alice, units, back(0), 860, "Staffing");
        // Brian: a month is missing between the two
        closed(brian, visits, back(2), 900, "Price or competition");
        closed(brian, visits, back(0), 700, "Supplier delay");
    }

    LocalDate back(int months) {
        return last.minusMonths(months).atDay(1);
    }

    JsonNode trends(P who, String query) {
        return req(who, 200, "GET", TRENDS + "?periodType=month&periods=6" + query, null);
    }

    JsonNode ofOwner(P who, P owner) {
        return ofOwner(who, owner, "");
    }

    JsonNode ofOwner(P who, P owner, String query) {
        return req(who, 200, "GET", TRENDS + "/owner?level=employee&ownerId=" + owner.employeeId()
                + "&periodType=month&periods=6" + query, null);
    }

    static JsonNode row(JsonNode trends, P owner) {
        return trends.get("owners").valueStream().filter(r -> owner.employeeId().equals(r.get("owner").get("id").asString()))
                .findFirst().orElse(null);
    }

    /** "-" stands for a period without a closed scorecard. */
    static void results(JsonNode row, String... expected) {
        assertThat(row.get("results")).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            num(row.get("results").get(i), "-".equals(expected[i]) ? null : expected[i]);
        }
    }

    @Test
    @DisplayName("TRD-4 to TRD-6: the results of every period, improving by 6 points, four periods in a row under target")
    void overview() {
        JsonNode t = trends(samuel, "");
        assertThat(t.get("periods")).hasSize(4); // of the six asked for, two are before the first closed scorecard (B43)
        assertThat(t.get("periods").get(3).get("startDate").asString()).isEqualTo(last.atDay(1).toString());
        assertThat(t.get("periods").get(3).get("endDate").asString()).isEqualTo(last.atEndOfMonth().toString());
        num(t.get("rules").get("underPeriods"), "3");
        num(t.get("rules").get("points"), "5");

        JsonNode a = row(t, alice);
        results(a, "78", "82", "80", "86");
        JsonNode trend = a.get("trend");
        num(trend.get("latest"), "86");
        num(trend.get("before"), "80");
        num(trend.get("change"), "6");
        assertThat(trend.get("direction").asString()).isEqualTo("improving");
        num(trend.get("under"), "4");
        assertThat(trend.get("consistentlyUnder").asBoolean()).isTrue();
        assertThat(a.get("rating").asString()).isEqualTo("Below target");

        JsonNode b = row(t, brian);
        results(b, "-", "90", "-", "70");
        assertThat(b.get("trend").get("direction").isNull()).isTrue(); // the month between them is missing
        num(b.get("trend").get("under"), "1");
        assertThat(b.get("trend").get("consistentlyUnder").asBoolean()).isFalse();

        // the gate: what the page says is what the closed scorecards say
        for (P owner : List.of(alice, brian)) {
            JsonNode detail = ofOwner(samuel, owner);
            int before = 4 - detail.get("periods").size(); // Brian's own page begins with his first result
            assertThat(before).isEqualTo(owner == alice ? 0 : 1);
            for (int i = before; i < 4; i++) {
                JsonNode result = detail.get("results").get(i - before);
                JsonNode shown = row(t, owner).get("results").get(i);
                if (result.isNull()) {
                    assertThat(shown.isNull()).isTrue();
                    continue;
                }
                JsonNode card = card(samuel, result.get("scorecardId").asString());
                assertThat(card.get("status").asString()).isEqualTo("closed");
                assertThat(card.get("startDate").asString()).isEqualTo(t.get("periods").get(i).get("startDate").asString());
                num(shown, card.get("overall").decimalValue().toPlainString());
                num(result.get("overall"), card.get("overall").decimalValue().toPlainString());
                assertThat(result.get("rating").asString()).isEqualTo(card.get("rating").asString());
                JsonNode goal = card.get("goals").get(0);
                JsonNode point = detail.get("kpis").get(0).get("points").get(i - before);
                for (String figure : List.of("target", "actual", "achievement", "weight")) {
                    num(point.get(figure), goal.get(figure).decimalValue().toPlainString());
                }
            }
        }
    }

    @Test
    @DisplayName("the newest period can be chosen; a month that is not over is never the newest by itself")
    void otherPeriods() {
        // the team of Alice and Brian: somebody with older results would let the trend begin earlier
        JsonNode earlier = trends(samuel, "&teamId=" + field + "&date=" + back(1).plusDays(9));
        assertThat(earlier.get("periods")).hasSize(3);
        assertThat(earlier.get("periods").get(2).get("startDate").asString()).isEqualTo(back(1).toString());
        results(row(earlier, alice), "78", "82", "80");
        // 78 and 82 are only two earlier results
        assertThat(row(earlier, alice).get("trend").get("direction").isNull()).isTrue();
        assertThat(row(earlier, alice).get("trend").get("consistentlyUnder").asBoolean()).isTrue();
        // twelve months unless asked otherwise: first with the oldest result in them, then without it
        for (int months : List.of(8, 9)) {
            assertThat(req(samuel, 200, "GET", TRENDS + "?date=" + back(-months), null).get("periods")).hasSize(12);
        }
        JsonNode quarters = req(samuel, 200, "GET", TRENDS + "?periodType=quarter", null);
        assertThat(quarters.get("owners")).isEmpty();
        assertThat(quarters.get("periods")).hasSize(1); // the newest one stays, to go on from
        Res few = call("GET", TRENDS + "?periods=3", null, samuel.token());
        assertThat(few.status()).isEqualTo(400);
        assertThat(few.body().get("message").toString()).contains("periods");
    }

    @Test
    @DisplayName("TRD-8: reasons are ranked by how often they were given, per period, level, department, team and KPI")
    void reasons() {
        JsonNode t = trends(samuel, "");
        num(t.get("missed"), "6");
        assertThat(texts(t.get("reasons"), "name")).containsExactly("Staffing", "Price or competition", "Supplier delay");
        JsonNode staffing = t.get("reasons").get(0);
        num(staffing.get("count"), "3");
        assertThat(staffing.get("byPeriod").valueStream().map(JsonNode::asInt).toList()).containsExactly(0, 1, 1, 1);
        JsonNode price = t.get("reasons").get(1);
        num(price.get("count"), "2");
        assertThat(price.get("kpis")).hasSize(2);
        assertThat(t.get("kpis").valueStream().map(k -> k.get("id").asString() + " " + k.get("count").asInt()).toList())
                .containsExactly(units + " 4", visits + " 2");

        JsonNode ofVisits = trends(samuel, "&kpiId=" + visits);
        num(ofVisits.get("missed"), "2");
        assertThat(texts(ofVisits.get("reasons"), "name")).containsExactly("Price or competition", "Supplier delay");
        assertThat(ofVisits.get("kpis")).hasSize(2); // still everything there is to choose from

        assertThat(trends(samuel, "&level=employee&departmentId=" + sales).get("owners")).hasSize(2);
        assertThat(trends(samuel, "&teamId=" + field).get("owners")).hasSize(2);
        for (String other : List.of("&level=team", "&departmentId=" + finance, "&teamId=" + sales)) {
            JsonNode none = trends(samuel, other);
            assertThat(none.get("owners")).as(other).isEmpty();
            assertThat(none.get("reasons")).as(other).isEmpty();
            assertThat(texts(none.get("departments"), "name")).as(other).containsExactly("Sales"); // still to choose from
        }
    }

    @Test
    @DisplayName("SEC-2, SEC-3: employees find their own results only, another company finds nothing")
    void access() {
        JsonNode own = trends(alice, "");
        assertThat(own.get("owners")).hasSize(1);
        results(row(own, alice), "78", "82", "80", "86");
        num(own.get("missed"), "4");
        assertThat(texts(own.get("reasons"), "name")).containsExactly("Staffing", "Price or competition");
        assertThat(ofOwner(alice, alice).get("kpis")).hasSize(1);
        for (P other : List.of(alice, login("Dora", staffRole))) {
            refused(other, 404, "There is no scorecard of this owner that you can open", "GET", TRENDS
                    + "/owner?level=employee&ownerId=" + brian.employeeId(), null);
        }
        refused(alice, 404, "There is no scorecard of this owner that you can open", "GET", TRENDS + "/owner?level=company",
                null);
        Res demo = call("GET", TRENDS + "/owner?level=employee&ownerId=" + alice.employeeId(), null, adminToken);
        assertThat(demo.status()).isEqualTo(404);
        JsonNode theirs = call("GET", TRENDS + "?periods=6", null, adminToken).body();
        assertThat(theirs.toString()).doesNotContain(alice.employeeId(), alice.name());
    }

    @Test
    @DisplayName("TRD-7: a KPI with other filters is another line")
    void sameKpiOnly() {
        JsonNode before = ofOwner(lena, alice);
        assertThat(before.get("owner").get("name").asString()).isEqualTo(alice.name());
        assertThat(before.get("kpis")).hasSize(1);
        JsonNode line = before.get("kpis").get(0);
        assertThat(line.get("trend").get("direction").asString()).isEqualTo("improving");
        assertThat(line.get("points")).hasSize(4);
        num(line.get("points").get(3).get("actual"), "860");
        num(line.get("points").get(3).get("target"), "1000");

        // the oldest month measured one branch only
        String goal = card(lena, before.get("results").get(0).get("scorecardId").asString()).get("goals").get(0).get("id")
                .asString();
        jdbc.sql("UPDATE \"PerfGoal\" SET filters = '{\"branch\": \"b1\"}', \"filterNames\" = '{\"branch\": \"Shop\"}' WHERE id"
                + " = ?").param(goal).update();
        try {
            JsonNode kpis = ofOwner(lena, alice).get("kpis");
            assertThat(kpis).hasSize(2);
            num(kpis.get(0).get("points").get(3).get("achievement"), "86");
            assertThat(kpis.get(0).get("points").get(0).isNull()).isTrue();
            assertThat(kpis.get(0).get("trend").get("direction").isNull()).isTrue(); // only two comparable months before
            num(kpis.get(1).get("points").get(0).get("achievement"), "78");
            assertThat(kpis.get(1).get("filters").get(0).get("name").asString()).isEqualTo("Shop");
            // the overall results do not depend on it
            num(ofOwner(lena, alice).get("trend").get("before"), "80");
        } finally {
            jdbc.sql("UPDATE \"PerfGoal\" SET filters = '{}', \"filterNames\" = '{}' WHERE id = ?").param(goal).update();
        }
    }

    @Test
    @DisplayName("a reopened scorecard is not a final result: its month is missing until it is closed again")
    void reopened() {
        String visitor = kpi("Calls", "sum", "number");
        P cara = person("Cara", sales, lena, staffRole);
        String then = "&date=" + back(6); // the other tests look at later months, or at the team only
        for (int m = 9; m >= 6; m--) {
            closed(cara, visitor, back(m), 900, "Other");
        }
        JsonNode before = row(trends(samuel, then), cara);
        assertThat(before.get("trend").get("direction").asString()).isEqualTo("steady");
        String id = ofOwner(samuel, cara, then).get("results").get(2).get("scorecardId").asString();
        act(boss, id, "reopen", "reason", "Wrong figure");
        JsonNode after = row(trends(samuel, then), cara);
        results(after, "90", "90", "-", "90");
        assertThat(after.get("trend").get("direction").isNull()).isTrue();
        assertThat(after.get("trend").get("under").asInt()).isEqualTo(1);
        assertThat(new BigDecimal(after.get("trend").get("latest").asString())).isEqualByComparingTo("90");
    }
}
