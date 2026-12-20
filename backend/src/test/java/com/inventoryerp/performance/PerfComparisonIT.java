package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** What a goal was in earlier periods (docs/spec/performance.md, section 12, TRD-1 to TRD-3) and the chart of its days. */
class PerfComparisonIT extends PerfTestSupport {

    String netSales;
    String customer;
    String product;
    /** First day of the last month that is over. */
    LocalDate month;

    @BeforeAll
    void figures() {
        netSales = automatic("sales.net_sales").get("id").asString();
        month = today.minusMonths(1).withDayOfMonth(1);
        customer = UUID.randomUUID().toString();
        product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\") VALUES (?, ?,"
                + " ?, 'Comparison', true, now())").params(customer, otherOrg, "C" + sfx()).update();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\", \"updatedAt\")"
                + " VALUES (?, ?, ?, 'Survey', 'service', 100, now())").params(product, otherOrg, "P" + sfx()).update();
    }

    /** An invoice of one line; the rows are written by SQL, because no route posts into an earlier year. */
    void sold(P seller, LocalDate day, int amount) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Document\" (id, \"organizationId\", \"documentNumber\", \"documentType\", \"partnerId\","
                + " \"issueDate\", status, subtotal, \"totalAmount\", \"salespersonId\", \"sourceKind\", \"updatedAt\","
                + " \"documentTypeId\") VALUES (?, ?, ?, 'sales_invoice', ?, ?::date + interval '9 hours', 'posted', ?, ?, ?,"
                + " 'manual', now(), (SELECT id FROM \"DocumentTypeDef\" WHERE code = 'sales_invoice'))").params(id, otherOrg,
                        "CMP-" + sfx(), customer, day.toString(), amount, amount, seller.userId()).update();
        jdbc.sql("INSERT INTO \"DocumentLine\" (id, \"organizationId\", \"documentId\", \"productId\", description, quantity,"
                + " \"unitPrice\", subtotal, total) VALUES (?, ?, ?, ?, 'Survey', 1, ?, ?, ?)").params(UUID.randomUUID()
                        .toString(), otherOrg, id, product, amount, amount, amount).update();
    }

    /** Proposed by the administrator, because adding a sales figure needs access to the sales reports (SEC-5). */
    JsonNode approved(P owner, LocalDate day, Object target) {
        String id = draft(boss, "employee", owner.employeeId(), "month", day, List.of(goal(netSales, target))).get("id")
                .asString();
        act(boss, id, "submit");
        approve(samuel, id);
        return card(lena, id);
    }

    JsonNode comparison(JsonNode card) {
        return card.get("goals").get(0).get("comparison");
    }

    @Test
    @DisplayName("TRD-1, TRD-2, TRD-3: the previous month, the same month last year and the average of the last three")
    void earlierMonths() {
        P carl = person("Carl", sales, lena, staffRole);
        sold(carl, month.minusMonths(3).plusDays(4), 40000);
        sold(carl, month.minusMonths(2).plusDays(9), 45000);
        sold(carl, month.minusMonths(1).plusDays(14), 38000);
        sold(carl, month.minusYears(1).plusDays(2), 35000);
        sold(carl, month.plusDays(1), 42000);
        // days beside the months compared, and a colleague's sale, change nothing
        sold(carl, month.minusMonths(4).plusDays(4), 7);
        sold(brian, month.minusMonths(1).plusDays(14), 9000);

        JsonNode card = approved(carl, month, 50000);
        num(card.get("goals").get(0).get("actual"), "42000");
        JsonNode c = comparison(card);
        num(c.get("previous").get("actual"), "38000");
        num(c.get("previous").get("change"), "10.5"); // (42,000 - 38,000) / 38,000
        num(c.get("lastYear").get("actual"), "35000");
        num(c.get("lastYear").get("change"), "20.0");
        num(c.get("average").get("actual"), "41000"); // (40,000 + 45,000 + 38,000) / 3
        num(c.get("average").get("change"), "2.4");
        assertThat(c.get("average").get("origin").asString()).isEqualTo("calculated");
        assertThat(card.get("comparedWith").get("previous").get("start").asString()).isEqualTo(month.minusMonths(1)
                .toString());
        assertThat(card.get("comparedWith").get("previous").get("end").asString()).isEqualTo(month.minusDays(1).toString());
        assertThat(card.get("comparedWith").get("lastYear").get("start").asString()).isEqualTo(month.minusYears(1)
                .toString());
        assertThat(card.get("comparedWith").get("averageFrom").get("start").asString()).isEqualTo(month.minusMonths(3)
                .toString());

        // a sale entered later for an earlier month appears after the next midnight, not in the middle of the day
        sold(carl, month.minusMonths(1).plusDays(15), 2000);
        String id = card.get("id").asString();
        num(comparison(req(boss, 200, "POST", CARDS + "/" + id + "/refresh", null)).get("previous").get("actual"), "38000");
        jdbc.sql("UPDATE \"PerfGoalComparison\" SET \"calculatedAt\" = \"calculatedAt\" - interval '2 days' WHERE"
                + " \"organizationId\" = ?").param(otherOrg).update();
        night();
        num(comparison(card(lena, id)).get("previous").get("actual"), "40000");
    }

    @Test
    @DisplayName("TRD-3: while a period is open the earlier figures are shown without a change; before any sale it is zero")
    void openPeriod() {
        P dora = person("Dora", sales, lena, staffRole);
        sold(dora, today.withDayOfMonth(1).minusMonths(1).plusDays(3), 500);
        JsonNode card = approved(dora, today, 1000);
        JsonNode c = comparison(card);
        num(c.get("previous").get("actual"), "500");
        num(c.get("previous").get("change"), null); // part of a month against a whole month says nothing
        num(c.get("lastYear").get("actual"), "0");
        num(c.get("lastYear").get("change"), null);
    }

    @Test
    @DisplayName("TRD-2: a typed-in KPI has no earlier figure as long as no earlier scorecard is closed")
    void typedIn() {
        P emil = person("Emil", sales, lena, staffRole);
        String units = kpi("Units", "sum", "number");
        JsonNode card = active(emil, "month", month, List.of(goal(units, 10)));
        JsonNode c = comparison(card);
        for (String kind : List.of("previous", "lastYear", "average")) {
            assertThat(c.get(kind).isNull()).as(kind).isTrue();
        }
    }

    @Test
    @DisplayName("TRD-2: closing an earlier scorecard or opening it again reaches the later ones on the same day")
    void renewed() {
        P hugo = person("Hugo", sales, lena, staffRole);
        String calls = kpi("Calls", "sum", "number");
        JsonNode later = active(hugo, "month", month, List.of(goal(calls, 1000)));
        String refresh = CARDS + "/" + later.get("id").asString() + "/refresh";
        assertThat(comparison(later).get("previous").isNull()).isTrue();
        String earlier = closed(hugo, calls, month.minusMonths(1), 800).get("id").asString();
        JsonNode previous = comparison(req(lena, 200, "POST", refresh, null)).get("previous");
        num(previous.get("actual"), "800");
        assertThat(previous.get("origin").asString()).isEqualTo("closed");
        act(boss, earlier, "reopen", "reason", "Wrong figure");
        night(); // the hourly run does the same as a refresh
        assertThat(comparison(card(lena, later.get("id").asString())).get("previous").isNull()).isTrue();
    }

    @Test
    @DisplayName("TRD-7: a goal that measures something else from now on is compared anew")
    void changedGoal() {
        String branch = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, ?, 'North', now())")
                .params(branch, otherOrg, "B" + sfx()).update();
        P finn = person("Finn", sales, lena, staffRole);
        sold(finn, month.minusMonths(1).plusDays(3), 700);
        JsonNode card = draft(boss, "employee", finn.employeeId(), "month", month, List.of(goal(netSales, 1000)));
        num(comparison(card).get("previous").get("actual"), "700");
        Map<String, Object> same = goal(netSales, 1000, "id", goalId(card, 0), "filters", Map.of("branchId", branch));
        card = req(boss, 200, "PATCH", CARDS + "/" + card.get("id").asString(), body("version", card.get("version").asInt(),
                "goals", List.of(same)));
        num(comparison(card).get("previous").get("actual"), "0");
    }

    @Test
    @DisplayName("LIF-2: a draft whose budget is still to be chosen has no figure yet, which is not a failure; it cannot be submitted")
    void budgetStillToBeChosen() {
        P ivan = person("Ivan", sales, lena, staffRole);
        String used = automatic("finance.budget_used").get("id").asString();
        JsonNode card = draft(boss, "employee", ivan.employeeId(), "month", month, List.of(goal(used, 100, "scope", "company"),
                goal(kpi("Units", "sum", "number"), 10)));
        for (String kind : List.of("previous", "lastYear", "average")) {
            assertThat(comparison(card).get(kind).isNull()).as(kind).isTrue();
        }
        // looked at and answered: a failed figure would be missing here and be asked for again at every visit
        assertThat(jdbc.sql("SELECT count(*) FROM \"PerfGoalComparison\" WHERE \"goalId\" = ? AND actual IS NULL").param(goalId(
                card, 0)).query(Integer.class).single()).isEqualTo(3);
        assertThat(req(boss, 400, "POST", CARDS + "/" + card.get("id").asString() + "/submit", body("version", card.get(
                "version").asInt())).get("message").asString()).isEqualTo("Choose a budget for Budget used");
    }

    @Test
    @DisplayName("SEC-5: before approval the earlier figures are shown only to people who may open the report")
    void beforeApproval() {
        P gina = person("Gina", sales, lena, staffRole);
        sold(gina, month.minusMonths(1).plusDays(3), 900);
        JsonNode card = draft(boss, "employee", gina.employeeId(), "month", month, List.of(goal(netSales, 1000)));
        String id = card.get("id").asString();
        num(comparison(card).get("previous").get("actual"), "900");
        req(boss, 200, "POST", CARDS + "/" + id + "/submit", body("version", card.get("version").asInt()));
        // Samuel approves targets but may not open the sales reports: he sees the target, not what somebody sold before
        assertThat(card(samuel, id).get("goals").get(0).get("comparison").isNull()).isTrue();
        JsonNode approved = approve(samuel, id);
        num(comparison(approved).get("previous").get("actual"), "900");
        num(comparison(card(gina, id)).get("previous").get("actual"), "900");
    }

    @Test
    @DisplayName("Section 17, progress: the figure of each day beside what was expected by then")
    void days() {
        P hana = person("Hana", sales, lena, staffRole);
        String units = kpi("Units", "sum", "number");
        LocalDate start = month;
        int days = start.lengthOfMonth();
        JsonNode card = active(hana, "month", start, List.of(goal(units, days * 10)));
        String id = card.get("id").asString();
        String goal = goalId(card, 0);
        enter(hana, goal, start.plusDays(1), 30);
        jdbc.sql("UPDATE \"PerfGoalValue\" SET date = ?::date WHERE \"goalId\" = ?").params(start.plusDays(1).toString(), goal)
                .update(); // as if it had been calculated on that day
        enter(hana, goal, start.plusDays(20), 70);

        JsonNode p = req(lena, 200, "GET", CARDS + "/" + id + "/progress", null);
        JsonNode points = p.get("goals").get(0).get("points");
        assertThat(points).hasSize(2);
        assertThat(points.get(0).get("date").asString()).isEqualTo(start.plusDays(1).toString());
        num(points.get(0).get("actual"), "30");
        num(points.get(0).get("expected"), "20"); // two days done, ten a day
        num(points.get(1).get("actual"), "100");
        num(points.get(1).get("expected"), String.valueOf(days * 10));
        assertThat(p.get("overall")).hasSize(2);
        assertThat(p.get("overall").get(1).get("date").asString()).isEqualTo(start.plusMonths(1).minusDays(1).toString());

        req(hana, 200, "GET", CARDS + "/" + id + "/progress", null);
        refused(alice, 404, "Scorecard not found", "GET", CARDS + "/" + id + "/progress", null);
        assertThat(call("GET", CARDS + "/" + id + "/progress", null, adminToken).status()).as("another company")
                .isEqualTo(404);
    }
}
