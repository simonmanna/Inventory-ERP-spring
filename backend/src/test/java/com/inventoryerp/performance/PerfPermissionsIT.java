package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Who may do what in the module and that a company can change it (docs/spec/performance.md SEC-1, SEC-9, APR-4, APR-5,
 * APR-13, APR-14): at first administrators may do everything, also approve their own proposals.
 */
class PerfPermissionsIT extends PerfTestSupport {

    static final String PERMISSIONS = "/performance/permissions";
    static final String OWN = "You prepared this document or answer for it, so somebody else has to decide";
    static final List<String> ALL = List.of("performance:self", "performance:read", "performance:manage",
            "performance:manage_all", "performance:approve", "performance:approve_own", "performance:configure");

    String units;
    LocalDate month;

    @BeforeAll
    void fixtures() {
        units = kpi("Units sold", "sum", "number");
        month = today.minusMonths(1).withDayOfMonth(1);
    }

    List<Map<String, Object>> goals() {
        return List.of(goal(units, 100));
    }

    static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    /** What a role may do in the module from now on. */
    JsonNode permit(String roleId, List<String> permissions) {
        return find(req(boss, 200, "PUT", PERMISSIONS, body("roles", List.of(body("id", roleId, "permissions", permissions)))),
                "id", roleId);
    }

    /** Every role as it is in {@code rows}, without one permission. */
    static List<Map<String, Object>> allBut(JsonNode rows, String permission) {
        return rows.valueStream().map(r -> body("id", r.get("id").asString(), "permissions",
                strings(r.get("permissions")).stream().filter(k -> !k.equals(permission)).toList())).toList();
    }

    List<String> rights(String roleId) {
        return strings(req(boss, 200, "GET", "/roles/" + roleId, null).get("permissions"));
    }

    // ---- at first: administrators do everything ------------------------------------------------------------------------

    @Test
    @DisplayName("APR-4, APR-13, APR-14: an administrator alone prepares, submits and approves at every level")
    void administratorAlone() {
        JsonNode s = req(boss, 200, "GET", "/performance/settings", null);
        req(boss, 200, "PUT", "/performance/settings", PerfScorecardIT.settings(s, "generalManagerId", grace.employeeId()));
        String depot = department("Depot"); // it has no manager, so the rule for its people names nobody
        P olga = person("Olga", depot, null, staffRole);
        for (Map<String, Object> owner : List.of(body("level", "employee", "id", olga.employeeId()),
                body("level", "team", "id", field), body("level", "department", "id", sales),
                body("level", "company", "id", null))) {
            String level = (String) owner.get("level");
            String id = draft(boss, level, (String) owner.get("id"), "month", month, goals()).get("id").asString();
            JsonNode submitted = act(boss, id, "submit");
            assertThat(strings(submitted.get("actions"))).as(level).contains("decide", "withdraw");
            assertThat(approve(boss, id).get("status").asString()).as(level).isEqualTo("active");
            JsonNode decision = card(boss, id).get("approvals").get(0).get("decisions").get(0);
            assertThat(decision.get("own").asBoolean()).as("the history says that it was their own").isTrue();
        }
    }

    @Test
    @DisplayName("LIF-1, LIF-6: the same administrator takes a scorecard to its end and opens it again")
    void administratorToTheEnd() {
        String id = draft(boss, "employee", brian.employeeId(), "month", month, goals()).get("id").asString();
        act(boss, id, "submit");
        JsonNode card = approve(boss, id);
        enter(boss, goalId(card, 0), month.plusDays(3), 100);
        night();
        assertThat(act(boss, id, "evaluation/submit").get("status").asString()).isEqualTo("evaluated");
        JsonNode closed = approve(boss, id);
        assertThat(closed.get("status").asString()).isEqualTo("closed");
        assertThat(act(boss, id, "reopen", "reason", "One sale was missing").get("status").asString()).isEqualTo("review");
    }

    // ---- the permission to approve -------------------------------------------------------------------------------------

