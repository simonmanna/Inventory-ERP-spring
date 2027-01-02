package com.inventoryerp.kernel.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** ADR-S120: a company that moved to its own server cannot be worked on here, whoever asks; the others can. */
class CompanyMoveIT extends ApiTestSupport {

    @Test
    @DisplayName("a moved company: no sign-in, no request, no timer; undone by taking the row away")
    void moved() {
        String code = "mv-" + UUID.randomUUID().toString().substring(0, 8);
        String email = "owner@" + code + ".test";
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Moving Co", "adminEmail", email, "adminFirstName", "Owner", "adminPassword", "Owner@12345",
                "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        String org = boot.body().get("organization").get("id").asString();
        String token = login(code, email, "Owner@12345");
        assertThat(call("GET", "/products", null, token).status()).isEqualTo(200);

        jdbc.sql("INSERT INTO \"CompanyMove\" (id) VALUES (?)").param(org).update();
        try {
            for (Res r : new Res[] {call("GET", "/products", null, token),
                    call("POST", "/partners", Map.of("name", "Late customer"), token),
                    call("POST", "/auth/login", Map.of("organizationCode", code, "email", email, "password",
                            "Owner@12345"), (String) null)}) {
                assertThat(r.status()).as(r.raw().body()).isEqualTo(403);
                assertThat(r.body().get("message").asString()).isEqualTo(CompanyMoved.MESSAGE);
            }
            assertThatThrownBy(() -> TenantContext.run(TenantStore.organization(org),
                    () -> jdbc.sql("UPDATE \"Partner\" SET name = name").update()))
                    .satisfies(e -> assertThat(CompanyMoved.is(e)).isTrue());
            assertThat(call("GET", "/products", null, adminToken).status()).as("another company").isEqualTo(200);
        } finally {
            jdbc.sql("DELETE FROM \"CompanyMove\" WHERE id = ?").param(org).update();
        }
        assertThat(call("GET", "/products", null, token).status()).isEqualTo(200);
    }
}
