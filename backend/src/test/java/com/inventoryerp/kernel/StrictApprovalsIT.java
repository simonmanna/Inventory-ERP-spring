package com.inventoryerp.kernel;

import static com.inventoryerp.kernel.approvals.TestStrictApprovals.type;
import static com.inventoryerp.kernel.approvals.TestStrictApprovalsWithPermissions.DECIDES_ALL;
import static com.inventoryerp.kernel.approvals.TestStrictApprovalsWithPermissions.DECIDES_OWN;
import static com.inventoryerp.kernel.approvals.TestStrictApprovalsWithPermissions.permitted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.approvals.ApprovalHubService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Approval of strict document types and delegation (docs/spec/performance.md section 10, rules APR-2 to APR-10 and APR-14).
 * Runs on the other organization of the suite. Each case has a document type of its own.
 */
class StrictApprovalsIT extends ApiTestSupport {

    static final String EXCLUDED = "You prepared this document or answer for it, so somebody else has to decide";
    static final String NOT_YOURS = "You are not assigned to decide on this step";

    @Autowired
    ApprovalHubService hub;

    String everything;
    /** Writes the rules; holds every permission. */
    User admin;

    /** A login with an employee record. */
    record User(String token, String id, String employeeId) {}

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    @BeforeAll
    void fixtures() {
        everything = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND permissions @> ARRAY['approvals:manage']"
                + " ORDER BY cardinality(permissions) DESC LIMIT 1").param(otherOrg).query(String.class).single();
        admin = user("Admin", everything, null);
    }

    String role(String... permissions) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(id, otherOrg, "SA-" + id, permissions).update();
        return id;
    }

    /** Somebody without any approval permission, reporting to {@code lineManager}. */
    User person(String name, User lineManager) {
        return user(name, role("product:read"), lineManager);
    }

    User user(String name, String roleId, User lineManager) {
        String email = name.toLowerCase() + "-" + sfx() + "@strict.test";
        String id = createUser(otherOrg, email, "Strict@12345", roleId);
        jdbc.sql("UPDATE \"User\" SET \"firstName\" = ? WHERE id = ?").params(name, id).update();
        String employee = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"HrEmployee\" (id, \"organizationId\", \"employeeCode\", \"firstName\", \"userId\","
                + " \"supervisorId\", \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?, now())")
                .params(employee, otherOrg, "S-" + sfx(), name, id, lineManager == null ? null : lineManager.employeeId())
                .update();
        return new User(login(otherOrgCode, email, "Strict@12345"), id, employee);
    }

    String department(User manager) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"HrDepartment\" (id, \"organizationId\", code, name, \"managerId\", \"updatedAt\")"
                + " VALUES (?, ?, ?, 'Strict', ?, now())")
                .params(id, otherOrg, "S-" + sfx(), manager == null ? null : manager.employeeId()).update();
        return id;
    }

    JsonNode okAs(User u, int status, String method, String path, Object body) {
        Res r = call(method, path, body, u.token());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    static Map<String, Object> step(int order, String scope, Object... more) {
        Map<String, Object> s = body("stepOrder", order, "name", "Stage " + order, "approverPermissions", List.of(),
                "requiredCount", 1, "approverScope", scope);
        s.putAll(body(more));
        return s;
    }

    @SafeVarargs
    final String rule(String type, Map<String, Object>... steps) {
        return okAs(admin, 201, "POST", "/approval-workflows", Map.of("name", "Strict " + type, "entityType", type,
                "steps", Arrays.asList(steps))).get("id").asString();
    }

    String request(User by, String type, Object... snapshot) {
        return fileApproval(otherOrg, by.id(), type, body(snapshot)).get("id").asString();
    }

    /** The document cannot be submitted, and no request is left behind (APR-5). */
    void cannotSubmit(User by, String type, String why, Object... snapshot) {
        assertThatThrownBy(() -> fileApproval(otherOrg, by.id(), type, body(snapshot))).isInstanceOf(ApiException.class)
                .hasMessage("Nobody can approve this yet: " + why);
        assertThat(jdbc.sql("SELECT count(*) FROM \"ApprovalRequest\" WHERE \"entityType\" = ?").param(type)
                .query(Long.class).single()).isZero();
    }

    Res decide(User u, String id, String status, String comment) {
        return call("POST", "/approvals/" + id + "/decide", body("status", status, "comment", comment), u.token());
    }

    void refused(User u, String id, String message) {
        Res r = decide(u, id, "approved", null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).isEqualTo(message);
        assertThat(status(id)).isEqualTo("pending");
    }

    void approves(User u, String id, String expected) {
        Res r = decide(u, id, "approved", null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        assertThat(r.body().get("status").asString()).isEqualTo(expected);
    }

    String status(String id) {
        return jdbc.sql("SELECT status::text FROM \"ApprovalRequest\" WHERE id = ?").param(id).query(String.class).single();
    }

    /**
     * Today in the company these tests work in. It is not DEMO and keeps its own zone (UTC), so from 21:00 to 24:00
     * UTC its day is one behind DEMO's (Africa/Kampala): a delegation dated by {@code demoToday()} would start
     * tomorrow there and would not be in force yet.
     */
    LocalDate companyToday() {
        return LocalDate.now(ZoneId.of(jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(otherOrg)
                .query(String.class).single()));
    }

    JsonNode delegate(User by, User from, User to, String... types) {
        LocalDate today = companyToday();
        return okAs(by, 201, "POST", "/approvals/delegations", body("userId", from.id(), "delegateId", to.id(),
                "startDate", today.toString(), "endDate", today.plusDays(6).toString(), "entityTypes", List.of(types),
                "reason", "Annual leave"));
    }

    // ---- nobody can approve: the document cannot be submitted ---------------------------------------------------

    @Test
    @DisplayName("APR-5: no rule, a stage without people and too few people refuse the submission; an ordinary type passes")
    void failsClosed() {
        User maker = person("Mia", null);
        String type = type(1);
        cannotSubmit(maker, type, "no approval rule covers it");
        assertThat(fileApproval(otherOrg, maker.id(), "ordinary_" + sfx(), body("amount", 1)))
                .as("other types need no approval without a rule").isNull();

        String rule = rule(type, step(1, "role", "approverRoleIds", List.of(role("product:read"))));
        cannotSubmit(maker, type, "nobody else holds the assigned role");

        String holders = role("product:read");
        user("Olga", holders, null);
        okAs(admin, 200, "PATCH", "/approval-workflows/" + rule, Map.of("name", "Strict", "entityType", type, "steps",
                List.of(step(1, "role", "approverRoleIds", List.of(holders), "requiredCount", 2))));
        cannotSubmit(maker, type, "stage \"Stage 1\" needs 2 approval(s) and only 1 can give one");
    }

    @Test
    @DisplayName("APR-5: a later stage nobody can decide on refuses the submission too")
    void laterStage() {
        User boss = person("Boss", null);
        User maker = person("Max", null);
        String type = type(2);
        rule(type, step(1, "user", "approverUserIds", List.of(boss.id())), step(2, "line_manager"));
        cannotSubmit(maker, type, "whoever asks for it has no line manager who can decide");
    }

    // ---- who decides --------------------------------------------------------------------------------------------

    @Test
    @DisplayName("APR-4: the submitter, the people who prepared it and the person it is about never decide, nor do admins")
    void makers() {
        User maker = user("Maker", everything, null);
        User coAuthor = user("Coauthor", everything, null);
        User subject = user("Subject", everything, null);
        User approver = person("Approver", null);
        String type = type(3);
        rule(type, step(1, "user", "approverUserIds", List.of(maker.id(), coAuthor.id(), subject.id(), approver.id())));
        String id = request(maker, type, "makerIds", coAuthor.id() + "," + subject.id());
        refused(maker, id, EXCLUDED);
        refused(coAuthor, id, EXCLUDED);
        refused(subject, id, EXCLUDED);
        refused(admin, id, NOT_YOURS);
        JsonNode stage = okAs(admin, 200, "GET", "/approvals/" + id + "/timeline", null).get("stages").get(0);
        assertThat(stage.get("assignee").get("users").valueStream().map(u -> u.get("id").asString()))
                .containsExactly(approver.id());
        approves(approver, id, "approved");
    }

    @Test
    @DisplayName("APR-3: the department manager prepared it, so it goes to the line manager of whoever submitted")
    void departmentManagerPrepared() {
        User director = person("Director", null);
        User head = person("Head", director);
        User staff = person("Staff", head);
        String dept = department(head);
        String type = type(4);
        rule(type, step(1, "department_manager"));

        String usual = request(staff, type, "departmentId", dept);
        refused(director, usual, "Only the department manager can decide on this step");
        approves(head, usual, "approved");

        String own = request(head, type, "departmentId", dept);
        refused(head, own, EXCLUDED);
        JsonNode stage = okAs(admin, 200, "GET", "/approvals/" + own + "/timeline", null).get("stages").get(0);
        assertThat(stage.get("assignee").get("kind").asString()).isEqualTo("line_manager");
        assertThat(stage.get("assignee").get("label").asString()).isEqualTo("Line manager");
        approves(director, own, "approved");

        // the head is the subject, the line manager submits: one level above the submitter
        User deputy = person("Deputy", director);
        String about = request(deputy, type, "departmentId", dept, "makerIds", head.id());
        refused(head, about, EXCLUDED);
        approves(director, about, "approved");
    }

    @Test
    @DisplayName("APR-3: without a line manager above, the department manager's own document cannot be submitted")
    void nobodyAbove() {
        User head = person("Head", null);
        String type = type(5);
        rule(type, step(1, "department_manager"));
        cannotSubmit(head, type, "whoever asks for it has no line manager who can decide", "departmentId", department(head));
        cannotSubmit(head, type, "the department has no head who can decide", "departmentId", department(null));
    }

    @Test
    @DisplayName("a stage can name the submitter's line manager; one approval is all it can ask for")
    void lineManager() {
        User boss = person("Boss", null);
        User maker = person("Mona", boss);
        User other = person("Other", null);
        String type = type(6);
        Res two = call("POST", "/approval-workflows", Map.of("name", "Two", "entityType", type, "steps",
                List.of(step(1, "line_manager", "requiredCount", 2))), admin.token());
        assertThat(two.status()).as(two.raw().body()).isEqualTo(400);
        rule(type, step(1, "line_manager"));
        String id = request(maker, type);
        refused(other, id, "Only the line manager can decide on this step");
        refused(maker, id, EXCLUDED);
        approves(boss, id, "approved");
    }

    @Test
    @DisplayName("APR-6/7: a rejection needs a reason; afterwards the document can be submitted again as a new request")
    void rejection() {
        User boss = person("Boss", null);
        User maker = person("Mark", null);
        String type = type(7);
        rule(type, step(1, "user", "approverUserIds", List.of(boss.id())));
        String first = request(maker, type);
        for (String empty : Arrays.asList(null, "", "  ")) {
            Res r = decide(boss, first, "rejected", empty);
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.body().get("message").asString()).isEqualTo("Give the reason for the rejection");
        }
        assertThat(status(first)).isEqualTo("pending");
        assertThat(decide(boss, first, "rejected", "Too low").body().get("status").asString()).isEqualTo("rejected");
        String second = request(maker, type);
        approves(boss, second, "approved");
        assertThat(status(first)).as("the earlier one stays").isEqualTo("rejected");

        String ordinary = "ordinary_" + sfx();
        rule(ordinary, step(1, "user", "approverUserIds", List.of(boss.id())));
        assertThat(decide(boss, request(maker, ordinary), "rejected", null).body().get("status").asString())
                .as("other types keep their behaviour").isEqualTo("rejected");
    }

    @Test
    @DisplayName("APR-10: when the rule changes while a request waits, the current rule decides who may approve")
    void ruleChanges() {
        User first = person("First", null);
        User second = person("Second", null);
        User maker = person("Mel", null);
        String type = type(8);
        String rule = rule(type, step(1, "user", "approverUserIds", List.of(first.id())));
        String id = request(maker, type);
        okAs(admin, 200, "PATCH", "/approval-workflows/" + rule, Map.of("name", "Strict", "entityType", type, "steps",
                List.of(step(1, "user", "approverUserIds", List.of(second.id())))));
        refused(first, id, NOT_YOURS);
        approves(second, id, "approved");
    }

    // ---- permissions a module adds to the rules --------------------------------------------------------------------

    static final String NOT_ALLOWED = "You are not allowed to decide on this step";

    /** The first stage of a request, as the approvals screen shows it to {@code u}. */
    JsonNode stage(User u, String id) {
        return okAs(u, 200, "GET", "/approvals/" + id + "/timeline", null).get("stages").get(0);
    }

    boolean waitsFor(User u, String type, String id) {
        return ids(okAs(u, 200, "GET", "/approvals/inbox?scope=mine&entityType=" + type, null)).contains(id);
    }

    @Test
    @DisplayName("APR-14: holders of the module's permission decide beside the approver a rule names, but not on their own")
    void besideTheRule() {
        User named = person("Nora", null);
        User holder = user("Hugo", role(DECIDES_ALL), null);
        User maker = person("Mina", null);
        String type = permitted(1);
        rule(type, step(1, "user", "approverUserIds", List.of(named.id())));
        String first = request(maker, type);
        assertThat(waitsFor(holder, type, first)).isTrue();
        assertThat(waitsFor(named, type, first)).isTrue();
        refused(maker, first, EXCLUDED);
        refused(admin, first, NOT_YOURS); // every other permission is not this one
        assertThat(stage(admin, first).get("assignee").get("kind").asString()).isEqualTo("user");
        assertThat(stage(admin, first).get("assignee").get("permissions").valueStream().map(JsonNode::asString))
                .containsExactly(DECIDES_ALL);
        approves(holder, first, "approved");
        approves(named, request(maker, type), "approved");

        String own = request(holder, type);
        assertThat(waitsFor(holder, type, own)).isFalse();
        refused(holder, own, EXCLUDED);
        refused(holder, request(maker, type, "makerIds", holder.id()), EXCLUDED);
        approves(named, own, "approved");
    }

    @Test
    @DisplayName("APR-14: they decide alone when the rule names nobody who can; without such a person it stays closed (APR-5)")
    void insteadOfNobody() {
        // the other tests of this class made holders: here nobody in the company may decide, whoever runs first
        jdbc.sql("UPDATE \"Role\" SET permissions = array_remove(permissions, ?) WHERE \"organizationId\" = ?")
                .params(DECIDES_ALL, otherOrg).update();
        permissionService.evictAll();
        User maker = person("Milo", null);
        User stranger = person("Stan", null);
        String type = permitted(2);
        String headless = department(null);
        rule(type, step(1, "department_manager"));
        cannotSubmit(maker, type, "the department has no head who can decide", "departmentId", headless);

        User holder = user("Hera", role(DECIDES_ALL), null);
        cannotSubmit(holder, type, "the department has no head who can decide", "departmentId", headless);
        String id = request(maker, type, "departmentId", headless);
        assertThat(stage(admin, id).get("assignee").get("kind").asString()).isEqualTo("permission");
        refused(stranger, id, NOT_ALLOWED);
        approves(holder, id, "approved");

        // a document no rule covers is refused whoever there is, and so is one whose rule is gone
        cannotSubmit(maker, permitted(3), "no approval rule covers it");
        String orphan = request(maker, type, "departmentId", headless);
        String rule = jdbc.sql("SELECT \"workflowId\" FROM \"ApprovalRequest\" WHERE id = ?").param(orphan)
                .query(String.class).single();
        assertThat(call("DELETE", "/approval-workflows/" + rule, null, admin.token()).status()).isBetween(200, 204);
        Res gone = decide(holder, orphan, "approved", null);
        assertThat(gone.status()).isEqualTo(400);
        assertThat(gone.body().get("message").asString()).startsWith("Nobody can approve this request");
        assertThat(status(orphan)).isEqualTo("pending");
    }

    @Test
    @DisplayName("APR-4: an approver with the second permission decides on their own document; the record says so")
    void ownDocument() {
        String both = role(DECIDES_ALL, DECIDES_OWN);
        User alone = user("Solo", both, null);
        String type = permitted(4);
        rule(type, step(1, "department_manager"));
        String id = request(alone, type, "departmentId", department(null));
        assertThat(waitsFor(alone, type, id)).isTrue();
        Res silent = decide(alone, id, "rejected", " ");
        assertThat(silent.body().get("message").asString()).isEqualTo("Give the reason for the rejection");
        approves(alone, id, "approved");
        assertThat(jdbc.sql("SELECT \"newValues\"->>'ownDocument' FROM \"AuditLog\" WHERE \"entityId\" = ? AND action ="
                + " 'approve'").param(id).query(String.class).list()).containsExactly("true");

        // taken away, it ends at once
        String next = request(alone, type, "departmentId", department(null));
        okAs(admin, 200, "PATCH", "/roles/" + both, Map.of("permissions", List.of("product:read")));
        Res late = decide(alone, next, "approved", null);
        assertThat(late.status()).isEqualTo(400);
        assertThat(late.body().get("message").asString()).isEqualTo(EXCLUDED);
    }

    @Test
    @DisplayName("APR-4: the second permission makes nobody an approver; a department manager who holds it keeps the step")
    void ownIsNotEverything() {
        String ownOnly = role(DECIDES_OWN);
        User director = person("Dina", null);
        User head = user("Hans", ownOnly, director);
        User maker = user("Mara", ownOnly, head);
        String dept = department(head);
        String type = permitted(5);
        rule(type, step(1, "department_manager"));
        String byMaker = request(maker, type, "departmentId", dept);
        refused(maker, byMaker, "Only the department manager can decide on this step");
        approves(head, byMaker, "approved");

        String byHead = request(head, type, "departmentId", dept);
        assertThat(stage(admin, byHead).get("assignee").get("kind").asString()).isEqualTo("department_manager");
        refused(director, byHead, "Only the department manager can decide on this step");
        approves(head, byHead, "approved");
    }

    @Test
    @DisplayName("the people a rule names are told; permission holders only when the named are too few for the step")
    void whoIsTold() {
        User named = person("Nick", null);
        User holder = user("Hilda", role(DECIDES_ALL), null);
        User maker = person("Mika", null);
        String one = permitted(6);
        rule(one, step(1, "user", "approverUserIds", List.of(named.id())));
        String id = request(maker, one);
        drainOutboxFully();
        assertThat(texts(named, id)).hasSize(1);
        assertThat(texts(holder, id)).isEmpty();

        String single = role("product:read");
        User member = user("Mona", single, null);
        String two = permitted(7);
        rule(two, step(1, "role", "approverRoleIds", List.of(single), "requiredCount", 2));
        String both = request(maker, two);
        drainOutboxFully();
        assertThat(texts(member, both)).hasSize(1);
        assertThat(texts(holder, both)).hasSize(1);
        approves(member, both, "pending");
        approves(holder, both, "approved");

        // the only person named is the one who asks: whoever else can decide is told
        User head = user("Sina", role(DECIDES_OWN), null);
        String three = permitted(9);
        rule(three, step(1, "user", "approverUserIds", List.of(head.id())));
        String own = request(head, three);
        drainOutboxFully();
        assertThat(waitsFor(head, three, own)).isTrue();
        assertThat(texts(head, own)).isEmpty();
        assertThat(texts(holder, own)).hasSize(1);
    }

    @Test
    @DisplayName("APR-8, APR-14: a delegate of a permission holder decides for them; the holder's own documents stay out")
    void delegateOfAHolder() {
        User named = person("Nele", null);
        User holder = user("Hedi", role(DECIDES_ALL), null);
        User deputy = person("Dirk", null);
        User maker = person("Moni", null);
        String type = permitted(8);
        rule(type, step(1, "user", "approverUserIds", List.of(named.id())));
        delegate(holder, holder, deputy, type);
        String id = request(maker, type);
        approves(deputy, id, "approved");
        assertThat(okAs(maker, 200, "GET", "/approvals/" + id + "/timeline", null).get("stages").get(0).get("decisions")
                .get(0).get("onBehalfOf").get("id").asString()).isEqualTo(holder.id());
        refused(deputy, request(holder, type), NOT_YOURS);
    }

    @Test
    @DisplayName("APR-4: the record calls it an own document too when the delegate of whoever prepared it decided")
    void ownThroughADelegate() {
        User head = user("Olga", role(DECIDES_OWN), null);
        User deputy = person("Dora", null);
        String type = permitted(10);
        rule(type, step(1, "user", "approverUserIds", List.of(head.id())));
        delegate(head, head, deputy, type);
        String own = request(head, type);
        approves(deputy, own, "approved");
        String other = request(person("Mira", null), type);
        approves(deputy, other, "approved");
        for (String[] c : new String[][] {{own, "true"}, {other, "-"}}) {
            assertThat(jdbc.sql("SELECT COALESCE(\"newValues\"->>'ownDocument', '-') FROM \"AuditLog\" WHERE \"entityId\" = ?"
                    + " AND action = 'approve'").param(c[0]).query(String.class).list()).containsExactly(c[1]);
        }
    }

    // ---- delegation ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("APR-8: the delegate decides, and the request, the history and the audit report say for whom")
    void delegateDecides() {
        User ana = person("Ana", null);
        User ben = person("Ben", null);
        User maker = person("Moe", null);
        String type = type(9);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id())));
        String before = request(maker, type);
        refused(ben, before, NOT_YOURS);

        JsonNode d = delegate(ana, ana, ben, type);
        assertThat(d.get("state").asString()).isEqualTo("active");
        assertThat(d.get("canEnd").asBoolean()).isTrue();
        JsonNode card = okAs(ben, 200, "GET", "/approvals/inbox?scope=mine&entityType=" + type, null).get(0);
        assertThat(card.get("id").asString()).isEqualTo(before);
        assertThat(card.get("onBehalfOf").get("id").asString()).isEqualTo(ana.id());
        JsonNode stage = okAs(admin, 200, "GET", "/approvals/" + before + "/timeline", null).get("stages").get(0);
        assertThat(stage.get("assignee").get("standIns").get(0).get("person").get("id").asString()).isEqualTo(ben.id());

        approves(ben, before, "approved");
        JsonNode decision = okAs(maker, 200, "GET", "/approvals/" + before + "/timeline", null).get("stages").get(0)
                .get("decisions").get(0);
        assertThat(decision.get("approver").get("id").asString()).isEqualTo(ben.id());
        assertThat(decision.get("onBehalfOf").get("id").asString()).isEqualTo(ana.id());
        assertThat(decide(ana, before, "approved", null).body().get("message").asString())
                .as("the first decision counts").isEqualTo("Already resolved");

        String mine = request(maker, type);
        approves(ana, mine, "approved");
        assertThat(jdbc.sql("SELECT \"onBehalfOfId\" IS NULL FROM \"ApprovalDecision\" WHERE \"requestId\" = ?")
                .param(mine).query(Boolean.class).single()).as("their own decision names nobody else").isTrue();
    }

    @Test
    @DisplayName("APR-8: it starts and ends by its days, can be ended early, and covers only the chosen documents")
    void days() {
        User ana = person("Anja", null);
        User ben = person("Bert", null);
        User maker = person("Maya", null);
        String type = type(10);
        String otherType = type(11);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id())));
        rule(otherType, step(1, "user", "approverUserIds", List.of(ana.id())));
        String id = request(maker, type);
        LocalDate today = companyToday();
        String d = okAs(ana, 201, "POST", "/approvals/delegations", body("delegateId", ben.id(), "startDate",
                today.plusDays(1).toString(), "endDate", today.plusDays(3).toString(), "entityTypes", List.of(type), "reason",
                "Trip")).get("id").asString();
        refused(ben, id, NOT_YOURS);
        shift(d, 1);
        assertThat(okAs(ben, 200, "GET", "/approvals/inbox?scope=mine&entityType=" + type, null).size()).isEqualTo(1);
        refused(ben, request(maker, otherType), NOT_YOURS);
        shift(d, 3);
        refused(ben, id, NOT_YOURS);
        shift(d, -1);
        assertThat(okAs(ben, 200, "GET", "/approvals/inbox?scope=mine&entityType=" + type, null).size())
                .as("its last day still counts").isEqualTo(1);
        JsonNode ended = okAs(ana, 200, "POST", "/approvals/delegations/" + d + "/end", null);
        assertThat(ended.get("state").asString()).isEqualTo("ended");
        refused(ben, id, NOT_YOURS);
        assertThat(call("POST", "/approvals/delegations/" + d + "/end", null, ana.token()).body().get("message").asString())
                .isEqualTo("This delegation has already ended");
    }

    /** Moves a delegation that many days into the past. */
    void shift(String id, int days) {
        jdbc.sql("UPDATE \"ApprovalDelegation\" SET \"startDate\" = \"startDate\" - ?, \"endDate\" = \"endDate\" - ?"
                + " WHERE id = ?").params(days, days, id).update();
    }

    @Test
    @DisplayName("APR-8: a delegated right is not passed on to the delegate of the delegate")
    void notPassedOn() {
        User ana = person("Ada", null);
        User ben = person("Bob", null);
        User cleo = person("Cleo", null);
        User maker = person("Mo", null);
        String type = type(12);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id())));
        delegate(ana, ana, ben, type);
        delegate(ben, ben, cleo, type);
        String id = request(maker, type);
        refused(cleo, id, NOT_YOURS);
        approves(ben, id, "approved");
    }

    @Test
    @DisplayName("APR-4/8: a delegate decides nothing that they or the person they stand in for prepared")
    void delegateOfAMaker() {
        User ana = person("Alma", null);
        User ben = person("Bela", null);
        User third = person("Third", null);
        String type = type(13);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id(), third.id())));
        delegate(ana, ana, ben, type);
        String byAna = request(ana, type);
        refused(ben, byAna, NOT_YOURS);
        String byBen = request(ben, type);
        refused(ben, byBen, EXCLUDED);
        approves(third, byAna, "approved");
        approves(ana, byBen, "approved");
    }

    @Test
    @DisplayName("APR-9: when a step needs two approvals, a person and their delegate count as one")
    void oneVote() {
        User ana = person("Aida", null);
        User ben = person("Bo", null);
        User carl = person("Carl", null);
        User maker = person("Mina", null);
        String type = type(14);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id(), carl.id()), "requiredCount", 2));
        delegate(ana, ana, ben, type);
        String id = request(maker, type);
        approves(ana, id, "pending");
        refused(ben, id, "A person and their delegate decide once on a step, and one of you already did");
        approves(carl, id, "approved");

        String reverse = request(maker, type);
        approves(ben, reverse, "pending");
        refused(ana, reverse, "A person and their delegate decide once on a step, and one of you already did");
        refused(ben, reverse, "You already decided on this step");
        approves(carl, reverse, "approved");
    }

    @Test
    @DisplayName("APR-8, APR-9: who stands in for two people decides for the one who has not decided yet")
    void delegateOfTwo() {
        User ana = person("Anke", null);
        User ben = person("Bodo", null);
        User dan = person("Dan", null);
        User maker = person("Maik", null);
        String type = type(19);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id(), ben.id()), "requiredCount", 2));
        delegate(ana, ana, dan, type);
        delegate(ben, ben, dan, type);
        String id = request(maker, type);
        approves(ana, id, "pending");
        assertThat(waitsFor(dan, type, id)).isTrue();
        approves(dan, id, "approved");
        assertThat(jdbc.sql("SELECT \"onBehalfOfId\" FROM \"ApprovalDecision\" WHERE \"requestId\" = ? AND \"approverId\" = ?")
                .params(id, dan.id()).query(String.class).single()).isEqualTo(ben.id());

        String next = request(maker, type);
        approves(dan, next, "pending");
        refused(dan, next, "You already decided on this step"); // one person gives one approval, for whomever
    }

    @Test
    @DisplayName("APR-10: a request that needs more approvals than people are left is listed as stuck")
    void stuck() {
        User ana = person("Antje", null);
        User ben = person("Bernd", null);
        User maker = person("Marc", null);
        String type = type(20);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id(), ben.id()), "requiredCount", 2));
        String id = request(maker, type);
        assertThat(stuck(type)).isEmpty();
        approves(ana, id, "pending");
        assertThat(stuck(type)).as("one more is needed and one is left").isEmpty();
        jdbc.sql("UPDATE \"User\" SET \"isActive\" = false WHERE id = ?").param(ben.id()).update();
        permissionService.evictAll();
        assertThat(stuck(type)).containsExactly(id + ": stage \"Stage 1\" needs 1 approval(s) and nobody can give one");
    }

    List<String> stuck(String type) {
        return TenantContext.run(TenantStore.user(otherOrg, admin.id()), () -> hub.stuck(List.of(type))).stream()
                .map(m -> m.get("requestId") + ": " + m.get("reason")).toList();
    }

    @Test
    @DisplayName("APR-8: a delegate of a permission holder may decide, and loses it when the person loses the permission")
    void permissionHolder() {
        String decideRole = role("approvals:decide");
        User ana = user("Asa", decideRole, null);
        User ben = person("Bruno", null);
        User maker = person("Mika", null);
        String type = type(15);
        rule(type, step(1, "permission"));
        delegate(ana, ana, ben, type);
        approves(ben, request(maker, type), "approved");
        String id = request(maker, type);
        jdbc.sql("DELETE FROM \"_UserRoles\" WHERE \"B\" = ?").param(ana.id()).update();
        permissionService.evictAll();
        refused(ben, id, "You are not allowed to decide on this step");
    }

    @Test
    @DisplayName("APR-8: people delegate their own approvals; for somebody else it takes approvals:manage, never to oneself")
    void whoMayDelegate() {
        User ana = person("Abel", null);
        User ben = person("Bix", null);
        String type = type(16);
        LocalDate today = companyToday();
        Map<String, Object> forAna = body("userId", ana.id(), "delegateId", ben.id(), "startDate", today.toString(),
                "endDate", today.toString(), "entityTypes", List.of(type), "reason", "Ill");
        assertThat(call("POST", "/approvals/delegations", forAna, ben.token()).status()).isEqualTo(403);
        String id = okAs(admin, 201, "POST", "/approvals/delegations", forAna).get("id").asString();
        forAna.put("delegateId", admin.id());
        rejected(admin, forAna, "You cannot make yourself the delegate of somebody else");

        assertThat(call("GET", "/approvals/delegations?scope=all", null, ben.token()).status()).isEqualTo(403);
        assertThat(ids(okAs(ben, 200, "GET", "/approvals/delegations", null))).containsExactly(id);
        assertThat(ids(okAs(ana, 200, "GET", "/approvals/delegations", null))).containsExactly(id);
        User stranger = person("Stranger", null);
        assertThat(okAs(stranger, 200, "GET", "/approvals/delegations", null).size()).isZero();
        assertThat(call("POST", "/approvals/delegations/" + id + "/end", null, stranger.token()).status()).isEqualTo(404);
        assertThat(call("POST", "/approvals/delegations/" + id + "/end", null, ben.token()).status())
                .as("the delegate did not give it").isEqualTo(403);
        assertThat(call("POST", "/approvals/delegations/" + id + "/end", null, adminToken).status())
                .as("another company").isEqualTo(404);
        okAs(ana, 200, "POST", "/approvals/delegations/" + id + "/end", null);
    }

    @Test
    @DisplayName("APR-8: at most 90 days, from today on, with a reason, for an active colleague and documents that allow it")
    void limits() {
        User ana = person("Arno", null);
        User ben = person("Bela", null);
        String type = type(17);
        LocalDate today = companyToday();
        Map<String, Object> ok = body("delegateId", ben.id(), "startDate", today.toString(), "endDate",
                today.plusDays(89).toString(), "entityTypes", List.of(type), "reason", "Leave");
        okAs(ana, 201, "POST", "/approvals/delegations", ok);
        rejected(ana, with(ok, "endDate", today.plusDays(90).toString()),
                "A delegation lasts at most 90 days. Renew it when it ends");
        rejected(ana, with(ok, "startDate", today.minusDays(1).toString()), "The first day has already passed");
        rejected(ana, with(ok, "startDate", today.plusDays(2).toString(), "endDate", today.plusDays(1).toString()),
                "The last day is before the first day");
        rejected(ana, with(ok, "delegateId", ana.id()), "Choose somebody else as the delegate");
        rejected(ana, with(ok, "entityTypes", List.of(type, "purchase_order")),
                "These approvals cannot be delegated: purchase_order");
        assertThat(call("POST", "/approvals/delegations", with(ok, "reason", " "), ana.token()).status()).isEqualTo(400);
        String outsider = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? LIMIT 1").param(demoOrg)
                .query(String.class).single();
        rejected(ana, with(ok, "delegateId", outsider), "Both people need an active login");
        jdbc.sql("UPDATE \"User\" SET \"isActive\" = false WHERE id = ?").param(ben.id()).update();
        rejected(ana, ok, "Both people need an active login");
    }

    static Map<String, Object> with(Map<String, Object> base, Object... changes) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        out.putAll(body(changes));
        return out;
    }

    void rejected(User u, Map<String, Object> dto, String message) {
        Res r = call("POST", "/approvals/delegations", dto, u.token());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).isEqualTo(message);
    }

    static List<String> ids(JsonNode list) {
        List<String> out = new ArrayList<>();
        list.forEach(n -> out.add(n.get("id").asString()));
        return out;
    }

    @Test
    @DisplayName("the form offers colleagues by name only, and document types that can be delegated")
    void options() {
        User ana = person("Unusualname", null);
        JsonNode o = okAs(ana, 200, "GET", "/approvals/delegations/options?search=unusualname", null);
        assertThat(o.get("entityTypes").valueStream().map(JsonNode::asString)).contains(type(1));
        assertThat(o.get("maxDays").asInt()).isEqualTo(90);
        assertThat(o.get("canManage").asBoolean()).isFalse();
        for (JsonNode u : o.get("users")) {
            assertThat(u.propertyNames()).as("no e-mail address").containsExactlyInAnyOrder("id", "name");
        }
        assertThat(call("GET", "/approvals/delegations/options?search=unusualname", null, adminToken).body().get("users")
                .size()).as("another company").isZero();
    }

    @Test
    @DisplayName("the delegate is told about a waiting request too, with the name of the person they stand in for")
    void notifications() {
        User ana = person("Amira", null);
        User ben = person("Basil", null);
        User maker = person("Mads", null);
        String type = type(18);
        rule(type, step(1, "user", "approverUserIds", List.of(ana.id())));
        delegate(ana, ana, ben, type);
        String id = request(maker, type);
        drainOutboxFully();
        assertThat(texts(ana, id)).hasSize(1).allSatisfy(t -> assertThat(t).doesNotContain(" for "));
        assertThat(texts(ben, id)).hasSize(1).allSatisfy(t -> assertThat(t).contains("your approval for Amira"));
    }

    List<String> texts(User u, String requestId) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : okAs(u, 200, "GET", "/notifications?pageSize=100", null).get("data")) {
            if (requestId.equals(n.path("payload").path("requestId").asString(""))) {
                out.add(n.get("body").asString());
            }
        }
        return out;
    }
}
