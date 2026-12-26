package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A till PIN locked by wrong tries (docs/spec/kernel.md "A locked till PIN"): the staff list shows it, and the manager
 * lifts it with a new PIN or with Unlock.
 */
class PinLockIT extends ApiTestSupport {

    static final String EMAIL = "till-" + UUID.randomUUID().toString().substring(0, 8) + "@demo.test";

    String cashier() {
        String role = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Cashier'"
                + " AND \"deletedAt\" IS NULL").param(demoOrg).query(String.class).single();
        String id = ok(201, "POST", "/users", Map.of("email", EMAIL, "password", "Shop@123456", "firstName", "Till",
                "roleIds", List.of(role))).get("id").asString();
        setPin(id, "2468");
        return id;
    }

    void setPin(String user, String pin) {
        Res set = as("POST", "/users/" + user + "/pin", Map.of("pin", pin));
        assertThat(set.status()).as(set.raw().body()).isIn(200, 201);
    }

    Res signIn(String user, String pin) {
        return as("POST", "/pos/auth/pin-login", Map.of("userId", user, "pin", pin));
    }

    /** Ten wrong tries lock the PIN. */
    void lock(String user, String right) {
        for (int i = 0; i < 10; i++) {
            assertThat(signIn(user, "1357").body().get("message").asString()).isEqualTo("Invalid PIN");
        }
        assertThat(signIn(user, right).body().get("message").asString()).startsWith("Account locked. Try again in ");
    }

    JsonNode lockedUntil(String user) {
        JsonNode listed = ok(200, "GET", "/users?search=" + EMAIL, null).get("data").get(0);
        assertThat(listed.get("id").asString()).isEqualTo(user);
        assertThat(ok(200, "GET", "/users/" + user, null).get("lockedUntil")).as("the same on the user's own page")
                .isEqualTo(listed.get("lockedUntil"));
        return listed.get("lockedUntil");
    }

    @Test
    @DisplayName("locked after ten wrong tries: the staff list says so, a new PIN works at once, and so does Unlock")
    void newPinOrUnlock() {
        String user = cashier();
        assertThat(lockedUntil(user).isNull()).isTrue();

        lock(user, "2468");
        assertThat(Instant.parse(lockedUntil(user).asString()))
                .isBetween(Instant.now().plusSeconds(13 * 60), Instant.now().plusSeconds(15 * 60 + 5));
        setPin(user, "8642");
        assertThat(lockedUntil(user).isNull()).as("the new PIN ends the lock").isTrue();
        assertThat(signIn(user, "8642").status()).isEqualTo(200);

        lock(user, "8642");
        assertThat(lockedUntil(user).isNull()).isFalse();
        assertThat(as("POST", "/users/" + user + "/unlock", null).status()).isIn(200, 201);
        assertThat(lockedUntil(user).isNull()).isTrue();
        assertThat(signIn(user, "8642").status()).isEqualTo(200);
    }
}
