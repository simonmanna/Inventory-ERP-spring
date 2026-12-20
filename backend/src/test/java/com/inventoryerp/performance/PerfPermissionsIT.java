package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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

    /** Gives and takes permissions of the module; answers the role as the list shows it afterwards. */
    JsonNode change(String roleId, List<String> add, List<String> remove) {
        return find(req(boss, 200, "PATCH", PERMISSIONS, body("roles", List.of(body("id", roleId, "add", add, "remove",
                remove)))), "id", roleId);
    }

    /** The same for several roles; {@code how} is add or remove. */
    static Map<String, Object> each(List<String> roleIds, String how, String permission) {
        return body("roles", roleIds.stream().map(id -> body("id", id, how, List.of(permission))).toList());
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

        change(role, List.of("performance:approve_own"), List.of());
        assertThat(strings(card(paula, id).get("actions"))).contains("decide");
        assertThat(approve(paula, id).get("status").asString()).isEqualTo("active");
        assertThat(rights(role)).as("everything else stays").contains("product:read");
    }

    @Test
    @DisplayName("APR-4: the history calls it their own proposal too when somebody who stands in for them approved it")
    void ownProposalThroughADelegate() {
        P ann = login("Ann", role("Head of office", "performance:manage_all", "performance:approve", "performance:approve_own"));
        P dan = person("Dan", sales, lena, staffRole);
        P nina = person("Nina", sales, lena, staffRole);
        req(ann, 201, "POST", "/approvals/delegations", body("delegateId", dan.userId(), "startDate", today.toString(),
                "endDate", today.plusDays(3).toString(), "entityTypes", List.of(TARGETS), "reason", "Leave"));
        String id = draft(ann, "employee", nina.employeeId(), "month", month, goals()).get("id").asString();
        act(ann, id, "submit");
        assertThat(approve(dan, id).get("status").asString()).isEqualTo("active");
        JsonNode decision = card(ann, id).get("approvals").get(0).get("decisions").get(0);
        assertThat(decision.get("onBehalfOf").isNull()).isFalse();
        assertThat(decision.get("own").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("SEC-1, APR-4: who answers for a scorecard reopens or cancels it only with performance:approve_own")
    void undoingOnesOwn() {
        String role = role("Checked checker", "performance:self", "performance:approve");
        P eve = person("Eve", sales, lena, role);
        String done = closed(eve, units, month, 400).get("id").asString();
        String running = active(eve, "month", today, goals()).get("id").asString();
        for (String[] c : new String[][] {{done, "reopen"}, {running, "cancel"}}) {
            JsonNode card = card(eve, c[0]);
            assertThat(strings(card.get("actions"))).doesNotContain(c[1]);
            refused(eve, 403, "You answer for this scorecard, so somebody else has to do this", "POST", CARDS + "/" + c[0]
                    + "/" + c[1], body("version", card.get("version").asInt(), "reason", "It looks bad"));
        }
        change(role, List.of("performance:approve_own"), List.of());
        assertThat(strings(card(eve, done).get("actions"))).contains("reopen");
        assertThat(act(eve, done, "reopen", "reason", "One sale was missing").get("status").asString()).isEqualTo("review");
        assertThat(act(eve, running, "cancel", "reason", "Wrong month").get("status").asString()).isEqualTo("cancelled");
    }

    @Test
    @DisplayName("SEC-4, APR-14: somebody limited to branches decides where a rule names them, not through the permission")
    void limitedToBranches() {
        P bea = login("Bea", role("Branch head", "performance:approve", "performance:approve_own"));
        String branch = jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?,"
                + " ?, 'South', now()) RETURNING id").params("perf-" + sfx(), otherOrg, "S" + sfx()).query(String.class)
                .single();
        String limit = "perf-" + sfx();
        jdbc.sql("INSERT INTO \"UserDataScope\" (id, \"organizationId\", \"userId\", \"branchId\") VALUES (?, ?, ?, ?)")
                .params(limit, otherOrg, bea.userId(), branch).update();
        LocalDate earlier = month.minusMonths(2);
        String byRule = draft(lena, "employee", brian.employeeId(), "month", earlier, goals()).get("id").asString();
        String byPermission = draft(boss, "department", sales, "month", earlier, goals()).get("id").asString();
        JsonNode first = act(lena, byRule, "submit");
        JsonNode second = act(boss, byPermission, "submit");
        for (JsonNode waiting : List.of(first, second)) {
            refused(bea, 404, "Scorecard not found", "GET", CARDS + "/" + waiting.get("id").asString(), null);
            assertThat(decide(bea, waiting, "approved", null).status()).isEqualTo(400);
        }
        assertThat(req(bea, 200, "GET", "/approvals/summary", null).get("awaitingMe").asInt()).isZero();
        String name = jdbc.sql("SELECT email FROM \"User\" WHERE id = ?").param(bea.userId()).query(String.class).single();
        assertThat(texts(req(boss, 200, "GET", "/performance/approval-setup", null).get("approvers"), "id"))
                .contains(boss.userId()).doesNotContain(bea.userId());

        // named by a rule, they see and decide it
        req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(cell("department", TARGETS, "approver",
                "user", "userIds", List.of(bea.userId())))));
        try {
            assertThat(approve(bea, byPermission).get("status").asString()).as(name).isEqualTo("active");
        } finally {
            req(boss, 200, "PUT", "/performance/approval-setup", body("cells", List.of(cell("department", TARGETS,
                    "approver", "permission"))));
        }
        // without the limit the permission is enough
        jdbc.sql("DELETE FROM \"UserDataScope\" WHERE id = ?").param(limit).update();
        assertThat(approve(bea, byRule).get("status").asString()).isEqualTo("active");
    }

    @Test
    @DisplayName("APR-5: taken away from the administrators too, nobody stands in for a missing department manager")
    void nobodyLeft() {
        String depot = department("Yard");
        P omar = person("Omar", depot, null, staffRole);
        String id = draft(boss, "employee", omar.employeeId(), "month", month, goals()).get("id").asString();
        String company = draft(boss, "department", sales, "year", month, goals()).get("id").asString();
        List<String> holders = req(boss, 200, "GET", PERMISSIONS, null).valueStream() // other tests made roles with it
                .filter(r -> strings(r.get("permissions")).contains("performance:approve"))
                .map(r -> r.get("id").asString()).toList();
        req(boss, 200, "PATCH", PERMISSIONS, each(holders, "remove", "performance:approve"));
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
            req(boss, 200, "PATCH", PERMISSIONS, each(holders, "add", "performance:approve"));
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
        // sent in any order, shown in the order of the list
        JsonNode changed = change(helper, List.of("performance:read", "performance:self"), List.of("performance:configure"));
        assertThat(strings(changed.get("permissions"))).containsExactly("performance:self", "performance:read");
        assertThat(changed.get("users").asInt()).isEqualTo(1);
        assertThat(rights(helper)).containsExactlyInAnyOrder("product:read", "hr:read", "performance:self",
                "performance:read");
        req(hugo, 200, "GET", "/performance/me", null);
        assertThat(call("GET", "/performance/settings", null, hugo.token()).status()).as("taken away").isEqualTo(403);
        assertThat(updates(helper)).isEqualTo(1);
        change(helper, List.of("performance:self"), List.of("performance:manage"));
        assertThat(updates(helper)).as("nothing changed, nothing recorded").isEqualTo(1);
        change(helper, List.of(), List.of("performance:self", "performance:read"));
        assertThat(rights(helper)).containsExactlyInAnyOrder("product:read", "hr:read");
    }

    @Test
    @DisplayName("SEC-9: what one person changes never undoes what another one changed in the meantime")
    void meanwhile() {
        String role = role("Shared", "product:read", "performance:self", "performance:approve_own");
        change(role, List.of(), List.of("performance:approve_own"));
        // somebody whose list is older still sees the tick, and adds another one
        change(role, List.of("performance:read"), List.of());
        assertThat(rights(role)).containsExactlyInAnyOrder("product:read", "performance:self", "performance:read");

        for (int i = 0; i < 5; i++) { // two at the same moment, on the same role
            CompletableFuture<Integer> one = CompletableFuture.supplyAsync(() -> call("PATCH", PERMISSIONS, body("roles",
                    List.of(body("id", role, "add", List.of("performance:manage")))), boss.token()).status());
            CompletableFuture<Integer> two = CompletableFuture.supplyAsync(() -> call("PATCH", PERMISSIONS, body("roles",
                    List.of(body("id", role, "remove", List.of("performance:read")))), boss.token()).status());
            assertThat(List.of(one.join(), two.join())).containsExactly(200, 200);
            assertThat(rights(role)).containsExactlyInAnyOrder("product:read", "performance:self", "performance:manage");
            change(role, List.of("performance:read"), List.of("performance:manage"));
        }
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
            for (String how : List.of("add", "remove")) {
                refused(boss, 400, "Not a permission of Performance & Goals: " + key, "PATCH", PERMISSIONS, body("roles",
                        List.of(body("id", helper, how, List.of("performance:self", key)))));
            }
        }
        String foreign = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Administrator'")
                .param(demoOrg).query(String.class).single();
        refused(boss, 404, "Role " + foreign + " not found", "PATCH", PERMISSIONS, body("roles", List.of(
                body("id", helper, "add", List.of("performance:self")),
                body("id", foreign, "remove", List.of("performance:self")))));
        assertThat(rights(helper)).containsExactly("product:read");
        assertThat(texts(req(boss, 200, "GET", PERMISSIONS, null), "id")).doesNotContain(foreign);
        assertThat(call("PATCH", PERMISSIONS, body("roles", List.of()), boss.token()).status()).isEqualTo(400);

        P configurer = login("Con", role("Configurer", "performance:configure"));
        req(configurer, 200, "GET", PERMISSIONS, null);
        refused(configurer, 403, "Missing required permission(s): performance:configure, role:update", "PATCH", PERMISSIONS,
                body("roles", List.of(body("id", helper, "add", ALL))));
        assertThat(call("GET", PERMISSIONS, null, lena.token()).status()).isEqualTo(403);
    }
}
