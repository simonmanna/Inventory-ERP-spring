package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Gift-card manual write-off (accounting readiness 2026-12-03, breakage): a manager writes off an expired or dormant
 * card's remaining balance as breakage income, and can undo it.
 */
class GiftCardWriteOffIT extends ApiTestSupport {

    String suffix;
    String registerId;
    String sessionId;

    Res keyed(String method, String path, Object body, String token) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(int status, String method, String path, Object body) {
        Res r = keyed(method, path, body, adminToken);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "GCWO-" + suffix, "name", "Write-off till"))
                .get("id").asString();
        sessionId = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0))
                .get("id").asString();
    }

    @AfterAll
    void restore() {
        forceCloseSessions(List.of(registerId));
    }

    BigDecimal credit(String code) {
        return jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN \"Account\" a ON a.id ="
                + " l.\"accountId\" WHERE a.\"organizationId\" = ? AND a.code = ?").params(demoOrg, code)
                .query(BigDecimal.class).single();
    }

    String sell(String code, int amount, LocalDate expiresAt) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("code", code, "amount", amount, "cashSessionId",
                sessionId, "method", "cash"));
        if (expiresAt != null) {
            body.put("expiresAt", expiresAt.toString());
        }
        return money(200, "POST", "/pos/gift-cards", body).get("id").asString();
    }

    @Test
    @DisplayName("an expired card's balance is written off as breakage income (Dr 2195 / Cr 4297) and can be undone;"
            + " a card still valid is refused; the list masks codes; the generic journal reverse is refused")
    void writeOffAndUndo() {
        String validCode = "GCV-" + suffix;
        String expiredCode = "GCE-" + suffix;
        String valid = sell(validCode, 5000, LocalDate.now().plusDays(30));
        String expired = sell(expiredCode, 3000, LocalDate.now().plusDays(30));
        jdbc.sql("UPDATE \"PosGiftCard\" SET \"expiresAt\" = ? WHERE id = ?")
                .params(LocalDate.now().minusDays(2), expired).update();

        JsonNode list = ok(200, "GET", "/pos/gift-cards?filter=expired&search=" + expiredCode, null);
        assertThat(list.get("total").asLong()).isEqualTo(1);
        JsonNode row = list.get("data").get(0);
        assertThat(row.get("id").asString()).isEqualTo(expired);
        assertThat(row.get("code").asString()).isEqualTo("••••" + expiredCode.substring(
                expiredCode.length() - 4)).doesNotContain("GCE");
        assertThat(row.get("expired").asBoolean()).isTrue();
        assertThat(ok(200, "GET", "/pos/gift-cards?filter=expired&search=" + validCode, null).get("total").asLong())
                .isZero();
        assertThat(call("GET", "/pos/gift-cards?filter=nope", null, adminToken).status()).isEqualTo(400);

        Res tooEarly = keyed("POST", "/pos/gift-cards/" + valid + "/write-off", Map.of("reason", "test"), adminToken);
        assertThat(tooEarly.status()).as(tooEarly.raw().body()).isEqualTo(400);
        assertThat(tooEarly.raw().body()).contains("it can be written off once it has expired");
        Res noReason = keyed("POST", "/pos/gift-cards/" + expired + "/write-off", Map.of("reason", " "), adminToken);
        assertThat(noReason.status()).isEqualTo(400);
        Res noKey = call("POST", "/pos/gift-cards/" + expired + "/write-off", Map.of("reason", "expired"), adminToken);
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(noKey.raw().body()).contains("An Idempotency-Key header is required");

        BigDecimal liability = credit("2195");
        BigDecimal breakage = credit("4297");
        JsonNode done = money(200, "POST", "/pos/gift-cards/" + expired + "/write-off",
                Map.of("reason", "Expired, unclaimed"));
        assertThat(done.get("balance").decimalValue()).isEqualByComparingTo("0");
        assertThat(done.get("status").asString()).isEqualTo("written_off");
        assertThat(done.get("writtenOff").decimalValue()).isEqualByComparingTo("3000");
        assertThat(liability.subtract(credit("2195"))).isEqualByComparingTo("3000");
        assertThat(credit("4297").subtract(breakage)).isEqualByComparingTo("3000");
        assertThat(jdbc.sql("SELECT a.code FROM \"AccountMapping\" m JOIN \"Account\" a ON a.id = m.\"accountId\""
                + " WHERE m.\"organizationId\" = ? AND m.key = 'gift_card_breakage'").param(demoOrg)
                .query(String.class).single()).isEqualTo("4297");
        String entry = done.get("journalEntryId").asString();

        Res again = keyed("POST", "/pos/gift-cards/" + expired + "/write-off", Map.of("reason", "again"), adminToken);
        assertThat(again.status()).isEqualTo(400);
        assertThat(again.raw().body()).contains("has no balance to write off");
        assertThat(ok(200, "GET", "/pos/gift-cards?filter=written_off&search=" + expiredCode, null).get("total")
                .asLong()).isEqualTo(1);

        Res generic = keyed("POST", "/journal-entries/" + entry + "/reverse", null, adminToken);
        assertThat(generic.status()).isEqualTo(400);
        assertThat(generic.raw().body()).contains("undo the write-off");

        JsonNode undone = money(200, "POST", "/pos/gift-cards/" + expired + "/write-off/reverse",
                Map.of("reason", "Holder came back"));
        assertThat(undone.get("balance").decimalValue()).isEqualByComparingTo("3000");
        assertThat(undone.get("status").asString()).isEqualTo("active");
        assertThat(credit("2195")).isEqualByComparingTo(liability);
        assertThat(credit("4297")).isEqualByComparingTo(breakage);
        Res undoAgain = keyed("POST", "/pos/gift-cards/" + expired + "/write-off/reverse", Map.of("reason", "x"),
                adminToken);
        assertThat(undoAgain.status()).isEqualTo(400);
        assertThat(undoAgain.raw().body()).contains("has no write-off to undo");
        assertThat(jdbc.sql("SELECT string_agg(kind, ',' ORDER BY \"createdAt\", kind) FROM \"PosGiftCardLedger\""
                + " WHERE \"giftCardId\" = ?").param(expired).query(String.class).single())
                .isEqualTo("issue,write_off,write_off_reversal");
    }

    @Test
    @DisplayName("a card with no expiry date (dormant) can be written off; a written-off card cannot be spent")
    void dormantCard() {
        String code = "GCD-" + suffix;
        String id = sell(code, 2000, null);
        money(200, "POST", "/pos/gift-cards/" + id + "/write-off", Map.of("reason", "Dormant 3 years"));
        assertThat(ok(200, "GET", "/pos/gift-cards/" + code, null).get("status").asString()).isEqualTo("written_off");
        Res unknown = keyed("POST", "/pos/gift-cards/" + UUID.randomUUID() + "/write-off", Map.of("reason", "x"),
                adminToken);
        assertThat(unknown.status()).isEqualTo(404);
        Res crossTenant = keyed("POST", "/pos/gift-cards/" + id + "/write-off/reverse", Map.of("reason", "x"),
                otherToken);
        assertThat(crossTenant.status()).isIn(403, 404);
    }

    @Test
    @DisplayName("the list, the write-off and its undo need pos:write_off")
    void needsWriteOffPermission() {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "GCWO " + role,
                new String[] {"pos:read", "pos:checkout"}).update();
        String email = "gcwo-" + role.substring(0, 8) + "@demo.test";
        createUser(demoOrg, email, "Gcwo@12345", role);
        String cashier = login("DEMO", email, "Gcwo@12345");
        assertThat(call("GET", "/pos/gift-cards", null, cashier).status()).isEqualTo(403);
        String id = UUID.randomUUID().toString();
        assertThat(keyed("POST", "/pos/gift-cards/" + id + "/write-off", Map.of("reason", "x"), cashier).status())
                .isEqualTo(403);
        assertThat(keyed("POST", "/pos/gift-cards/" + id + "/write-off/reverse", Map.of("reason", "x"), cashier)
                .status()).isEqualTo(403);
    }
}