    @Test
    @DisplayName("APR-14, SEC-2: performance:approve decides beside the department manager and opens only what it decides on")
    void permissionToApprove() {
        P carla = login("Carla", role("Checker", "performance:approve"));
        JsonNode other = active("month", month.minusMonths(1), goals());
        refused(carla, 404, "Scorecard not found", "GET", CARDS + "/" + other.get("id").asString(), null);

        String id = draft(lena, "employee", alice.employeeId(), "month", month, goals()).get("id").asString();
        refused(carla, 404, "Scorecard not found", "GET", CARDS + "/" + id, null);
        act(lena, id, "submit");
        assertThat(strings(card(carla, id).get("actions"))).containsExactly("decide");
        assertThat(texts(req(carla, 200, "GET", "/performance/me", null).get("decide"), "id")).contains(id);
        assertThat(card(samuel, id).get("actions").toString()).contains("decide");
        assertThat(approve(carla, id).get("status").asString()).isEqualTo("active");
        assertThat(card(lena, id).get("approvals").get(0).get("decisions").get(0).get("own").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("APR-4: without performance:approve_own an approver's own proposal needs somebody else; ticking it is enough")
    void ownProposals() {
        String role = role("Head of HR", "performance:manage_all", "performance:approve", "product:read");
        P paula = login("Paula", role);
        P nils = person("Nils", sales, lena, staffRole);
        String id = draft(paula, "employee", nils.employeeId(), "month", month, goals()).get("id").asString();
        JsonNode waiting = act(paula, id, "submit");
        assertThat(strings(waiting.get("actions"))).doesNotContain("decide");
        Res own = decide(paula, waiting, "approved", null);
        assertThat(own.status()).isEqualTo(400);
        assertThat(own.body().get("message").asString()).isEqualTo(OWN);

        permit(role, List.of("performance:manage_all", "performance:approve", "performance:approve_own"));
        assertThat(strings(card(paula, id).get("actions"))).contains("decide");
        assertThat(approve(paula, id).get("status").asString()).isEqualTo("active");
        assertThat(rights(role)).as("everything else stays").contains("product:read");
    }

    @Test
    @DisplayName("APR-5: taken away from the administrators too, nobody stands in for a missing department manager")
    void nobodyLeft() {
        String depot = department("Yard");
        P omar = person("Omar", depot, null, staffRole);
        String id = draft(boss, "employee", omar.employeeId(), "month", month, goals()).get("id").asString();
        String company = draft(boss, "department", sales, "year", month, goals()).get("id").asString();
        JsonNode before = req(boss, 200, "GET", PERMISSIONS, null); // the other tests gave it to roles of their own
        req(boss, 200, "PUT", PERMISSIONS, body("roles", allBut(before, "performance:approve")));
        try {
            for (String card : List.of(id, company)) {
                Res r = call("POST", CARDS + "/" + card + "/submit", body("version", card(boss, card).get("version").asInt()),
                        boss.token());
                assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
                assertThat(r.body().get("message").asString()).startsWith("Nobody can approve this yet.");
            }
            JsonNode grid = req(boss, 200, "GET", "/performance/approval-setup", null);
            assertThat(texts(grid.get("approvers"), "name")).doesNotContain("T");
            JsonNode cell = grid.get("cells").valueStream().filter(c -> "company".equals(c.get("level").asString()))
                    .findFirst().orElseThrow();
            assertThat(cell.get("problem").asString()).contains("nobody can give one");
        } finally {
            req(boss, 200, "PUT", PERMISSIONS, body("roles", allBut(before, null)));
        }
        act(boss, id, "submit");
        assertThat(approve(boss, id).get("status").asString()).isEqualTo("active");
    }

    // ---- changing them -------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("SEC-9: every role with what it may do here; a change counts at once and touches nothing else of the role")
    void roles() {
        JsonNode rows = req(boss, 200, "GET", PERMISSIONS, null);
        JsonNode admin = find(rows, "name", "Administrator");
        assertThat(strings(admin.get("permissions"))).isEqualTo(ALL);
        assertThat(admin.get("users").asInt()).isEqualTo(1);

        String helper = role("Helper", "product:read", "performance:configure", "hr:read");
        P hugo = person("Hugo", sales, lena, helper);
        assertThat(call("GET", "/performance/me", null, hugo.token()).status()).isEqualTo(403);
        // sent in any order, kept in the order of the list
        JsonNode changed = permit(helper, List.of("performance:read", "performance:self"));
        assertThat(strings(changed.get("permissions"))).containsExactly("performance:self", "performance:read");
        assertThat(changed.get("users").asInt()).isEqualTo(1);
        assertThat(rights(helper)).containsExactlyInAnyOrder("product:read", "hr:read", "performance:self",
                "performance:read");
        req(hugo, 200, "GET", "/performance/me", null);
        assertThat(call("GET", "/performance/settings", null, hugo.token()).status()).as("taken away").isEqualTo(403);
        assertThat(updates(helper)).isEqualTo(1);
        permit(helper, List.of("performance:self", "performance:read"));
        assertThat(updates(helper)).as("nothing changed, nothing recorded").isEqualTo(1);
        permit(helper, List.of());
        assertThat(rights(helper)).containsExactlyInAnyOrder("product:read", "hr:read");
    }

    long updates(String roleId) {
        return jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity = 'Role' AND"
                + " \"entityId\" = ? AND action = 'update'").params(otherOrg, roleId).query(Long.class).single();
    }

    @Test
    @DisplayName("SEC-9: only permissions of this module, only roles of this company, all or nothing")
    void refusedChanges() {
        String helper = role("Aide", "product:read");
        for (String key : List.of("user:create", "performance:fly")) {
            refused(boss, 400, "Not a permission of Performance & Goals: " + key, "PUT", PERMISSIONS, body("roles",
                    List.of(body("id", helper, "permissions", List.of("performance:self", key)))));
        }
        String foreign = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Administrator'")
                .param(demoOrg).query(String.class).single();
        refused(boss, 404, "Role " + foreign + " not found", "PUT", PERMISSIONS, body("roles", List.of(
                body("id", helper, "permissions", List.of("performance:self")),
                body("id", foreign, "permissions", List.of()))));
        assertThat(rights(helper)).containsExactly("product:read");
        assertThat(texts(req(boss, 200, "GET", PERMISSIONS, null), "id")).doesNotContain(foreign);
        assertThat(call("PUT", PERMISSIONS, body("roles", List.of()), boss.token()).status()).isEqualTo(400);

        P configurer = login("Con", role("Configurer", "performance:configure"));
        req(configurer, 200, "GET", PERMISSIONS, null);
        refused(configurer, 403, "Missing required permission(s): performance:configure, role:update", "PUT", PERMISSIONS,
                body("roles", List.of(body("id", helper, "permissions", ALL))));
        assertThat(call("GET", PERMISSIONS, null, lena.token()).status()).isEqualTo(403);
    }
}
