package com.inventoryerp.core.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** What a restart does to the role Administrator (docs/spec/performance.md SEC-9). */
class CorePermissionSyncIT extends ApiTestSupport {

    private static final String NEW_KEY = Permissions.PERFORMANCE__APPROVE_OWN;

    @Autowired
    CorePermissionSync sync;

    String role;

    @BeforeAll
    void administrator() {
        role = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = 'Administrator'").param(otherOrg)
                .query(String.class).single();
    }

    void without(String... keys) {
        jdbc.sql("UPDATE \"Role\" SET permissions = ? WHERE id = ?").params(Permissions.ALL.stream()
                .filter(k -> !List.of(keys).contains(k)).toArray(String[]::new), role).update();
    }

    List<String> held() {
        return jdbc.sql("SELECT permissions FROM \"Role\" WHERE id = ?").param(role)
                .query((rs, n) -> Arrays.asList((String[]) rs.getArray(1).getArray())).single();
    }

    @Test
    @DisplayName("a permission of Performance & Goals taken away from the administrators stays away, any other comes back")
    void takenAwayStaysAway() {
        without(Permissions.PERFORMANCE__READ, NEW_KEY, Permissions.PRODUCT__READ);
        sync.sync();
        assertThat(held()).contains(Permissions.PRODUCT__READ, Permissions.PERFORMANCE__SELF)
                .doesNotContain(Permissions.PERFORMANCE__READ, NEW_KEY);
    }

    @Test
    @DisplayName("a new one reaches the administrators with the first start of the release that brings it, and only then")
    void newOneOnce() {
        jdbc.sql("DELETE FROM \"Permission\" WHERE key = ?").param(NEW_KEY).update();
        without(Permissions.PERFORMANCE__READ, NEW_KEY);
        sync.sync();
        assertThat(held()).contains(NEW_KEY).doesNotContain(Permissions.PERFORMANCE__READ);
        assertThat(jdbc.sql("SELECT resource || '/' || action FROM \"Permission\" WHERE key = ?").param(NEW_KEY)
                .query(String.class).list()).containsExactly("performance/approve_own");
        without(NEW_KEY);
        sync.sync();
        assertThat(held()).doesNotContain(NEW_KEY);
    }

    @Test
    @DisplayName("a company created before that start has finished does not cost the others the new permission")
    void newCompanyFirst() {
        jdbc.sql("DELETE FROM \"Permission\" WHERE key = ?").param(NEW_KEY).update();
        without(NEW_KEY);
        OrganizationsService.upsertPermissionCatalog(jdbc);
        sync.sync();
        assertThat(held()).contains(NEW_KEY);
    }
}
