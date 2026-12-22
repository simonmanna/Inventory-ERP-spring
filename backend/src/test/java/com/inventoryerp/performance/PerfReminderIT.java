package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Who is told what, and that nobody is told twice (docs/spec/performance.md section 15, OPS-4). */
class PerfReminderIT extends PerfTestSupport {

    static final String DECIDED = "performance.scorecard.decided";
    static final String BEHIND = "performance.goal.behind";
    static final String ENTRY = "performance.entry.missing";
    static final String DUE = "performance.evaluation.due";
    static final String OVERDUE = "performance.evaluation.overdue";
    static final String ACTION_DUE = "performance.action.due";
    static final String ACTION_OVERDUE = "performance.action.overdue";

    String units;
    /** First day of last month. */
    LocalDate month;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        month = today.minusMonths(1).withDayOfMonth(1);
    }

    /** Everything published so far is delivered first. */
    List<String> inbox(P who, String event) {
        drainOutboxFully();
        return jdbc.sql("SELECT title FROM \"Notification\" WHERE \"userId\" = ? AND payload->>'event' = ? AND channel ="
                + " 'in_app' ORDER BY \"createdAt\"").params(who.userId(), event).query(String.class).list();
    }

    /** As if this much time had passed since {@code column} of a scorecard was written. */
    void later(JsonNode card, String column, int days) {
        jdbc.sql("UPDATE \"PerfScorecard\" SET \"" + column + "\" = \"" + column + "\" - make_interval(days => ?) WHERE id = ?")
                .params(days, card.get("id").asString()).update();
    }

    static List<String> about(List<String> titles, String name) {
        return titles.stream().filter(t -> t.contains(name)).toList();
    }

    @Test
    @DisplayName("OPS-4, SEC-2: the responsible person hears of approved targets and results, never of a rejected draft")
    void decided() {
        P carl = person("Carl", sales, lena, staffRole);
        String id = draft(lena, "employee", carl.employeeId(), "month", month, List.of(goal(units, 100))).get("id").asString();
        assertThat(decide(samuel, act(lena, id, "submit"), "rejected", "Too low").status()).isEqualTo(201);
        assertThat(inbox(carl, DECIDED)).as("he cannot open it").isEmpty();
        act(lena, id, "submit");
        JsonNode card = approve(samuel, id);
        assertThat(inbox(carl, DECIDED)).hasSize(1).first().asString().startsWith("Performance targets approved: Carl T – ");
        assertThat(inbox(lena, DECIDED)).as("whoever submitted is told by the approval itself").isEmpty();

        // a change that was refused concerns targets he knows
        JsonNode change = act(lena, id, "target-changes", "reason", "Half the month", "goals", List.of(goal(units, 50, "id",
                goalId(card, 0), "weight", 100)));
        assertThat(decide(samuel, change, "rejected", "No").status()).isEqualTo(201);
        assertThat(inbox(carl, DECIDED)).hasSize(2).last().asString().startsWith(
                "Performance target change rejected: Carl T – ");

        enter(lena, goalId(card, 0), month.plusDays(3), 100);
        night();
        close(card);
        assertThat(inbox(carl, DECIDED)).hasSize(3).last().asString().startsWith("Performance evaluation approved: Carl T – ");
    }

    @Test
    @DisplayName("OPS-4: a goal that falls behind is announced once, and again only after it had recovered")
    void behind() {
        P dora = person("Dora", sales, lena, staffRole);
        // the month is over and the nightly run has not been yet: all of the target is expected
        JsonNode card = active(dora, "month", month, List.of(goal(units, 100)));
        String goal = goalId(card, 0);
        assertThat(inbox(dora, BEHIND)).as("no data is not behind").isEmpty();
        enter(boss, goal, month.plusDays(3), 20);
        assertThat(inbox(dora, BEHIND)).hasSize(1).first().asString().startsWith("Units sold").contains(" is behind: Dora T – ");
        assertThat(about(inbox(lena, BEHIND), "Dora")).hasSize(1);
        enter(boss, goal, month.plusDays(4), 10);
        assertThat(inbox(dora, BEHIND)).as("still behind").hasSize(1);
        JsonNode entry = enter(boss, goal, month.plusDays(5), 70).get("entries").get(0);
        assertThat(inbox(dora, BEHIND)).hasSize(1);
        req(boss, 200, "DELETE", "/performance/goals/" + goal + "/entries/" + entry.get("id").asString(), null);
        assertThat(inbox(dora, BEHIND)).as("a second time after it had recovered").hasSize(2);
    }

    @Test
    @DisplayName("OPS-4: whoever types a figure is reminded after some days without one, and once per interval")
    void entryMissing() {
        int days = req(boss, 200, "GET", "/performance/settings", null).get("entryReminderDays").asInt();
        assumeTrue(today.getDayOfYear() > days, "the year is younger than the reminder");
        P emil = person("Emil", sales, lena, staffRole);
        P petra = person("Petra", finance, grace, staffRole);
        String counted = kpi("Boxes counted", "sum", "number", "ownerId", petra.employeeId());
        JsonNode card = active(emil, "year", today, List.of(goal(units, 100, "weight", 50), goal(counted, 100, "weight", 50)));
        night();
        assertThat(inbox(emil, ENTRY)).as("approved today").isEmpty();
        later(card, "approvedAt", days);
        night();
        assertThat(inbox(emil, ENTRY)).hasSize(1).first().asString().startsWith("Type in the figure of Units sold");
        assertThat(inbox(petra, ENTRY)).as("the owner of the KPI types it").hasSize(1).first().asString().contains(
                "Boxes counted");
        night();
        assertThat(inbox(emil, ENTRY)).hasSize(1);
        jdbc.sql("UPDATE \"PerfGoal\" SET \"entryRemindedOn\" = \"entryRemindedOn\" - ? WHERE \"scorecardId\" = ?").params(days,
                card.get("id").asString()).update();
        enter(emil, goalId(card, 0), today, 1);
        night();
        assertThat(inbox(emil, ENTRY)).as("there is a new entry").hasSize(1);
        assertThat(inbox(petra, ENTRY)).as("there is none yet").hasSize(2);
    }

    @Test
    @DisplayName("EVA-1, OPS-4: the manager is asked for the evaluation, and after some days its approver hears of it too")
    void evaluation() {
        int days = req(boss, 200, "GET", "/performance/settings", null).get("evaluationReminderDays").asInt();
        P finn = person("Finn", sales, lena, staffRole);
        JsonNode card = active(finn, "month", month, List.of(goal(units, 100)));
        night();
        assertThat(about(inbox(lena, DUE), "Finn")).hasSize(1);
        assertThat(inbox(finn, DUE)).isEmpty();
        night();
        assertThat(about(inbox(lena, DUE), "Finn")).hasSize(1);
        assertThat(about(inbox(samuel, OVERDUE), "Finn")).isEmpty();
        later(card, "reviewAt", days);
        night();
        night();
        assertThat(about(inbox(lena, OVERDUE), "Finn")).hasSize(1);
        assertThat(about(inbox(samuel, OVERDUE), "Finn")).as("who would approve it").hasSize(1);
        assertThat(inbox(grace, OVERDUE)).isEmpty();
    }

    @Test
    @DisplayName("EVA-5, OPS-4: an action is announced before and after its day, once for each date it gets")
    void actions() {
        P gina = person("Gina", sales, lena, staffRole);
        JsonNode card = active(gina, "month", month, List.of(goal(units, 100)));
        String id = req(lena, 201, "POST", "/performance/actions", body("goalId", goalId(card, 0), "title", "Visit the north",
                "ownerId", gina.employeeId(), "dueDate", today.plusDays(30).toString())).get("id").asString();
        night();
        assertThat(inbox(gina, ACTION_DUE)).as("far away").isEmpty();
        req(lena, 200, "PATCH", "/performance/actions/" + id, body("dueDate", today.plusDays(1).toString()));
        night();
        night();
        assertThat(inbox(gina, ACTION_DUE)).containsExactly("Action due on " + today.plusDays(1) + ": Visit the north");
        assertThat(about(inbox(lena, ACTION_DUE), "Visit the north")).hasSize(1);
        req(lena, 200, "PATCH", "/performance/actions/" + id, body("dueDate", today.minusDays(1).toString()));
        night();
        night();
        assertThat(inbox(gina, ACTION_OVERDUE)).containsExactly("Action overdue since " + today.minusDays(1)
                + ": Visit the north");
        req(lena, 200, "PATCH", "/performance/actions/" + id, body("dueDate", today.plusDays(2).toString()));
        night();
        assertThat(inbox(gina, ACTION_DUE)).as("a new date").hasSize(2);
        req(gina, 200, "PATCH", "/performance/actions/" + id, body("status", "done", "note", "Done"));
        jdbc.sql("UPDATE \"PerfAction\" SET \"dueDate\" = ? WHERE id = ?").params(today.minusDays(5), id).update();
        night();
        assertThat(inbox(gina, ACTION_OVERDUE)).as("finished").hasSize(1);
    }
}
