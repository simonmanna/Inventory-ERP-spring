package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * POS readiness 2026-12-08, finding 3: a browser till (no sync device) that still holds payments the server has not
 * confirmed cannot close its shift silently. The cash of those payments is in the drawer but not in the books, so the
 * close needs a supervisor and a reason, and says how many payments were left behind. Shifts of a registered sync
 * device keep the ADR-S083 rule (pending operations only warn): {@code SyncCashCloseIT.normalClose}.
 */
class PosCloseUnsyncedIT extends ApiTestSupport {

    String sfx;
    final List<String> registers = new java.util.ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    @AfterAll
    void cleanup() {
        forceCloseSessions(registers);
    }

    Res keyed(String method, String path, Object body, String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    /** A shift opened from the browser: no sync device on the session. */
    String openShift(String token) {
        String register = ok(201, "POST", "/cash-registers", Map.of("code", "PCU-" + sfx + registers.size(), "name",
                "Unsynced till " + sfx + registers.size())).get("id").asString();
        registers.add(register);
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", register, "openingFloat", 0), token);
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        return opened.body().get("id").asString();
    }

    Res close(String sessionId, Object pending, String reason, String token) {
        return close(sessionId, pending, reason, token, true);
    }

    /** {@code manager}: the close carries a manager's name and PIN, who holds {@code pos:override}. */
    Res close(String sessionId, Object pending, String reason, String token, boolean manager) {
        Map<String, Object> body = new LinkedHashMap<>(withUncountedTenders(Map.of("sessionId", sessionId,
                "closingCounted", 0, "pendingSyncCount", pending)));
        if (reason != null) {
            body.put("syncOverrideReason", reason);
        }
        if (!manager) {
            body.remove("approvedById");
            body.remove("managerPin");
        }
        return keyed("POST", "/cash-sessions/close", body, token);
    }

    String status(String sessionId) {
        return jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ?").param(sessionId).query(String.class)
                .single();
    }

    @Test
    @DisplayName("unconfirmed payments on a browser till block the close (409 SYNC_PENDING_OPS); none = closes as before")
    void pendingPaymentsBlock() {
        String session = openShift(adminToken);
        Res blocked = close(session, 2, null, adminToken);
        assertThat(blocked.status()).as(blocked.raw().body()).isEqualTo(409);
        assertThat(blocked.body().get("code").asString()).isEqualTo("SYNC_PENDING_OPS");
        assertThat(blocked.body().get("pendingSyncCount").asInt()).isEqualTo(2);
        assertThat(blocked.body().get("message").asString()).contains("2 payment(s)");
        assertThat(status(session)).isEqualTo("open");

        Res clean = close(session, 0, null, adminToken);
        assertThat(clean.status()).as(clean.raw().body()).isEqualTo(200);
        assertThat(status(session)).isEqualTo("closed");
    }

    @Test
    @DisplayName("supervisor override: needs pos:override and a reason, and is audited with the count left behind")
    void supervisorOverride() {
        String cashierToken = tokenHolding("cash_session:open", "cash_session:close", "pos:read", "pos:checkout");
        String cashierSession = openShift(cashierToken);
        Res noPermission = close(cashierSession, 1, "The network is down", cashierToken, false);
        assertThat(noPermission.status()).as(noPermission.raw().body()).isEqualTo(403);
        assertThat(status(cashierSession)).isEqualTo("open");
        // With a manager's name and PIN the same cashier may close it, and the record names that manager.
        Res signed = close(cashierSession, 1, "The network is down", cashierToken);
        assertThat(signed.status()).as(signed.raw().body()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT \"newValues\"->>'approvedById' FROM \"AuditLog\" WHERE \"entityId\" = ? AND"
                + " \"newValues\"::text LIKE '%sync_pending_override%'").param(cashierSession).query(String.class)
                .single()).isEqualTo(withUncountedTenders(Map.of()).get("approvedById"));

        String session = openShift(adminToken);
        Res blank = close(session, 1, "   ", adminToken);
        assertThat(blank.status()).as(blank.raw().body()).isEqualTo(409);
        Res overridden = close(session, 1, "Card slip kept; the sale is re-entered tomorrow", adminToken);
        assertThat(overridden.status()).as(overridden.raw().body()).isEqualTo(200);
        assertThat(status(session)).isEqualTo("closed");
        String audit = jdbc.sql("SELECT \"newValues\"::text FROM \"AuditLog\" WHERE \"entityId\" = ? AND"
                + " \"newValues\"::text LIKE '%sync_pending_override%'").param(session).query(String.class).single();
        assertThat(audit).contains("Card slip kept").contains("pendingSyncCount");
    }
}
