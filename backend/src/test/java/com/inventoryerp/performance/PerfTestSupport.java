package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.PerfNightlyService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * A company of its own per suite, with the organisation of the specification: Grace is the general manager, Samuel manages
 * the Sales department, Lena is the line manager of Alice and Brian and leads their team.
 */
abstract class PerfTestSupport extends ApiTestSupport {

    static final String CARDS = "/performance/scorecards";
    static final String TARGETS = "performance_targets";
    static final String TARGET_CHANGE = "performance_target_change";

    /** Somebody of the company; {@code employeeId} is null for a login without an employee. */
    record P(String employeeId, String userId, String token, String name) {}

    @Autowired
    PerfNightlyService nightly;

    /** Administrator of the company, without an employee record. */
    P boss;
    P grace;
    P samuel;
    P lena;
    P alice;
    P brian;
    String sales;
    String finance;
    String field;
    String managerRole;
    String staffRole;
    LocalDate today;

    @BeforeAll
    void organisation() {
        String zone = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(otherOrg).query(String.class)
                .optional().orElse("UTC");
        today = LocalDate.now(ZoneId.of(zone));
        boss = new P(null, jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ?").param(otherOrg)
                .query(String.class).single(), otherToken, "Boss");
        managerRole = role("Manager", "performance:self", "performance:manage");
        staffRole = role("Staff", "performance:self");
        sales = department("Sales");
        finance = department("Finance");
        grace = person("Grace", finance, null, managerRole);
        samuel = person("Samuel", sales, grace, managerRole);
        lena = person("Lena", sales, samuel, managerRole);
        alice = person("Alice", sales, lena, staffRole);
        brian = person("Brian", sales, lena, staffRole);
        req(boss, 200, "PATCH", "/hr/departments/" + sales, body("managerId", samuel.employeeId()));
        req(boss, 200, "PATCH", "/hr/departments/" + finance, body("managerId", grace.employeeId()));
        field = req(boss, 201, "POST", "/hr/teams", body("code", "FIELD", "name", "Field sales", "departmentId", sales,
                "leaderId", lena.employeeId())).get("id").asString();
        req(boss, 201, "POST", "/hr/teams/" + field + "/members", body("employeeIds", List.of(alice.employeeId(),
                brian.employeeId()), "startDate", today.minusYears(2).toString()));
    }

    // ---- the company -----------------------------------------------------------------------------------------------

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    String role(String name, String... permissions) {
        return req(boss, 201, "POST", "/roles", body("name", name + " " + sfx(), "description", name, "permissions",
                List.of(permissions))).get("id").asString();
    }

    String department(String name) {
        return req(boss, 201, "POST", "/hr/departments", body("code", "D" + sfx(), "name", name)).get("id").asString();
    }

    /** An employee who can sign in; {@code roleId} null gives them no permission at all. */
    P person(String name, String department, P manager, String roleId) {
        Map<String, Object> b = body("firstName", name, "lastName", "T", "departmentId", department, "hireDate",
                "2020-01-06");
        if (manager != null) {
            b.put("supervisorId", manager.employeeId());
        }
        String employee = req(boss, 201, "POST", "/hr/employees", b).get("id").asString();
        P login = login(name, roleId);
        req(boss, 201, "POST", "/hr/employees/" + employee + "/link-user", Map.of("userId", login.userId()));
        return new P(employee, login.userId(), login.token(), name + " T");
    }

    P login(String name, String roleId) {
        String email = name.toLowerCase() + "-" + sfx() + "@perf.test";
        String user = createUser(otherOrg, email, "Perf@12345", roleId);
        return new P(null, user, login(otherOrgCode, email, "Perf@12345"), name);
    }

