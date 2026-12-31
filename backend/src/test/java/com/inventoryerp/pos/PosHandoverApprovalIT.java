package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS Settings → "Approval of a shift handover" (docs/spec/pos-retail.md "Shift handovers"): a company decides whether a
 * manager approves a handover with a PIN, and whether that may be one of the two cashiers. Money that is missing stays
 * with another manager whatever it chose.
 */
class PosHandoverApprovalIT extends ApiTestSupport {

    static final String OUT_PIN = "6153";
    static final String IN_PIN = "7264";
    static final String THIRD_PIN = "8375";
    /** Counted in a drawer that should be empty: far above the difference a company lets a cashier explain alone. */
    static final int TOO_MUCH = 50_000_000;

    String suffix;
    String outId;
    String inId;
    String thirdId;
    final List<String> registers = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        outId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", OUT_PIN));
        inId = administrator("handover-in", IN_PIN);
        thirdId = administrator("handover-third", THIRD_PIN);
    }

    @AfterEach
    void defaults() {
        settings(true, false);
    }

    @AfterAll
    void cleanup() {
        forceCloseSessions(registers);
    }

    // ------------------------------------------------------------------ helpers

    String administrator(String name, String pin) {
        String role = jdbc.sql("SELECT \"A\" FROM \"_UserRoles\" WHERE \"B\" = ? LIMIT 1").param(outId)
                .query(String.class).single();
        String email = name + "-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";
        String id = createUser(demoOrg, email, "Handover@12345", role);
        assertThat(call("POST", "/pos/override/pin", Map.of("pin", pin), login("DEMO", email, "Handover@12345")).status())
                .isEqualTo(201);
        return id;
    }

    void settings(boolean needsManager, boolean cashierMayApprove) {
        ok(200, "PATCH", "/pos/settings", Map.of("handoverNeedsManager", needsManager, "handoverCashierMayApprove",
                cashierMayApprove));
        JsonNode read = ok(200, "GET", "/pos/settings", null);
        assertThat(read.get("handoverNeedsManager").asBoolean()).isEqualTo(needsManager);
        assertThat(read.get("handoverCashierMayApprove").asBoolean()).isEqualTo(cashierMayApprove);
    }

    /** A shift of the signed-in administrator with an empty drawer. */
    String shift(String code) {
        String register = ok(201, "POST", "/cash-registers", Map.of("code", code + "-" + suffix, "name", "Till " + code))
                .get("id").asString();
        registers.add(register);
        Res opened = keyed("/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    Res keyed(String path, Object body) {
        return call("POST", path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    /** Hands the last till over to the second administrator; {@code approver} null = nobody is named. */
    Res handOver(String session, int counted, String approver, String pin) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashRegisterId", registers.getLast(), "closingCounted",
                counted, "incomingUserId", inId, "incomingPin", IN_PIN, "varianceReason", "Counted twice"));
        if (approver != null) {
            body.put("approvedById", approver);
            body.put("managerPin", pin);
        }
        // every wallet and account holds what it should: marking one "not checked" would itself need a manager
        Map<String, Object> accounts = new LinkedHashMap<>();
        for (JsonNode a : ok(200, "GET", "/cash-sessions/" + session + "/reconciliation", null).get("accounts")) {
            accounts.put(a.get("accountId").asString(), new BigDecimal(a.get("expected").asString()));
        }
        accounts.keySet().retainAll(uncountedTenders().keySet());
        if (!accounts.isEmpty()) {
            body.put("closingAccounts", accounts);
        }
        return keyed("/pos/shift/handover", body);
    }

    static void refused(Res r, int status, String text) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.raw().body()).contains(text);
    }

    Map<String, Object> closed(String session) {
        return jdbc.sql("SELECT status::text AS status, \"varianceStatus\"::text AS variance, \"approvedById\" AS approver"
                + " FROM \"CashSession\" WHERE id = ?").param(session).query().singleRow();
    }

    /** Who the audit trail says approved the handover out of {@code session}. */
    String recordedApprover(String session) {
        return jdbc.sql("SELECT coalesce(\"newValues\"->>'approvedById', 'nobody') FROM \"AuditLog\" WHERE entity ="
                + " 'CashSession' AND \"newValues\"->>'kind' = 'handover_in' AND \"newValues\"->>'handoverFromSessionId' = ?")
                .param(session).query(String.class).single();
    }

    /** How the server remembers the request sent with {@code key}, without its answer. */
    Map<String, Object> remembered(String key) {
        return jdbc.sql("SELECT status, \"statusCode\" AS code, \"committedAttempt\" AS booked FROM \"IdempotencyRecord\""
                + " WHERE \"organizationId\" = ? AND key = ?").params(demoOrg, key).query().singleRow();
    }

    long lockoutWarnings() {
        return jdbc.sql("SELECT count(*) FROM \"EventOutbox\" WHERE \"eventName\" = 'pos.override.lockout_warning'"
                + " AND payload->>'managerId' = ?").param(thirdId).query(Long.class).single();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("a wrong manager PIN is a refusal: it says nothing was booked, and the next try goes through")
    void wrongManagerPin() {
        settings(true, false);
        String session = shift("HOW");
        long warned = lockoutWarnings();
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("cashRegisterId", registers.getLast(), "closingCounted", 0, "incomingUserId",
                inId, "incomingPin", IN_PIN, "approvedById", thirdId, "managerPin", "0001");
        Res wrong = call("POST", "/pos/shift/handover", body,
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", key));
        refused(wrong, 401, "Invalid override PIN");
        assertThat(wrong.body().path("safeToRetry").asBoolean()).as(wrong.raw().body()).isTrue();
        assertThat(remembered(key)).containsEntry("status", "completed").containsEntry("code", 401)
                .containsEntry("booked", null);
        // the managers are still warned about it
        assertThat(lockoutWarnings()).isEqualTo(warned + 1);
        assertThat(closed(session)).containsEntry("status", "open");
        assertThat(handOver(session, 0, thirdId, THIRD_PIN).status()).isEqualTo(200);
        assertThat(closed(session)).containsEntry("status", "closed");
    }

    @Test
    @DisplayName("until a company says otherwise: always a manager, and neither of the two cashiers")
    void asBefore() {
        settings(true, false);
        String session = shift("HOA");
        refused(handOver(session, 0, null, null), 400, "A manager must approve the handover");
        refused(handOver(session, 0, outId, OUT_PIN), 403, "neither the outgoing nor the incoming cashier");
        refused(handOver(session, 0, inId, IN_PIN), 403, "neither the outgoing nor the incoming cashier");
        assertThat(closed(session)).containsEntry("status", "open");
        assertThat(handOver(session, 0, thirdId, THIRD_PIN).status()).isEqualTo(200);
        assertThat(recordedApprover(session)).isEqualTo(thirdId);
    }

    @Test
    @DisplayName("a manager who hands over their own till approves it with their PIN, but not a difference in the drawer")
    void ownHandover() {
        settings(true, true);
        String session = shift("HOB");
        refused(handOver(session, 0, null, null), 400, "A manager must approve the handover");
        refused(handOver(session, 0, outId, "0001"), 401, "Invalid override PIN");
        refused(handOver(session, TOO_MUCH, outId, OUT_PIN), 400, "MANAGER_APPROVAL_REQUIRED");
        assertThat(closed(session)).containsEntry("status", "open");

        assertThat(handOver(session, 0, outId, OUT_PIN).status()).isEqualTo(200);
        assertThat(recordedApprover(session)).isEqualTo(outId);
        assertThat(closed(session)).containsEntry("approver", null).containsEntry("variance", null);
    }

    @Test
    @DisplayName("a manager who takes the till over approves the handover, a difference of the other cashier included")
    void takingOver() {
        settings(true, true);
        String session = shift("HOC");
        Res done = handOver(session, TOO_MUCH, inId, IN_PIN);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);
        assertThat(recordedApprover(session)).isEqualTo(inId);
        assertThat(closed(session)).containsEntry("approver", inId).containsEntry("variance", "approved");
    }

    @Test
    @DisplayName("switched off: the two cashiers hand over alone, and a large difference still asks for a manager")
    void withoutApproval() {
        settings(false, false);
        String session = shift("HOD");
        Res asked = handOver(session, TOO_MUCH, null, null);
        refused(asked, 400, "MANAGER_APPROVAL_REQUIRED");
        assertThat(asked.body().get("safeToRetry").asBoolean()).as("the till may send it again with a manager").isTrue();
        refused(handOver(session, 0, thirdId, "0001"), 401, "Invalid override PIN");
        refused(handOver(session, 0, outId, OUT_PIN), 403, "neither the outgoing nor the incoming cashier");
        assertThat(closed(session)).containsEntry("status", "open");

        assertThat(handOver(session, 0, null, null).status()).isEqualTo(200);
        assertThat(recordedApprover(session)).isEqualTo("nobody");
        JsonNode listed = ok(200, "GET", "/pos/reports/shift-handovers?fromDate=" + demoSalesFrom() + "&toDate="
                + demoToday() + "&registerId=" + registers.getLast(), null);
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).get("approvedByName").isNull()).isTrue();

        String second = shift("HOE");
        assertThat(handOver(second, TOO_MUCH, thirdId, THIRD_PIN).status()).isEqualTo(200);
        assertThat(closed(second)).containsEntry("approver", thirdId).containsEntry("variance", "approved");
        String third = shift("HOF");
        assertThat(handOver(third, 1, null, null).status()).isEqualTo(200);
        assertThat(closed(third)).containsEntry("approver", null).containsEntry("variance", "pending_review");
    }
}
