package com.inventoryerp.kernel.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** When a change of a role counts (docs/spec/performance.md SEC-9). */
class PermissionCacheIT extends ApiTestSupport {

    @Autowired
    PlatformTransactionManager txm;

    @Test
    @DisplayName("what another request reads before the change is committed is not kept afterwards")
    void countsOnceCommitted() {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, otherOrg, "C-" + role, new String[] {"product:read"})
                .update();
        String user = createUser(otherOrg, "cache-" + role + "@perm.test", "Cache@12345", role);
        new TransactionTemplate(txm).executeWithoutResult(s -> {
            jdbc.sql("UPDATE \"Role\" SET permissions = ? WHERE id = ?").params(new String[0], role).update();
            permissionService.evictAll();
            assertThat(CompletableFuture.supplyAsync(() -> permissionService.permissionsOf(otherOrg, user)).join())
                    .as("not committed yet").containsExactly("product:read");
        });
        assertThat(permissionService.permissionsOf(otherOrg, user)).isEmpty();
    }
}
