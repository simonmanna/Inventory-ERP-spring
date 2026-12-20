package com.inventoryerp.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S061 amendment of 2026-12-19: an approval rule that is incomplete, broken or removed never lets a request
 * through. Every case checks the same three people: somebody who is signed in but has no approval permission, the
 * requester (who holds every permission), and a rule administrator. Runs on the other organization of the suite.
 */
class ApprovalFailClosedIT extends ApiTestSupport {

    static final String NOBODY = "Nobody can approve this request";
    static final String SELF = "You cannot approve a request you created";

    String allPermissions;
    /** Raises every request; holds every permission, so only the "not your own request" rule can stop them. */
    User maker;
    /** Holds every permission: writes the rules, and is the second rule administrator. */
    User admin;
    /** Signed in, no approval permission at all. */
    User bystander;
    /** Holds approvals:decide and nothing else. */
    User decider;
    /** Holds approvals:manage and nothing else. */
    User ruleAdmin;

    record User(String token, String id) {}

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @BeforeAll
    void fixtures() {
        allPermissions = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ?").param(otherOrg)
                .query(String.class).single();
        maker = user(allPermissions);
        admin = user(allPermissions);
        bystander = user(role("product:read"));
        decider = user(role("approvals:decide"));
        ruleAdmin = user(role("approvals:manage"));
    }