    // ---- requests --------------------------------------------------------------------------------------------------

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    JsonNode req(P who, int status, String method, String path, Object body) {
        Res r = call(method, path, body, who.token());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    void refused(P who, int status, String message, String method, String path, Object body) {
        Res r = call(method, path, body, who.token());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").asString()).isEqualTo(message);
    }

    static void num(JsonNode node, String expected) {
        if (expected == null) {
            assertThat(node.isNull()).as("expected no figure but got " + node).isTrue();
        } else {
            assertThat(node.isNumber()).as(node + " is a JSON number").isTrue();
            assertThat(node.decimalValue()).isEqualByComparingTo(expected);
        }
    }

    static List<String> texts(JsonNode array, String field) {
        return array.valueStream().map(n -> n.get(field).asString()).toList();
    }

    static JsonNode find(JsonNode array, String field, String value) {
        return array.valueStream().filter(n -> value.equals(n.get(field).asString())).findFirst()
                .orElseThrow(() -> new AssertionError("no " + field + " = " + value + " in " + array));
    }

    // ---- scorecards ------------------------------------------------------------------------------------------------

    /** A typed-in KPI of the company. */
    String kpi(String name, String method, String unit, Object... more) {
        Map<String, Object> b = body("name", name + " " + sfx(), "area", "Sales", "method", method, "unit", unit);
        b.putAll(body(more));
        return req(boss, 201, "POST", "/performance/kpis", b).get("id").asString();
    }

    /** The library entry of an automatic figure. */
    JsonNode automatic(String key) {
        return find(req(boss, 200, "GET", "/performance/kpis?pageSize=200", null).get("data"), "sourceKey", key);
    }

    static Map<String, Object> goal(String kpiId, Object target, Object... more) {
        Map<String, Object> g = body("kpiId", kpiId, "target", target);
        g.putAll(body(more));
        return g;
    }

    JsonNode draft(P by, String level, String ownerId, String periodType, LocalDate day, List<?> goals) {
        Map<String, Object> b = body("level", level, "periodType", periodType, "date", day.toString(), "goals", goals);
        if (ownerId != null) {
            b.put("ownerId", ownerId);
        }
        return req(by, 201, "POST", CARDS, b);
    }

    JsonNode card(P who, String id) {
        return req(who, 200, "GET", CARDS + "/" + id, null);
    }

    JsonNode act(P who, String id, String action, Object... more) {
        Map<String, Object> b = body("version", card(who, id).get("version").asInt());
        b.putAll(body(more));
        return req(who, 200, "POST", CARDS + "/" + id + "/" + action, b);
    }

    Res decide(P who, JsonNode card, String status, String comment) {
        return call("POST", "/approvals/" + card.get("requestId").asString() + "/decide", body("status", status,
                "comment", comment), who.token());
    }

    /** Approves what waits and returns the scorecard as the approver sees it. */
    JsonNode approve(P who, String id) {
        Res r = decide(who, card(who, id), "approved", null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return card(who, id);
    }

    /** An approved scorecard of Alice, prepared by Lena and approved by Samuel. */
    JsonNode active(String periodType, LocalDate day, List<?> goals) {
        return active(alice, periodType, day, goals);
    }

    JsonNode active(P owner, String periodType, LocalDate day, List<?> goals) {
        String id = draft(lena, "employee", owner.employeeId(), periodType, day, goals).get("id").asString();
        act(lena, id, "submit");
        JsonNode card = approve(samuel, id);
        assertThat(card.get("status").asString()).isEqualTo("active");
        return card(lena, id);
    }

    /** An evaluation that Lena submits and Samuel approves. */
    JsonNode close(JsonNode card) {
        String id = card.get("id").asString();
        assertThat(act(lena, id, "evaluation/submit").get("status").asString()).isEqualTo("evaluated");
        assertThat(approve(samuel, id).get("status").asString()).isEqualTo("closed");
        return card(lena, id);
    }

    JsonNode closed(P owner, String kpiId, LocalDate day, Object actual) {
        return closed(owner, kpiId, day, actual, "Staffing");
    }

    /** The month of {@code day} of one person with one typed-in goal of 1,000, closed at {@code actual}. */
    JsonNode closed(P owner, String kpiId, LocalDate day, Object actual, String why) {
        JsonNode card = active(owner, "month", day, List.of(goal(kpiId, 1000)));
        String id = card.get("id").asString();
        enter(owner, goalId(card, 0), LocalDate.parse(card.get("startDate").asString()).plusDays(3), actual);
        night();
        String reason = find(req(lena, 200, "GET", "/performance/reasons", null), "name", why).get("id").asString();
        req(lena, 200, "PUT", CARDS + "/" + id + "/evaluation", body("version", card(lena, id).get("version").asInt(),
                "goals", List.of(body("goalId", goalId(card, 0), "reasonId", reason, "explanation", "Two people were ill",
                        "noActionNote", "Both are back"))));
        return close(card);
    }

    static String goalId(JsonNode card, int index) {
        return card.get("goals").get(index).get("id").asString();
    }

    JsonNode enter(P who, String goalId, LocalDate day, Object part, Object... more) {
        Map<String, Object> b = body("date", day.toString(), "part", part);
        b.putAll(body(more));
        return req(who, 201, "POST", "/performance/goals/" + goalId + "/entries", b);
    }

    /** The nightly run of this company. */
    int night() {
        return TenantContext.run(TenantStore.organization(otherOrg), nightly::run);
    }

    /** A cell of the approval grid with one step. */
    static Map<String, Object> cell(String level, String type, Object... step) {
        return body("level", level, "entityType", type, "steps", step.length == 0 ? List.of() : List.of(body(step)));
    }
}
