package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Corrective actions and the list of reasons (docs/spec/performance.md EVA-3 and EVA-5). */
class PerfActionIT extends PerfTestSupport {

    static final String ACTIONS = "/performance/actions";

    String units;
    /** First day of last month. */
    LocalDate month;

    @BeforeAll
    void library() {
        units = kpi("Units sold", "sum", "number");
        month = today.minusMonths(1).withDayOfMonth(1);
    }

    JsonNode action(P by, String goalId, String title, P owner, LocalDate due) {
        return req(by, 201, "POST", ACTIONS, body("goalId", goalId, "title", title, "ownerId", owner.employeeId(), "dueDate",
                due.toString()));
    }

    List<String> titles(P who, String filter) {
        return texts(req(who, 200, "GET", ACTIONS + "?pageSize=200" + filter, null).get("data"), "title");
    }

    @Test
    @DisplayName("EVA-5: an action is done with a note or cancelled with a reason, and can be opened again")
    void lifecycle() {
        P carl = person("Carl", sales, lena, staffRole);
        JsonNode card = active(carl, "month", month, List.of(goal(units, 100)));
        JsonNode a = action(lena, goalId(card, 0), "  Call the ten largest customers ", carl, today.minusDays(1));
        String path = ACTIONS + "/" + a.get("id").asString();
        assertThat(a.get("title").asString()).isEqualTo("Call the ten largest customers");
        assertThat(a.get("status").asString()).isEqualTo("open");
        assertThat(a.get("overdue").asBoolean()).isTrue();
        assertThat(a.get("scorecard").get("owner").asString()).isEqualTo("Carl T");

        // its owner only reports it done
        String manager = "Only the manager of the scorecard can change this action. Its owner can report it as done";
        refused(carl, 403, manager, "PATCH", path, body("dueDate", today.plusDays(30).toString()));
        refused(carl, 403, manager, "PATCH", path, body("status", "cancelled", "note", "No time"));
        refused(carl, 400, "Say what came out of it", "PATCH", path, body("status", "done", "note", " "));
        JsonNode done = req(carl, 200, "PATCH", path, body("status", "done", "note", "Three came back"));
        assertThat(done.get("status").asString()).isEqualTo("done");
        assertThat(done.get("overdue").asBoolean()).isFalse();
        assertThat(done.get("note").asString()).isEqualTo("Three came back");
        assertThat(done.get("finishedBy").isNull()).isFalse();
        refused(carl, 403, manager, "PATCH", path, body("status", "open"));

        refused(lena, 400, "This action is finished. Open it again to change it", "PATCH", path, body("title", "Call all"));
        JsonNode open = req(lena, 200, "PATCH", path, body("status", "open", "dueDate", today.plusDays(3).toString()));
        assertThat(open.get("note").isNull()).isTrue();
        assertThat(open.get("finishedAt").isNull()).isTrue();
        assertThat(open.get("overdue").asBoolean()).isFalse();
        refused(lena, 400, "Give the reason", "PATCH", path, body("status", "cancelled"));
        assertThat(req(lena, 200, "PATCH", path, body("status", "cancelled", "note", "The list was wrong")).get("status")
                .asString()).isEqualTo("cancelled");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'PerfAction' AND \"entityId\" = ?").param(
                a.get("id").asString()).query(Long.class).single()).isEqualTo(4);

        String draft = draft(lena, "employee", carl.employeeId(), "month", today, List.of(goal(units, 1))).get("id")
                .asString();
        refused(lena, 400, "Actions can be added once the targets are approved", "POST", ACTIONS, body("goalId",
                goalId(card(lena, draft), 0), "title", "x", "ownerId", carl.employeeId(), "dueDate", today.toString()));
        refused(lena, 400, "Employee not found", "POST", ACTIONS, body("goalId", goalId(card, 0), "title", "x", "ownerId",
                "nobody", "dueDate", today.toString()));
        for (Map<String, Object> bad : List.of(body("goalId", goalId(card, 0), "title", " ", "ownerId", carl.employeeId(),
                "dueDate", today.toString()), body("goalId", goalId(card, 0), "title", "x", "ownerId", carl.employeeId()))) {
            assertThat(call("POST", ACTIONS, bad, lena.token()).status()).isEqualTo(400);
        }
    }

    @Test
    @DisplayName("EVA-5: an open action is shown on the owner's next scorecard, on the company page and at whoever does it")
    void carriedOver() {
        P dora = person("Dora", sales, lena, staffRole);
        JsonNode card = active(dora, "month", month, List.of(goal(units, 100)));
        long before = req(lena, 200, "GET", "/performance/company?periodType=month&date=" + month, null).get("overdueActions")
                .asLong();
        action(lena, goalId(card, 0), "Visit the north", dora, today.minusDays(2));
        JsonNode finished = action(lena, goalId(card, 0), "Clean the van", dora, today.plusDays(9));
        req(dora, 200, "PATCH", ACTIONS + "/" + finished.get("id").asString(), body("status", "done", "note", "Clean"));

        JsonNode next = active(dora, "month", today, List.of(goal(units, 100)));
        assertThat(texts(next.get("earlierActions"), "title")).containsExactly("Visit the north");
        assertThat(next.get("earlierActions").get(0).get("scorecard").get("startDate").asString()).isEqualTo(month.toString());
        assertThat(next.get("correctiveActions").size()).isZero();
        assertThat(texts(card(lena, card.get("id").asString()).get("correctiveActions"), "title")).containsExactly(
                "Visit the north", "Clean the van");
        assertThat(texts(req(dora, 200, "GET", "/performance/me", null).get("actions"), "title")).containsExactly(
                "Visit the north");
        assertThat(req(lena, 200, "GET", "/performance/company?periodType=month&date=" + month, null).get("overdueActions")
                .asLong()).isEqualTo(before + 1);

        assertThat(titles(lena, "&ownerId=" + dora.employeeId())).containsExactly("Visit the north", "Clean the van");
        assertThat(titles(lena, "&status=overdue&ownerId=" + dora.employeeId())).containsExactly("Visit the north");
        assertThat(titles(lena, "&status=done&search=van")).containsExactly("Clean the van");
        assertThat(titles(lena, "&search=dora")).hasSize(2);
        assertThat(titles(lena, "&mine=true")).isEmpty();
        assertThat(titles(dora, "&mine=true")).hasSize(2);
        assertThat(call("GET", ACTIONS + "?status=late", null, lena.token()).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("SEC-3, SEC-4: somebody from elsewhere who does an action sees what to do, not whose result it belongs to")
    void ownerFromElsewhere() {
        P finn = person("Finn", sales, lena, staffRole);
        P olga = person("Olga", finance, grace, staffRole);
        JsonNode card = active(finn, "month", month, List.of(goal(units, 100)));
        String id = card.get("id").asString();
        String own = action(lena, goalId(card, 0), "Send the price list", olga, today.plusDays(1)).get("id").asString();
        String other = action(lena, goalId(card, 0), "Talk to the driver", finn, today.plusDays(2)).get("id").asString();

        JsonNode rows = req(olga, 200, "GET", ACTIONS, null).get("data");
        assertThat(texts(rows, "title")).containsExactly("Send the price list");
        assertThat(rows.get(0).get("goal").isNull()).isTrue();
        assertThat(rows.get(0).get("scorecard").isNull()).isTrue();
        assertThat(rows.toString()).doesNotContain("Finn");
        refused(olga, 404, "Scorecard not found", "GET", CARDS + "/" + id, null);
        refused(olga, 404, "Action not found", "PATCH", ACTIONS + "/" + other, body("status", "done", "note", "x"));
        assertThat(req(olga, 200, "PATCH", ACTIONS + "/" + own, body("status", "done", "note", "Sent")).get("canEdit")
                .asBoolean()).isFalse();

        // what is agreed while the evaluation is written reaches the person concerned when it is approved
        night();
        String agreed = action(lena, goalId(card, 0), "Ride along once a week", olga, today.plusDays(9)).get("id").asString();
        assertThat(texts(card(finn, id).get("correctiveActions"), "title")).containsExactly("Talk to the driver");
        assertThat(titles(samuel, "&search=ride%20along")).hasSize(1);

        P nobody = login("Nobody", null);
        assertThat(call("GET", ACTIONS, null, nobody.token()).status()).isEqualTo(403);
        assertThat(call("PATCH", ACTIONS + "/" + agreed, body("status", "open"), nobody.token()).status()).isEqualTo(403);
        assertThat(call("POST", ACTIONS, body("goalId", goalId(card, 0), "title", "x", "ownerId", finn.employeeId(),
                "dueDate", today.toString()), finn.token()).status()).isEqualTo(403);
        P demo = new P(null, null, adminToken, "Demo");
        refused(demo, 404, "Action not found", "PATCH", ACTIONS + "/" + agreed, body("status", "done", "note", "x"));
        refused(demo, 404, "Goal not found", "POST", ACTIONS, body("goalId", goalId(card, 0), "title", "x", "ownerId",
                finn.employeeId(), "dueDate", today.toString()));
        assertThat(titles(demo, "")).doesNotContain("Ride along once a week", "Talk to the driver");
    }

    @Test
    @DisplayName("EVA-5, SEC-1: whoever adds an action finds every active employee by name, and nothing more about them")
    void employees() {
        P petra = person("Petra", finance, grace, staffRole);
        JsonNode found = req(lena, 200, "GET", "/performance/employees?search=petra", null);
        assertThat(texts(found, "id")).containsExactly(petra.employeeId());
        assertThat(found.get(0).propertyNames()).containsExactlyInAnyOrder("id", "code", "name");
        assertThat(call("GET", "/performance/employees", null, petra.token()).status()).isEqualTo(403);
        req(boss, 201, "POST", "/hr/employees/" + petra.employeeId() + "/terminate", body("reason", "New job",
                "disableAccount", true));
        assertThat(req(lena, 200, "GET", "/performance/employees?search=petra", null).size()).isZero();
        assertThat(req(new P(null, null, adminToken, "Demo"), 200, "GET", "/performance/employees?search=Lena%20T", null)
                .valueStream().map(e -> e.get("id").asString()).toList()).doesNotContain(lena.employeeId());
    }

    @Test
    @DisplayName("EVA-3: the list of reasons is the company's own; one that was used is switched off, not deleted")
    void reasons() {
        JsonNode start = req(boss, 200, "GET", "/performance/reasons", null);
        assertThat(texts(start, "name")).startsWith("Stock shortage", "Staffing").contains("Unrealistic target", "Other");
        P kim = person("Kim", sales, lena, staffRole);
        JsonNode card = active(kim, "month", month, List.of(goal(units, 100)));
        enter(kim, goalId(card, 0), month.plusDays(3), 90);
        night();
        String shortage = find(start, "name", "Stock shortage").get("id").asString();
        String id = card.get("id").asString();
        Map<String, Object> judged = body("goalId", goalId(card, 0), "reasonId", shortage, "explanation", "No boxes");
        req(lena, 200, "PUT", CARDS + "/" + id + "/evaluation", body("version", card(lena, id).get("version").asInt(),
                "goals", List.of(judged)));

        List<Map<String, Object>> list = new ArrayList<>(List.of(body("name", "Weather")));
        start.valueStream().filter(r -> !List.of("Stock shortage", "Other").contains(r.get("name").asString()))
                .forEach(r -> list.add(body("id", r.get("id").asString(), "name", r.get("name").asString(), "isActive", true)));
        JsonNode saved = req(boss, 200, "PUT", "/performance/reasons", body("reasons", list));
        assertThat(texts(saved, "name")).startsWith("Weather", "Staffing").endsWith("Stock shortage").doesNotContain("Other");
        assertThat(find(saved, "name", "Stock shortage").get("isActive").asBoolean()).isFalse();
        assertThat(find(saved, "name", "Stock shortage").get("used").asBoolean()).isTrue();
        // where it was chosen it stays; nobody can choose it anew
        req(lena, 200, "PUT", CARDS + "/" + id + "/evaluation", body("version", card(lena, id).get("version").asInt(),
                "goals", List.of(judged)));
        P luis = person("Luis", sales, lena, staffRole);
        JsonNode second = active(luis, "month", month, List.of(goal(units, 100)));
        night();
        String name = second.get("goals").get(0).get("name").asString();
        refused(lena, 400, "Choose a reason from the list for " + name, "PUT", CARDS + "/" + second.get("id").asString()
                + "/evaluation", body("version", card(lena, second.get("id").asString()).get("version").asInt(), "goals",
                        List.of(body("goalId", goalId(second, 0), "reasonId", shortage))));

        refused(boss, 400, "weather is on the list twice", "PUT", "/performance/reasons", body("reasons", List.of(
                body("name", "Weather"), body("name", "weather"))));
        refused(boss, 400, "Keep at least one reason", "PUT", "/performance/reasons", body("reasons", List.of(body("name",
                "Weather", "isActive", false))));
        assertThat(call("PUT", "/performance/reasons", body("reasons", List.of(body("name", "x"))), lena.token()).status())
                .isEqualTo(403);
        assertThat(texts(req(lena, 200, "GET", "/performance/reasons", null), "name")).startsWith("Weather");
        assertThat(texts(req(new P(null, null, adminToken, "Demo"), 200, "GET", "/performance/reasons", null), "name"))
                .doesNotContain("Weather");
    }
}
