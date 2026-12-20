package com.inventoryerp.hr;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.hr.web.HrTeamController;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Organisation teams (docs/spec/performance.md section 3): any department, with days, in step with the sales teams. */
class HrTeamsIT extends ApiTestSupport {

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    String department(String name) {
        String s = sfx();
        return ok(201, "POST", "/hr/departments", Map.of("code", "D" + s, "name", name + " " + s)).get("id").asString();
    }

    String employee(String name, Object... more) {
        Map<String, Object> b = body("firstName", name, "lastName", sfx());
        b.putAll(body(more));
        return ok(201, "POST", "/hr/employees", b).get("id").asString();
    }

    /** An employee with a login: {@code {employeeId, userId}}. */
    String[] withLogin(String name, Object... more) {
        String employee = employee(name, more);
        String user = createUser(demoOrg, name.toLowerCase() + "-" + sfx() + "@demo.test", "Team@12345", null);
        ok(201, "POST", "/hr/employees/" + employee + "/link-user", Map.of("userId", user));
        return new String[] {employee, user};
    }

    void refused(int status, String message, String method, String path, Object body) {
        Res r = as(method, path, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").asString()).isEqualTo(message);
    }

    static List<String> members(JsonNode team) {
        return team.get("members").valueStream().filter(m -> m.get("current").asBoolean())
                .map(m -> m.get("employee").get("id").asString()).toList();
    }

    static JsonNode member(JsonNode team, String employeeId) {
        return team.get("members").valueStream().filter(m -> m.get("employee").get("id").asString().equals(employeeId))
                .findFirst().orElseThrow();
    }

    /** The organisation team of a sales team, or null. */
    JsonNode linked(String salesTeamId) {
        return jdbc.sql("SELECT id FROM \"HrTeam\" WHERE \"crmTeamId\" = ?").param(salesTeamId).query(String.class)
                .optional().map(id -> ok(200, "GET", "/hr/teams/" + id, null)).orElse(null);
    }

    // ---- teams of any department --------------------------------------------------------------------------------

    @Test
    @DisplayName("ORG-2: a Finance team works without any sales team; it takes the department of its leader")
    void financeTeam() {
        String finance = department("Finance");
        String lead = employee("Fiona", "departmentId", finance);
        String clerk = employee("Carl", "departmentId", finance);
        JsonNode t = ok(201, "POST", "/hr/teams", body("name", "Payables " + sfx(), "leaderId", lead));
        String id = t.get("id").asString();
        assertThat(t.get("code").asString()).matches("TM-\\d{3,}");
        assertThat(t.get("salesTeamId").isNull()).isTrue();
        assertThat(t.get("department").get("id").asString()).isEqualTo(finance);
        assertThat(t.get("department").get("inherited").asBoolean()).isTrue();
        assertThat(members(t)).as("the leader is a member").containsExactly(lead);
        assertThat(member(t, lead).get("startDate").isNull()).as("since the beginning").isTrue();

        t = ok(201, "POST", "/hr/teams/" + id + "/members", body("employeeIds", List.of(clerk), "startDate", null));
        assertThat(members(t)).containsExactlyInAnyOrder(lead, clerk);
        JsonNode row = ok(200, "GET", "/hr/teams?departmentId=" + finance, null).get("data").get(0);
        assertThat(row.get("id").asString()).isEqualTo(id);
        assertThat(row.get("memberCount").asInt()).isEqualTo(2);
        assertThat(row.get("leader").get("id").asString()).isEqualTo(lead);
    }

    @Test
    @DisplayName("ORG-3: somebody leaves and comes back; the same days twice are refused; other teams are allowed")
    void membershipDays() {
        String lead = employee("Lead");
        String id = ok(201, "POST", "/hr/teams", body("name", "Days " + sfx(), "leaderId", lead)).get("id").asString();
        String p = employee("Paula");
        LocalDate today = demoToday();
        JsonNode t = ok(201, "POST", "/hr/teams/" + id + "/members", body("employeeIds", List.of(p), "startDate",
                today.minusDays(60).toString()));
        String first = member(t, p).get("id").asString();
        String name = member(t, p).get("employee").get("name").asString();
        refused(409, name + " is already a member of this team in these days", "POST", "/hr/teams/" + id + "/members",
                body("employeeIds", List.of(p), "startDate", today.toString()));

        t = ok(200, "PUT", "/hr/teams/" + id + "/members/" + first, body("startDate", today.minusDays(60).toString(),
                "endDate", today.minusDays(30).toString()));
        assertThat(members(t)).containsExactly(lead);
        t = ok(201, "POST", "/hr/teams/" + id + "/members", body("employeeIds", List.of(p), "startDate",
                today.minusDays(10).toString()));
        assertThat(members(t)).contains(p);
        assertThat(t.get("members").valueStream().filter(m -> m.get("employee").get("id").asString().equals(p)).count())
                .as("both times are kept").isEqualTo(2);
        refused(409, name + " is already a member of this team in these days", "PUT",
                "/hr/teams/" + id + "/members/" + first, body("startDate", today.minusDays(60).toString(), "endDate", null));
        refused(400, "The last day is before the first day", "PUT", "/hr/teams/" + id + "/members/" + first,
                body("startDate", today.toString(), "endDate", today.minusDays(1).toString()));

        ok(201, "POST", "/hr/teams", body("name", "Second " + sfx(), "leaderId", p));
        ok(200, "DELETE", "/hr/teams/" + id + "/members/" + first, null);
    }

    @Test
    @DisplayName("the leader cannot be taken off the team; a new leader joins it today")
    void leader() {
        String a = employee("Ann");
        String b = employee("Bob");
        JsonNode t = ok(201, "POST", "/hr/teams", body("name", "Lead " + sfx(), "leaderId", a));
        String id = t.get("id").asString();
        String entry = member(t, a).get("id").asString();
        String message = "This person leads the team. Choose another leader first";
        refused(400, message, "DELETE", "/hr/teams/" + id + "/members/" + entry, null);
        refused(400, message, "PUT", "/hr/teams/" + id + "/members/" + entry, body("startDate", null, "endDate",
                demoToday().toString()));
        t = ok(200, "PUT", "/hr/teams/" + id, body("name", t.get("name").asString(), "leaderId", b, "isActive", true));
        assertThat(member(t, b).get("startDate").asString()).isEqualTo(demoToday().toString());
        assertThat(t.get("code").asString()).as("the code stays when the form leaves it empty").startsWith("TM-");
        ok(200, "DELETE", "/hr/teams/" + id + "/members/" + entry, null);
    }

    @Test
    @DisplayName("codes are unique whatever their case; unknown people, departments and teams are refused")
    void refusals() {
        String code = "Fin-" + sfx();
        String id = ok(201, "POST", "/hr/teams", body("code", code, "name", "One")).get("id").asString();
        refused(409, "Team code \"" + code.toLowerCase() + "\" already exists", "POST", "/hr/teams",
                body("code", code.toLowerCase(), "name", "Two"));
        refused(404, "Employee not found", "POST", "/hr/teams", body("name", "X", "leaderId", "nobody"));
        refused(404, "Department not found", "POST", "/hr/teams", body("name", "X", "departmentId", "nowhere"));
        refused(404, "Employee not found", "POST", "/hr/teams/" + id + "/members", body("employeeIds", List.of("nobody")));
        refused(404, "Team not found", "GET", "/hr/teams/nothing", null);
        assertThat(as("POST", "/hr/teams", body("name", " ")).status()).isEqualTo(400);
        ok(200, "DELETE", "/hr/teams/" + id, null);
        refused(404, "Team not found", "GET", "/hr/teams/" + id, null);
    }

    @Test
    @DisplayName("another company neither sees nor changes a team, and cannot use its people")
    void tenancy() {
        String lead = employee("Tia");
        String id = ok(201, "POST", "/hr/teams", body("name", "Ours " + sfx(), "leaderId", lead)).get("id").asString();
        assertThat(call("GET", "/hr/teams/" + id, null, otherToken).status()).isEqualTo(404);
        assertThat(call("GET", "/hr/teams?search=Ours", null, otherToken).body().get("meta").get("total").asInt()).isZero();
        assertThat(call("PUT", "/hr/teams/" + id, body("name", "Theirs"), otherToken).status()).isEqualTo(404);
        assertThat(call("DELETE", "/hr/teams/" + id, null, otherToken).status()).isEqualTo(404);
        assertThat(call("POST", "/hr/teams", body("name", "Theirs", "leaderId", lead), otherToken).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("every route of the teams and the attendance check asks for a permission")
    void access() {
        assertThat(assertAuthorizationMatrix(HrTeamController.class)).isEqualTo(12);
    }

    // ---- line managers ------------------------------------------------------------------------------------------

    @Test
    @DisplayName("ORG-9: nobody reports to themselves, and a circle over several people is refused")
    void circles() {
        String top = employee("Top");
        String middle = employee("Middle", "supervisorId", top);
        String base = employee("Base", "supervisorId", middle);
        refused(400, "An employee cannot be their own line manager", "PATCH", "/hr/employees/" + top,
                body("supervisorId", top));
        refused(400, "This person already reports to the employee, directly or through others. Choose another line manager",
                "PATCH", "/hr/employees/" + top, body("supervisorId", base));
        refused(404, "Line manager not found", "PATCH", "/hr/employees/" + base, body("supervisorId", "nobody"));
        ok(200, "PATCH", "/hr/employees/" + base, body("supervisorId", top));
        JsonNode cleared = ok(200, "PATCH", "/hr/employees/" + base, body("supervisorId", ""));
        assertThat(cleared.get("supervisorId").isNull()).as("an empty value means nobody").isTrue();
    }

    @Test
    @DisplayName("the employee form keeps the branch; lists show branch, line manager and department manager")
    void branchAndManagers() {
        String branch = jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " ORDER BY code LIMIT 1").param(demoOrg).query(String.class).single();
        String dept = department("Stores");
        String boss = employee("Bianca", "departmentId", dept);
        String e = employee("Emil", "departmentId", dept, "branchId", branch, "supervisorId", boss);
        refused(404, "Branch not found", "PATCH", "/hr/employees/" + e, body("branchId", "nowhere"));
        JsonNode row = ok(200, "GET", "/hr/employees?branchId=" + branch + "&supervisorId=" + boss, null).get("rows").get(0);
        assertThat(row.get("id").asString()).isEqualTo(e);
        assertThat(row.get("branch").get("id").asString()).isEqualTo(branch);
        assertThat(row.get("supervisor").get("firstName").asString()).isEqualTo("Bianca");
        ok(200, "PATCH", "/hr/departments/" + dept, body("managerId", boss));
        JsonNode d = ok(200, "GET", "/hr/departments?take=200", null).get("rows").valueStream()
                .filter(x -> x.get("id").asString().equals(dept)).findFirst().orElseThrow();
        assertThat(d.get("manager").get("firstName").asString()).isEqualTo("Bianca");
        ok(200, "PATCH", "/hr/employees/" + e, body("branchId", ""));
        assertThat(ok(200, "GET", "/hr/employees/" + e, null).get("branchId").isNull()).isTrue();
    }

    @Test
    @DisplayName("lists honour the page size the web asks for, so nobody after the 50th is out of reach")
    void pages() {
        String dept = department("Many");
        jdbc.sql("INSERT INTO \"HrEmployee\" (id, \"organizationId\", \"employeeCode\", \"firstName\", \"lastName\","
                        + " \"departmentId\", \"updatedAt\") SELECT gen_random_uuid()::text, ?, 'PG-' || ? || lpad(n::text, 3,"
                        + " '0'), 'Person', 'Nr ' || n, ?, now() FROM generate_series(1, 120) n")
                .params(demoOrg, sfx(), dept).update();
        String path = "/hr/employees?departmentId=" + dept;
        assertThat(ok(200, "GET", path, null).get("rows").size()).as("as before without a size").isEqualTo(50);
        JsonNode all = ok(200, "GET", path + "&pageSize=200", null);
        assertThat(all.get("rows").size()).isEqualTo(120);
        JsonNode third = ok(200, "GET", path + "&pageSize=50&page=3", null);
        assertThat(third.get("rows").size()).isEqualTo(20);
        assertThat(third.get("total").asInt()).isEqualTo(120);
        assertThat(ok(200, "GET", path + "&take=10&skip=115", null).get("rows").size()).as("take and skip still win")
                .isEqualTo(5);
        assertThat(ok(200, "GET", path + "&search=Person%20Nr%20117", null).get("rows").size()).as("the full name")
                .isEqualTo(1);
    }

    // ---- sales teams --------------------------------------------------------------------------------------------

    @Test
    @DisplayName("ORG-4: a sales team brings its organisation team: name, leader, members, department, active or not")
    void salesTeam() {
        String dept = department("Sales");
        String[] lead = withLogin("Lena", "departmentId", dept);
        String[] rep = withLogin("Rick", "departmentId", dept);
        String[] late = withLogin("Nora", "departmentId", dept);
        String name = "North " + sfx();
        String crm = ok(201, "POST", "/crm/config/teams", body("name", name, "leaderId", lead[1], "memberIds",
                List.of(rep[1]), "departmentId", dept)).get("id").asString();
        JsonNode t = linked(crm);
        assertThat(t.get("name").asString()).isEqualTo(name);
        assertThat(t.get("code").asString()).matches("ST-\\d{3,}");
        assertThat(t.get("salesTeamId").asString()).isEqualTo(crm);
        assertThat(t.get("leader").get("id").asString()).isEqualTo(lead[0]);
        assertThat(t.get("department").get("id").asString()).isEqualTo(dept);
        assertThat(members(t)).containsExactlyInAnyOrder(lead[0], rep[0]);
        assertThat(member(t, rep[0]).get("startDate").isNull()).as("the first people count since the beginning").isTrue();

        ok(200, "POST", "/crm/config/teams/" + crm + "/members", body("userId", late[1], "role", "member"));
        t = linked(crm);
        assertThat(member(t, late[0]).get("startDate").asString()).isEqualTo(demoToday().toString());

        // taken off the same day: never was a member; the colleague from the beginning gets a last day
        ok(200, "PATCH", "/crm/config/teams/" + crm, body("memberIds", List.of(), "name", name + " 2", "isActive", false));
        t = linked(crm);
        assertThat(t.get("name").asString()).isEqualTo(name + " 2");
        assertThat(t.get("isActive").asBoolean()).isFalse();
        assertThat(members(t)).containsExactly(lead[0]);
        assertThat(member(t, rep[0]).get("endDate").asString()).isEqualTo(demoToday().minusDays(1).toString());
        assertThat(t.get("members").toString()).doesNotContain(late[0]);

        // and back again: the membership goes on instead of starting anew
        ok(200, "PATCH", "/crm/config/teams/" + crm, body("memberIds", List.of(rep[1])));
        JsonNode back = member(linked(crm), rep[0]);
        assertThat(back.get("startDate").isNull()).isTrue();
        assertThat(back.get("endDate").isNull()).isTrue();

        ok(200, "DELETE", "/crm/config/teams/" + crm + "/members/" + rep[1], null);
        assertThat(members(linked(crm))).containsExactly(lead[0]);
    }

    @Test
    @DisplayName("ORG-4: a linked team is read-only in HR; deleting the sales team keeps it, inactive, for the past")
    void linkedReadOnly() {
        String[] lead = withLogin("Lars");
        String crm = ok(201, "POST", "/crm/config/teams", body("name", "South " + sfx(), "leaderId", lead[1])).get("id")
                .asString();
        JsonNode t = linked(crm);
        String id = t.get("id").asString();
        String entry = member(t, lead[0]).get("id").asString();
        String message = "This team is managed on the Sales Teams screen";
        refused(400, message, "PUT", "/hr/teams/" + id, body("name", "Mine"));
        refused(400, message, "DELETE", "/hr/teams/" + id, null);
        refused(400, message, "POST", "/hr/teams/" + id + "/members", body("employeeIds", List.of(lead[0])));
        refused(400, message, "PUT", "/hr/teams/" + id + "/members/" + entry, body());
        refused(400, message, "DELETE", "/hr/teams/" + id + "/members/" + entry, null);

        ok(200, "DELETE", "/crm/config/teams/" + crm, null);
        JsonNode kept = ok(200, "GET", "/hr/teams/" + id, null);
        assertThat(kept.get("isActive").asBoolean()).isFalse();
        assertThat(kept.get("salesTeamId").isNull()).isTrue();
        assertThat(members(kept)).containsExactly(lead[0]);
        assertThat(ok(200, "PUT", "/hr/teams/" + id, body("name", "Ours now", "leaderId", lead[0])).get("name").asString())
                .isEqualTo("Ours now");
    }

    @Test
    @DisplayName("ORG-4: a sales team member without an employee record is shown as left out, and joins when linked")
    void withoutEmployee() {
        String user = createUser(demoOrg, "norec-" + sfx() + "@demo.test", "Team@12345", null);
        String crm = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CrmTeam\" (id, \"organizationId\", name, \"memberIds\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " now())").params(crm, demoOrg, "Old " + sfx(), new String[] {user}).update();
        ok(200, "PATCH", "/crm/config/teams/" + crm, body("description", "touched"));
        JsonNode t = linked(crm);
        assertThat(members(t)).isEmpty();
        assertThat(t.get("withoutEmployee").size()).isEqualTo(1);

        String employee = employee("Newly");
        ok(201, "POST", "/hr/employees/" + employee + "/link-user", Map.of("userId", user));
        t = linked(crm);
        assertThat(members(t)).containsExactly(employee);
        assertThat(t.get("withoutEmployee").size()).isZero();
        ok(200, "DELETE", "/hr/employees/" + employee + "/link-user", null);
        assertThat(members(linked(crm))).isEmpty();
    }

    @Test
    @DisplayName("a sales team that is refused changes no organisation team")
    void oneTransaction() {
        String[] lead = withLogin("Otto");
        String crm = ok(201, "POST", "/crm/config/teams", body("name", "One " + sfx(), "leaderId", lead[1])).get("id")
                .asString();
        String before = linked(crm).toString();
        String stranger = createUser(demoOrg, "stranger-" + sfx() + "@demo.test", "Team@12345", null);
        assertThat(as("PATCH", "/crm/config/teams/" + crm, body("name", "Changed", "memberIds",
                Arrays.asList(lead[1], stranger))).status()).isEqualTo(400);
        assertThat(linked(crm).toString()).isEqualTo(before);
    }
}
