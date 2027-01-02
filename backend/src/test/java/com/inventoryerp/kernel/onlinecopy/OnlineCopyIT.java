package com.inventoryerp.kernel.onlinecopy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.auth.AuthService;
import com.inventoryerp.kernel.auth.AuthService.RequestInfo;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

/** ADR-S118: the clock a main server sends, what the copy says about itself, and signing in on a copy. */
class OnlineCopyIT extends ApiTestSupport {

    @Autowired
    AuthService auth;

    ServerClock clock(boolean readOnly, boolean write) {
        return new ServerClock(jdbc, new SimpleMeterRegistry(), readOnly, write);
    }

    @Test
    @DisplayName("the main server writes time and counters; only the copy reads them as 'data as of'")
    void clockTravels() {
        jdbc.sql("DELETE FROM \"ServerClock\"").update();
        clock(false, false).tick();
        clock(true, true).tick();
        assertThat(clock(true, false).dataAsOf()).as("nothing written when off, or on a copy").isEmpty();

        clock(false, true).tick();
        assertThat(clock(true, false).dataAsOf()).get()
                .satisfies(at -> assertThat(at).isCloseTo(Instant.now(), org.assertj.core.api.Assertions.within(1, ChronoUnit.MINUTES)));
        assertThat(clock(false, true).dataAsOf()).as("a main server has no 'as of'").isEmpty();
        assertThat(jdbc.sql("SELECT counters IS NOT NULL FROM \"ServerClock\" WHERE id = 'counters'").query(Boolean.class)
                .single()).isTrue();

        Instant before = jdbc.sql("SELECT at FROM \"ServerClock\" WHERE id = 'counters'")
                .query(java.sql.Timestamp.class).single().toInstant();
        clock(false, true).tick();
        assertThat(jdbc.sql("SELECT at FROM \"ServerClock\" WHERE id = 'counters'").query(java.sql.Timestamp.class)
                .single().toInstant()).as("unchanged counters are not sent again").isEqualTo(before);
    }

    @Test
    @DisplayName("the health line says when the copy is behind")
    void health() {
        jdbc.sql("DELETE FROM \"ServerClock\"").update();
        CopyHealthCheck check = new CopyHealthCheck(clock(true, false));
        assertThat(check.problems()).isEqualTo("The main server has never sent its clock");
        jdbc.sql("INSERT INTO \"ServerClock\" (id, at) VALUES ('clock', now() - interval '20 minutes')").update();
        assertThat(check.problems()).isEqualTo("The newest data is 20 minutes old");
        jdbc.sql("UPDATE \"ServerClock\" SET at = now()").update();
        assertThat(check.problems()).isNull();
    }

    @Test
    @DisplayName("GET /server/mode needs no sign-in; a main server is not read-only")
    void mode() {
        JsonNode body = call("GET", "/server/mode", null, (String) null).body();
        assertThat(body.get("readOnly").asBoolean()).isFalse();
        assertThat(body.get("dataAsOf").isNull()).isTrue();
    }

    @Test
    @DisplayName("on a copy a sign-in leaves the User row alone, and ten wrong passwords still lock")
    void signInOnACopy() {
        String email = "admin@demo.test";
        RequestInfo req = new RequestInfo("10.9.9.9", "test", null);
        String userRow = "SELECT \"User\"::text FROM \"User\" WHERE email = ? AND \"organizationId\" = ?";
        String before = jdbc.sql(userRow).params(email, demoOrg).query(String.class).single();
        AuthService target = AopTestUtils.getUltimateTargetObject(auth);
        jdbc.sql("DELETE FROM \"LoginAttempt\" WHERE email = ?").param(email).update();
        ReflectionTestUtils.setField(target, "readOnly", true);
        try {
            assertThat(auth.login("DEMO", email, "Admin@123", req)).containsKey("accessToken");
            for (int i = 0; i < 10; i++) {
                assertThatThrownBy(() -> auth.login("DEMO", email, "wrong", req)).hasMessage("Invalid credentials");
            }
            assertThatThrownBy(() -> auth.login("DEMO", email, "Admin@123", req))
                    .hasMessage("Account temporarily locked; try again later");
        } finally {
            ReflectionTestUtils.setField(target, "readOnly", false);
            jdbc.sql("DELETE FROM \"LoginAttempt\" WHERE email = ?").param(email).update();
        }
        assertThat(jdbc.sql(userRow).params(email, demoOrg).query(String.class).single()).isEqualTo(before);
    }
}