    String role(String... permissions) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(id, otherOrg, "FC-" + id, permissions).update();
        return id;
    }

    User user(String roleId) {
        String email = "closed-" + sfx() + "@other.test";
        String id = createUser(otherOrg, email, "Closed@12345", roleId);
        return new User(login(otherOrgCode, email, "Closed@12345"), id);
    }

    JsonNode okAs(User u, int status, String method, String path, Object body) {
        Res r = call(method, path, body, u.token());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    static Map<String, Object> step(int order, String... permissions) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("stepOrder", order);
        s.put("name", "Stage " + order);
        s.put("approverPermissions", Arrays.asList(permissions));
        s.put("requiredCount", 1);
        return s;
    }

    static Map<String, Object> with(Map<String, Object> step, Object... keyValues) {
        for (int i = 0; i < keyValues.length; i += 2) {
            step.put((String) keyValues[i], keyValues[i + 1]);
        }
        return step;
    }

    @SafeVarargs
    final String rule(String type, Map<String, Object>... steps) {
        return okAs(admin, 201, "POST", "/approval-workflows", Map.of("name", "Rule " + sfx(), "entityType", type,
                "steps", List.of(steps))).get("id").asString();
    }

    /** Files a request as {@code u}; fails when the engine lets the document pass without one. */
    String request(User u, String type, Map<String, Object> snapshot) {
        JsonNode r = fileApproval(otherOrg, u.id(), type, snapshot);
        assertThat(r).as("a request was opened").isNotNull();
        return r.get("id").asString();
    }

    Res decide(User u, String id, String status) {
        return call("POST", "/approvals/" + id + "/decide", Map.of("status", status, "comment", "test"), u.token());
    }

    void refused(User u, String id, String status, String message) {
        Res r = decide(u, id, status);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).startsWith(message);
        assertThat(status(id)).as("the request is still waiting").isEqualTo("pending");
    }

    String status(String id) {
        return okAs(admin, 200, "GET", "/approvals/" + id, null).get("status").asString();
    }

    JsonNode timeline(User u, String id) {
        return okAs(u, 200, "GET", "/approvals/" + id + "/timeline", null);
    }

    /** Nobody approves, the screens say why, and only a rule administrator who did not ask for it sends it back. */
    void assertBlocked(String id, String reason) {
        for (User u : List.of(bystander, decider, ruleAdmin, admin)) {
            refused(u, id, "approved", NOBODY);
        }
        refused(maker, id, "approved", "");
        refused(maker, id, "rejected", "");
        refused(bystander, id, "rejected", NOBODY);
        refused(decider, id, "rejected", NOBODY);

        JsonNode seen = timeline(admin, id);
        assertThat(seen.get("canDecide").asBoolean()).isFalse();
        assertThat(seen.get("canSendBack").asBoolean()).isTrue();
        assertThat(seen.get("request").get("blocked").asString()).isEqualTo(reason);
        JsonNode current = currentStage(seen);
        assertThat(current.get("assignee").get("kind").asString()).isEqualTo("nobody");
        assertThat(current.get("assignee").get("reason").asString()).isEqualTo(reason);
        assertThat(timeline(decider, id).get("canSendBack").asBoolean()).isFalse();
        assertThat(timeline(maker, id).get("canSendBack").asBoolean()).isFalse();
    }

    static JsonNode currentStage(JsonNode timeline) {
        for (JsonNode s : timeline.get("stages")) {
            if ("current".equals(s.get("state").asString())) {
                return s;
            }
        }
        throw new AssertionError("no current stage in " + timeline.get("stages"));
    }

    void sendBack(String id) {
        assertThat(okAs(ruleAdmin, 201, "POST", "/approvals/" + id + "/decide", Map.of("status", "rejected",
                "comment", "The rule was incomplete")).get("status").asString()).isEqualTo("rejected");
    }

    String department(String managerEmployeeId) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"HrDepartment\" (id, \"organizationId\", code, name, \"managerId\", \"updatedAt\")"
                + " VALUES (?, ?, ?, 'Stores', ?, now())").params(id, otherOrg, "D-" + sfx(), managerEmployeeId).update();
        return id;
    }

    String employee(String userId) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"HrEmployee\" (id, \"organizationId\", \"employeeCode\", \"firstName\", \"userId\","
                + " \"updatedAt\") VALUES (?, ?, ?, 'T', ?, now())").params(id, otherOrg, "E-" + sfx(), userId)
                .update();
        return id;
    }

    void active(User u, boolean active) {
        jdbc.sql("UPDATE \"User\" SET \"isActive\" = ? WHERE id = ?").params(active, u.id()).update();
    }

    static List<String> ids(JsonNode list) {
        List<String> out = new ArrayList<>();
        list.forEach(n -> out.add(n.get("id").asString()));
        return out;
    }

    // ---- who may decide when a stage names no permission ---------------------------------------------------------

    @Test
    @DisplayName("a permission stage without a list takes holders of approvals:decide and nobody else")
    void emptyPermissionList() {
        String type = "fc_open_" + sfx();
        rule(type, step(1));
        String id = request(maker, type, Map.of("amount", 10));

        refused(bystander, id, "approved", "You are not allowed to decide on this step");
        refused(bystander, id, "rejected", "You are not allowed to decide on this step");
        refused(maker, id, "approved", SELF);
        assertThat(timeline(maker, id).get("canDecide").asBoolean()).isFalse();
        JsonNode assignee = currentStage(timeline(decider, id)).get("assignee");
        assertThat(assignee.get("permissions").get(0).asString()).isEqualTo("approvals:decide");

        assertThat(decide(decider, id, "approved").body().get("status").asString()).isEqualTo("approved");
    }

    @Test
    @DisplayName("the requester never decides, whatever the stage looks like")
    void requesterNeverDecides() {
        for (Map<String, Object> stage : List.of(step(1), step(1, "approvals:decide"),
                with(step(1, "approvals:decide"), "approverScope", "department_manager"),
                with(step(1, "approvals:decide"), "approverScope", "user", "approverUserIds", List.of(maker.id())),
                with(step(1, "approvals:decide"), "approverScope", "role", "approverRoleIds",
                        List.of(allPermissions)))) {
            String type = "fc_self_" + sfx();
            rule(type, stage);
            String id = request(maker, type, Map.of("amount", 10));
            refused(maker, id, "approved", "");
            assertThat(ids(okAs(maker, 200, "GET", "/approvals/inbox?entityType=" + type, null))).isEmpty();
        }
    }

    // ---- named approvers that resolve to nobody ------------------------------------------------------------------

    @Test
    @DisplayName("department head: none set, deactivated or the requester themself blocks the request until one is set")
    void departmentHead() {
        String type = "fc_head_" + sfx();
        rule(type, with(step(1), "approverScope", "department_manager"));

        String headless = department(null);
        String id = request(maker, type, Map.of("amount", 10, "departmentId", headless));
        assertBlocked(id, "no_department_head");
        // naming a head repairs it: the waiting request becomes theirs to decide
        jdbc.sql("UPDATE \"HrDepartment\" SET \"managerId\" = ? WHERE id = ?")
                .params(employee(bystander.id()), headless).update();
        refused(admin, id, "approved", "Only the department manager can decide on this step");
        assertThat(decide(bystander, id, "approved").body().get("status").asString()).isEqualTo("approved");

        assertBlocked(request(maker, type, Map.of("amount", 10)), "no_department_head"); // no department at all
        assertBlocked(request(maker, type, Map.of("amount", 10, "departmentId", department(employee(maker.id())))),
                "no_department_head");

        User left = user(allPermissions);
        String former = department(employee(left.id()));
        active(left, false);
        assertBlocked(request(maker, type, Map.of("amount", 10, "departmentId", former)), "no_department_head");
    }

    @Test
    @DisplayName("named users: the request is blocked while none of them can decide")
    void assignedUsers() {
        String type = "fc_user_" + sfx();
        User named = user(role("product:read"));
        rule(type, with(step(1), "approverScope", "user", "approverUserIds", List.of(named.id())));
        active(named, false);
        String id = request(maker, type, Map.of("amount", 10));
        assertBlocked(id, "no_assigned_user");
        active(named, true);
        assertThat(decide(named, id, "approved").body().get("status").asString()).isEqualTo("approved");
    }

    @Test
    @DisplayName("roles: a role nobody else holds blocks the request")
    void assignedRole() {
        String type = "fc_role_" + sfx();
        rule(type, with(step(1), "approverScope", "role", "approverRoleIds", List.of(role("product:read"))));
        assertBlocked(request(maker, type, Map.of("amount", 10)), "no_role_holder");
    }

    @Test
    @DisplayName("fallback: permissions chosen on a named stage decide when nobody resolves, and nobody else does")
    void chosenFallback() {
        String type = "fc_fallback_" + sfx();
        rule(type, with(step(1, "approvals:manage"), "approverScope", "department_manager"));
        String id = request(maker, type, Map.of("amount", 10, "departmentId", department(null)));
        refused(bystander, id, "approved", "You are not allowed to decide on this step");
        refused(decider, id, "approved", "You are not allowed to decide on this step");
        refused(maker, id, "approved", SELF);
        assertThat(decide(ruleAdmin, id, "approved").body().get("status").asString()).isEqualTo("approved");
    }

    // ---- rules that change or break ------------------------------------------------------------------------------

    @Test
    @DisplayName("a rule deleted while a request waits blocks the request; a rule administrator sends it back")
    void ruleDeleted() {
        String type = "fc_deleted_" + sfx();
        String rule = rule(type, step(1, "approvals:decide"));
        String id = request(maker, type, Map.of("amount", 10));
        okAs(admin, 200, "DELETE", "/approval-workflows/" + rule, null);
        assertBlocked(id, "rule_deleted");
        sendBack(id);
        assertThat(status(id)).isEqualTo("rejected");
    }

    @Test
    @DisplayName("a stage removed while a request waits at it blocks the request")
    void stageRemoved() {
        String type = "fc_stage_" + sfx();
        String rule = rule(type, step(1, "approvals:decide"), step(2, "approvals:decide"));
        String id = request(maker, type, Map.of("amount", 10));
        assertThat(decide(decider, id, "approved").body().get("currentStep").asInt()).isEqualTo(2);
        okAs(admin, 200, "PATCH", "/approval-workflows/" + rule, Map.of("steps", List.of(step(1, "approvals:decide"))));
        assertBlocked(id, "stage_missing");
        sendBack(id);
    }

    @Test
    @DisplayName("a matching rule without stages does not let the document through")
    void noStages() {
        String type = "fc_empty_" + sfx();
        String rule = rule(type, step(1, "approvals:decide"));
        jdbc.sql("DELETE FROM \"ApprovalStep\" WHERE \"workflowId\" = ?").param(rule).update();
        assertBlocked(request(maker, type, Map.of("amount", 10)), "stage_missing");

        JsonNode test = okAs(admin, 200, "POST", "/approval-workflows/simulate", Map.of("entityType", type,
                "snapshot", Map.of("amount", 10)));
        assertThat(test.get("needsApproval").asBoolean()).isTrue();
        assertThat(test.get("blocked").asString()).isEqualTo("stage_missing");
    }

    @Test
    @DisplayName("amount bands: above the last band is blocked, not waved through; below the first needs no approval")
    void aboveEveryBand() {
        String type = "fc_band_" + sfx();
        String rule = rule(type, with(step(1, "approvals:decide"), "minAmount", 100, "maxAmount", 1000));

        assertThat(fileApproval(otherOrg, maker.id(), type, Map.of("amount", 99)))
                .as("below the first band: no approval needed").isNull();
        refused(bystander, request(maker, type, Map.of("amount", 999)), "approved",
                "You are not allowed to decide on this step");

        String id = request(maker, type, Map.of("amount", 1000));
        assertBlocked(id, "stage_missing");
        JsonNode test = okAs(admin, 200, "POST", "/approval-workflows/simulate", Map.of("entityType", type,
                "snapshot", Map.of("amount", 1000)));
        assertThat(test.get("needsApproval").asBoolean()).isTrue();
        assertThat(test.get("blocked").asString()).isEqualTo("stage_missing");

        // repairing the band makes the waiting request decidable, at the first stage that now covers it
        okAs(admin, 200, "PATCH", "/approval-workflows/" + rule, Map.of("steps",
                List.of(with(step(1, "approvals:decide"), "minAmount", 100))));
        refused(bystander, id, "approved", "You are not allowed to decide on this step");
        JsonNode after = decide(decider, id, "approved").body();
        assertThat(after.get("status").asString()).isEqualTo("approved");
        assertThat(after.get("currentStep").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("a stage left out by its own conditions is still skipped, as the rule says")
    void leftOutOnPurpose() {
        String type = "fc_skip_" + sfx();
        rule(type, with(step(1, "approvals:decide"), "conditions", Map.of("logic", "and", "rules",
                List.of(Map.of("field", "category", "operator", "eq", "value", "capex")))));
        assertThat(fileApproval(otherOrg, maker.id(), type, Map.of("amount", 5, "category", "opex"))).isNull();
    }

    @Test
    @DisplayName("conditions that cannot be read block the document instead of switching the rule off")
    void unreadableConditions() {
        String type = "fc_cond_" + sfx();
        String rule = rule(type, step(1, "approvals:decide"));
        jdbc.sql("UPDATE \"ApprovalWorkflow\" SET conditions = '{\"logic\":\"and\",\"rules\":[{\"field\":\"amount\","
                + "\"operator\":\"bigger\",\"value\":1}]}'::jsonb WHERE id = ?").param(rule).update();
        assertBlocked(request(maker, type, Map.of("amount", 10)), "rule_unreadable");

        String staged = "fc_cond2_" + sfx();
        String second = rule(staged, step(1, "approvals:decide"));
        jdbc.sql("UPDATE \"ApprovalStep\" SET conditions = '{\"logic\":\"and\",\"rules\":[{\"field\":\"amount\","
                + "\"operator\":\"bigger\",\"value\":1}]}'::jsonb WHERE \"workflowId\" = ?").param(second).update();
        assertBlocked(request(maker, staged, Map.of("amount", 10)), "rule_unreadable");
    }

    @Test
    @DisplayName("a broken rule for configuration changes is repaired by two rule administrators, not by one")
    void configurationChanges() {
        String rule = rule("config_change", with(step(1), "approverScope", "department_manager"));
        try {
            JsonNode held = okAs(maker, 200, "PATCH", "/approval-workflows/" + rule, Map.of("steps",
                    List.of(step(1, "approvals:decide"))));
            assertThat(held.get("pendingApproval").asBoolean()).isTrue();
            String id = held.get("requestId").asString();
            refused(maker, id, "approved", SELF);
            refused(bystander, id, "approved", "You are not allowed to decide on this step");
            refused(decider, id, "approved", "You are not allowed to decide on this step");
            assertThat(decide(ruleAdmin, id, "approved").body().get("status").asString()).isEqualTo("approved");
            drainOutboxFully();
            assertThat(okAs(admin, 200, "GET", "/approval-workflows/" + rule, null).get("steps").get(0)
                    .get("approverScope").asString()).isEqualTo("permission");
        } finally {
            jdbc.sql("UPDATE \"ApprovalWorkflow\" SET \"isActive\" = false WHERE id = ?").param(rule).update();
        }
    }

    // ---- who sees a blocked request ------------------------------------------------------------------------------

    @Test
    @DisplayName("a blocked request waits in the inbox of rule administrators and tells them why")
    void visibleToRuleAdministrators() {
        String type = "fc_seen_" + sfx();
        rule(type, with(step(1), "approverScope", "department_manager"));
        int before = okAs(ruleAdmin, 200, "GET", "/approvals/summary", null).get("awaitingMe").asInt();
        String id = request(maker, type, Map.of("amount", 10, "poNumber", "PO-77"));

        JsonNode card = okAs(ruleAdmin, 200, "GET", "/approvals/inbox?entityType=" + type, null).get(0);
        assertThat(card.get("id").asString()).isEqualTo(id);
        assertThat(card.get("blocked").asString()).isEqualTo("no_department_head");
        assertThat(card.get("canDecide").asBoolean()).isFalse();
        assertThat(card.get("canSendBack").asBoolean()).isTrue();
        assertThat(okAs(ruleAdmin, 200, "GET", "/approvals/summary", null).get("awaitingMe").asInt())
                .isEqualTo(before + 1);
        for (User u : List.of(bystander, decider, maker)) {
            assertThat(ids(okAs(u, 200, "GET", "/approvals/inbox?entityType=" + type, null))).isEmpty();
        }
        assertThat(okAs(maker, 200, "GET", "/approvals/inbox?scope=requested&entityType=" + type, null).get(0)
                .get("blocked").asString()).isEqualTo("no_department_head");

        drainOutboxFully();
        assertThat(notifications(ruleAdmin, id)).singleElement().asString().contains("Approval blocked");
        assertThat(notifications(bystander, id)).isEmpty();
        assertThat(notifications(decider, id)).isEmpty();
    }

    @Test
    @DisplayName("the department head who has to decide is notified")
    void departmentHeadIsNotified() {
        String type = "fc_note_" + sfx();
        rule(type, with(step(1), "approverScope", "department_manager"));
        User head = user(role("product:read"));
        String id = request(maker, type, Map.of("amount", 10, "departmentId", department(employee(head.id()))));
        drainOutboxFully();
        assertThat(notifications(head, id)).singleElement().asString().contains("Approval needed");
        assertThat(notifications(ruleAdmin, id)).isEmpty();
    }

    // ---- who files and reads a request ---------------------------------------------------------------------------

    @Test
    @DisplayName("a request comes from its document: no route files one, whoever calls")
    void noRouteFilesARequest() {
        String type = "fc_file_" + sfx();
        rule(type, step(1, "approvals:decide"));
        for (User u : List.of(bystander, decider, admin)) {
            Res r = call("POST", "/approvals/request", Map.of("entityType", type, "entityId", "x", "snapshot",
                    Map.of("amount", 1)), u.token());
            assertThat(r.status()).as(r.raw().body()).isEqualTo(404);
        }
        assertThat(okAs(admin, 200, "GET", "/approvals?entityType=" + type, null)).isEmpty();
    }

    @Test
    @DisplayName("a request is read by its requester, its deciders and holders of an approvals permission, by nobody else")
    void readers() {
        String type = "fc_read_" + sfx();
        User clerk = user(role("partner:read"));
        User first = user(role("partner:read"));
        User buyer = user(role("procurement:approve"));
        User auditor = user(role("approvals:read"));
        String rule = rule(type, with(step(1), "approverScope", "user", "approverUserIds", List.of(first.id())),
                step(2, "procurement:approve"), with(step(3, "product:read"), "minAmount", 1000));
        String id = request(clerk, type, Map.of("amount", 10, "poNumber", "PO-78"));

        for (User u : List.of(clerk, first, buyer, auditor, decider, ruleAdmin)) {
            assertReads(u, type, id);
        }
        // the bystander could decide at stage 3, which the rule leaves out below 1,000
        assertDoesNotRead(bystander, type, id);
        assertReads(bystander, type, request(clerk, type, Map.of("amount", 1000)));
        assertThat(as("GET", "/approvals/" + id + "/timeline", null).status()).as("another company").isEqualTo(404);

        // whoever decided keeps access when the rule names somebody else, and after the request is closed
        decide(first, id, "approved");
        okAs(admin, 200, "PATCH", "/approval-workflows/" + rule, Map.of("steps", List.of(
                with(step(1), "approverScope", "user", "approverUserIds", List.of(admin.id())),
                step(2, "procurement:approve"))));
        assertThat(decide(buyer, id, "rejected").body().get("status").asString()).isEqualTo("rejected");
        assertReads(first, type, id);
        assertReads(clerk, type, id);
        assertDoesNotRead(bystander, type, id);
    }

    void assertReads(User u, String type, String id) {
        assertThat(timeline(u, id).get("request").get("id").asString()).isEqualTo(id);
        assertThat(okAs(u, 200, "GET", "/approvals/" + id, null).get("id").asString()).isEqualTo(id);
        assertThat(ids(okAs(u, 200, "GET", "/approvals?entityType=" + type, null))).contains(id);
    }

    void assertDoesNotRead(User u, String type, String id) {
        Res missing = call("GET", "/approvals/" + UUID.randomUUID() + "/timeline", null, u.token());
        Res hidden = call("GET", "/approvals/" + id + "/timeline", null, u.token());
        assertThat(hidden.status()).isEqualTo(404);
        assertThat(hidden.body().get("message")).as("answered like one that does not exist")
                .isEqualTo(missing.body().get("message"));
        assertThat(call("GET", "/approvals/" + id, null, u.token()).raw().body()).isNullOrEmpty();
        assertThat(ids(okAs(u, 200, "GET", "/approvals?entityType=" + type, null))).doesNotContain(id);
    }

    List<String> notifications(User u, String requestId) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : okAs(u, 200, "GET", "/notifications?pageSize=100", null).get("data")) {
            if (requestId.equals(n.path("payload").path("requestId").asString(""))) {
                out.add(n.get("title").asString());
            }
        }
        return out;
    }

    @Test
    @DisplayName("tenancy: an administrator of another organization cannot decide or send back")
    void otherOrganization() {
        String type = "fc_ten_" + sfx();
        rule(type, step(1));
        String id = request(maker, type, Map.of("amount", 10));
        for (String status : List.of("approved", "rejected")) {
            assertThat(as("POST", "/approvals/" + id + "/decide", Map.of("status", status)).status()).isEqualTo(404);
        }
        assertThat(status(id)).isEqualTo("pending");
    }
}
