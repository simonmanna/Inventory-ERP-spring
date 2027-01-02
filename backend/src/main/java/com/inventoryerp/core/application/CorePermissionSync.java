package com.inventoryerp.core.application;

import com.inventoryerp.kernel.security.Permissions;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Boot-time permission sync (port of {@code CoreModule.onModuleInit}): upserts every permission key into the
 * global catalog and appends missing keys to every "Administrator" role, so a newly added permission never
 * surfaces as a 403 for admins. Idempotent; failures are only logged.
 *
 * <p>Unlike Nest, an administrator can take the permissions of Performance &amp; Goals away from that role for good (owner
 * decision 2026-12-20): the role gets them once, with the release that brings them, and not again at every start.
 */
@Component
public class CorePermissionSync {

    private static final Logger log = LoggerFactory.getLogger(CorePermissionSync.class);

    /** Permissions that are granted once; taking them away from an administrator stays. */
    private static final String GRANTED_ONCE = "performance:";

    /**
     * Only this class may add such a key to the catalog: being new there is what tells the next start to grant it.
     */
    static boolean grantedOnce(String key) {
        return key.startsWith(GRANTED_ONCE);
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    @Value("${app.read-only:false}")
    private boolean readOnly;

    public CorePermissionSync(JdbcClient jdbc, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txm);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (readOnly) {
            return; // the main server does it, the copy receives it
        }
        Thread.ofVirtual().name("core-permission-sync").start(() -> {
            try {
                sync();
            } catch (RuntimeException e) {
                log.warn("[CoreModule] permission sync failed: {}", e.getMessage());
            }
        });
    }

    /** One transaction: a permission that is new in the catalog must not miss its one chance to be granted. */
    void sync() {
        tx.executeWithoutResult(s -> grant(addToCatalog()));
    }

    /** Adds the keys the catalog does not know yet and returns them. */
    private Set<String> addToCatalog() {
        Set<String> added = new HashSet<>();
        for (String key : Permissions.ALL) {
            String[] parts = key.split("[:.]");
            int rows = jdbc.sql("INSERT INTO \"Permission\" (\"id\", \"key\", \"resource\", \"action\", \"createdAt\")"
                            + " VALUES (gen_random_uuid()::text, ?, ?, ?, NOW()) ON CONFLICT (\"key\") DO NOTHING")
                    .params(key, parts[0], parts.length > 1 ? parts[1] : null)
                    .update();
            if (rows > 0) {
                added.add(key);
            }
        }
        return added;
    }

    private void grant(Set<String> added) {
        List<String> due = Permissions.ALL.stream().filter(k -> !grantedOnce(k) || added.contains(k)).toList();
        record Admin(String id, String[] permissions) {}
        List<Admin> admins = jdbc.sql("SELECT id, permissions FROM \"Role\" WHERE name = 'Administrator' ORDER BY id"
                        + " FOR UPDATE")
                .query((rs, n) -> new Admin(rs.getString("id"), (String[]) rs.getArray("permissions").getArray()))
                .list();
        for (Admin admin : admins) {
            Set<String> have = new LinkedHashSet<>(Arrays.asList(admin.permissions()));
            if (!have.addAll(due)) {
                continue;
            }
            jdbc.sql("UPDATE \"Role\" SET permissions = ?, \"updatedAt\" = now() WHERE id = ?")
                    .params(have.toArray(String[]::new), admin.id())
                    .update();
        }
    }
}
