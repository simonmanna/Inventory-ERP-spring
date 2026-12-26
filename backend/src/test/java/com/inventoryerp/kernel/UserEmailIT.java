package com.inventoryerp.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * One address is one person (docs/spec/kernel.md "Emails of users"): capitals make no second user and keep nobody out,
 * and someone who was removed can be entered again.
 */
class UserEmailIT extends ApiTestSupport {

    static final String PASSWORD = "Shop@123456";

    static String name() {
        return "Anna." + UUID.randomUUID().toString().substring(0, 8);
    }

    Res create(String email) {
        return as("POST", "/users", Map.of("email", email, "password", PASSWORD, "firstName", "Anna", "roleIds",
                List.of()));
    }

    String created(String email) {
        Res r = create(email);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        assertThat(r.body().get("email").asString()).as("kept as typed").isEqualTo(email);
        return r.body().get("id").asString();
    }

    Res signIn(String email, String password) {
        return call("POST", "/auth/login", Map.of("organizationCode", "DEMO", "email", email, "password", password),
                (String) null);
    }

    long tokens(String userId) {
        return jdbc.sql("SELECT count(*) FROM \"OneTimeToken\" WHERE \"userId\" = ? AND purpose::text ="
                + " 'password_reset'").param(userId).query(Long.class).single();
    }

    @Test
    @DisplayName("capitals: signs in with any, is no second user, the password reset finds the person")
    void capitals() {
        String email = name() + "@Demo.test";
        String id = created(email);
        for (String typed : List.of(email, email.toLowerCase(), email.toUpperCase())) {
            Res in = signIn(typed, PASSWORD);
            assertThat(in.status()).as(typed + " → " + in.raw().body()).isEqualTo(200);
            assertThat(in.body().get("user").get("id").asString()).isEqualTo(id);
        }
        assertThat(signIn(email.toLowerCase(), "Wrong@123456").status()).isEqualTo(401);
        assertThat(jdbc.sql("SELECT \"failedLoginCount\" FROM \"User\" WHERE id = ?").param(id)
                .query(Integer.class).single())
                .as("a wrong password counts for the person, however the address was typed").isEqualTo(1);

        Res second = create(email.toLowerCase());
        assertThat(second.status()).as(second.raw().body()).isEqualTo(409);
        assertThat(second.body().get("message").asString())
                .isEqualTo("A user with email \"" + email.toLowerCase() + "\" already exists");
        Res invited = as("POST", "/organizations/users/invite", Map.of("email", email, "firstName", "Anna"));
        assertThat(invited.status()).as(invited.raw().body()).isEqualTo(409);

        String other = created(name() + "@demo.test");
        Res taken = as("PATCH", "/users/" + other, Map.of("email", email.toUpperCase()));
        assertThat(taken.status()).as(taken.raw().body()).isEqualTo(409);
        assertThat(taken.body().get("message").asString()).endsWith("is already in use");
        assertThat(ok(200, "PATCH", "/users/" + id, Map.of("email", email.toLowerCase())).get("email").asString())
                .as("one's own address in other letters").isEqualTo(email.toLowerCase());

        assertThat(call("POST", "/auth/forgot-password", Map.of("email", email.toUpperCase(), "organizationCode",
                "DEMO"), (String) null).status()).isEqualTo(201);
        assertThat(tokens(id)).isEqualTo(1);
    }

    @Test
    @DisplayName("two users made earlier whose addresses differ in capitals only: each signs in with the own spelling")
    void olderTwins() {
        String email = name() + "@demo.test";
        String first = createUser(demoOrg, email, PASSWORD, null);
        String second = createUser(demoOrg, email.toLowerCase(), "Other@123456", null);
        assertThat(signIn(email, PASSWORD).body().get("user").get("id").asString()).isEqualTo(first);
        assertThat(signIn(email.toLowerCase(), "Other@123456").body().get("user").get("id").asString())
                .isEqualTo(second);
    }

    @Test
    @DisplayName("a removed user can be entered again: a new user, the history stays with the old one")
    void enteredAgain() {
        String email = name() + "@demo.test";
        String old = created(email);
        ok(204, "DELETE", "/users/" + old, null);
        assertThat(signIn(email, PASSWORD).status()).isEqualTo(401);

        String again = created(email.toLowerCase());
        assertThat(again).isNotEqualTo(old);
        assertThat(signIn(email, PASSWORD).body().get("user").get("id").asString()).isEqualTo(again);
        Map<String, Object> row = new LinkedHashMap<>(jdbc.sql("SELECT email, \"deletedAt\" IS NOT NULL AS removed FROM"
                + " \"User\" WHERE id = ?").param(old).query().singleRow());
        assertThat(row.get("removed")).isEqualTo(true);
        assertThat(row.get("email")).isEqualTo("removed-" + old.substring(0, 8) + "-" + email);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'User' AND \"entityId\" = ? AND"
                + " \"oldValues\"::text LIKE '%' || ? || '%' AND action::text = 'update'").params(old, email)
                .query(Long.class).single()).as("the audit trail says whose address it was").isGreaterThanOrEqualTo(1);

        // the same through the invitation of the company settings, and when another user takes the address over
        ok(204, "DELETE", "/users/" + again, null);
        Res invited = as("POST", "/organizations/users/invite", Map.of("email", email, "firstName", "Anna"));
        assertThat(invited.status()).as(invited.raw().body()).isEqualTo(201);
        String third = jdbc.sql("SELECT id FROM \"User\" WHERE email = ? AND \"organizationId\" = ?")
                .params(email.toLowerCase(), demoOrg).query(String.class).single();
        ok(204, "DELETE", "/users/" + third, null);
        String other = created(name() + "@demo.test");
        assertThat(ok(200, "PATCH", "/users/" + other, Map.of("email", email)).get("email").asString())
                .isEqualTo(email);
    }
}
