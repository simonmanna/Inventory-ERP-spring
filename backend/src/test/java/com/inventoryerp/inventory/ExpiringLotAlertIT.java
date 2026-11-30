package com.inventoryerp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import com.inventoryerp.kernel.tenancy.TenantContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** IIP E2: the expiring-lot alert (type {@code expiring_lot}), its lead-days setting, dedupe and recipients. */
class ExpiringLotAlertIT extends ApiTestSupport {

    static final String TYPE = "expiring_lot";

    static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    String lotProduct(String org) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"costingMethod\","
                        + " \"costPrice\", \"batchTracking\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', 'FIFO', 2,"
                        + " true, now())")
                .params(id, org, "EL-" + suffix(), "Lot item " + suffix()).update();
        return id;
    }

    String token(String org) {
        return org.equals(demoOrg) ? adminToken : otherToken;
    }

    String userOf(String org) {
        return jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(org).query(String.class).single();
    }

    String location(String org) {
        if (!org.equals(demoOrg)) {
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"InventoryLocation\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES"
                    + " (?, ?, ?, 'Expiry loc', now())").params(id, org, "EX-" + suffix()).update();
            return id;
        }
        Res r = call("POST", "/inventory/locations", Map.of("code", "EX-" + suffix(), "name", "Expiry loc", "type",
                "warehouse"), token(org));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("id").asString();
    }

    /**
     * A lot received through the engine (ledger, quant and lot stay consistent), then its expiry moved to
     * {@code expiresInDays} from now (the expiry date alone never changes quantities).
     */
    String lot(String org, String product, String loc, int expiresInDays, int qty) {
        String number = "LOT-" + suffix();
        if (!org.equals(demoOrg)) {
            // The other organization has no inventory accounts set up: its lot is a plain row (its integrity is not
            // checked by any suite); DEMO's lots always go through the engine.
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"InventoryBatch\" (id, \"organizationId\", \"productId\", \"locationId\","
                            + " \"batchNumber\", quantity, \"unitCost\", \"expiryDate\", \"receivedAt\", \"isActive\","
                            + " \"updatedAt\") VALUES (?, ?, ?, ?, ?, ?, 2, ?, now(), true, now())")
                    .params(id, org, product, loc, number, qty,
                            Timestamp.from(Instant.now().plus(expiresInDays, ChronoUnit.DAYS)))
                    .update();
            return id;
        }
        String user = userOf(org);
        Res in = call("POST", "/inventory/direct-stock/in", Map.of("locationId", loc, "responsibleById", user,
                "approvedById", user, "items", List.of(Map.of("productId", product, "quantity", qty, "unitCost", 2,
                        "batchNumber", number, "expiryDate", "2099-12-31"))), token(org));
        assertThat(in.status()).as(in.raw().body()).isEqualTo(200);
        String id = jdbc.sql("SELECT id FROM \"InventoryBatch\" WHERE \"organizationId\" = ? AND \"productId\" = ? AND"
                + " \"batchNumber\" = ?").params(org, product, number).query(String.class).single();
        jdbc.sql("UPDATE \"InventoryBatch\" SET \"expiryDate\" = ? WHERE id = ?")
                .params(Timestamp.from(Instant.now().plus(expiresInDays, ChronoUnit.DAYS)), id).update();
        return id;
    }

    /** Runs inside a tenant transaction (AlertEvent and Notification are under strict row-level security in CI). */
    <T> T tenant(String org, Supplier<T> work) {
        List<T> out = new ArrayList<>(1);
        TenantContext.run(TenantContext.TenantStore.organization(org), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> out.add(work.get())));
        return out.getFirst();
    }

    long events(String org, String lotId) {
        return tenant(org, () -> jdbc.sql("SELECT count(*) FROM \"AlertEvent\" WHERE \"organizationId\" = ? AND"
                + " \"subjectKey\" LIKE ?").params(org, "lot:" + lotId + ":%").query(Long.class).single());
    }

    /** A DEMO user whose role holds exactly {@code permission}; returns the user id. */
    String userHolding(String permission) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "El-" + role, new String[] {permission})
                .update();
        return createUser(demoOrg, "el-" + UUID.randomUUID() + "@demo.test", "Some@12345", role);
    }

    long bells(String userId) {
        return tenant(demoOrg, () -> jdbc.sql("SELECT count(*) FROM \"Notification\" WHERE \"organizationId\" = ? AND"
                + " \"userId\" = ? AND category = 'alerts'").params(demoOrg, userId).query(Long.class).single());
    }

    @Test
    @DisplayName("lots inside the lead days alert once per state; the setting and the rule threshold set the window")
    void expiringLots() {
        call("DELETE", "/settings/inventory.expiryAlertDays?scopeType=organization", null, adminToken);
        ok(200, "PUT", "/alerts/rules/" + TYPE, Map.of("enabled", true, "repeatEvery", "weekly", "channels",
                List.of("in_app")));
        String p = lotProduct(demoOrg);
        String loc = location(demoOrg);
        String soon = lot(demoOrg, p, loc, 5, 4);
        String expired = lot(demoOrg, p, loc, -2, 1);
        String far = lot(demoOrg, p, loc, 60, 3);
        String approver = userHolding(Permissions.INVENTORY_DOC__APPROVE);
        String bystander = userHolding(Permissions.ALERTS__READ);

        JsonNode run = ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(run.get("raised").get(TYPE).asInt()).isGreaterThanOrEqualTo(2);
        assertThat(events(demoOrg, soon)).isEqualTo(1);
        assertThat(events(demoOrg, expired)).isEqualTo(1);
        assertThat(events(demoOrg, far)).as("outside the default 30 lead days").isZero();
        assertThat(jdbc.sql("SELECT severity FROM \"AlertEvent\" WHERE \"organizationId\" = ? AND \"subjectKey\" LIKE ?")
                .params(demoOrg, "lot:" + expired + ":expired%").query(String.class).single()).isEqualTo("critical");

        assertThat(bells(approver)).as("inventory_doc:approve holders receive it").isEqualTo(1);
        assertThat(bells(bystander)).as("alerts:read alone does not").isZero();

        // Deduped: the same state in the same period does not alert again.
        ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(events(demoOrg, soon)).isEqualTo(1);

        // The organization setting widens the window.
        ok(200, "PUT", "/settings/inventory.expiryAlertDays", Map.of("value", 90, "scopeType", "organization"));
        ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(events(demoOrg, far)).isEqualTo(1);

        // A rule threshold overrides the setting.
        String later = lot(demoOrg, p, loc, 45, 2);
        ok(200, "PUT", "/alerts/rules/" + TYPE, Map.of("enabled", true, "threshold", 10, "repeatEvery", "weekly",
                "channels", List.of("in_app")));
        ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(events(demoOrg, later)).isZero();
        call("DELETE", "/settings/inventory.expiryAlertDays?scopeType=organization", null, adminToken);
        ok(200, "PUT", "/alerts/rules/" + TYPE, Map.of("enabled", true, "repeatEvery", "weekly", "channels",
                List.of("in_app")));

        // Another organization's scan never raises DEMO's lots, and DEMO's never raises theirs.
        String op = lotProduct(otherOrg);
        String oloc = location(otherOrg);
        String otherLot = lot(otherOrg, op, oloc, 1, 5);
        ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(events(demoOrg, otherLot)).isZero();
        assertThat(events(otherOrg, soon)).isZero();
    }

    @Test
    @DisplayName("recipients default to inventory_doc:approve holders; the rule lists it; 403 without alerts:manage")
    void recipients() {
        JsonNode rules = ok(200, "GET", "/alerts/rules", null);
        JsonNode rule = null;
        for (JsonNode r : rules) {
            if (TYPE.equals(r.get("alertType").asString())) {
                rule = r;
            }
        }
        assertThat(rule).isNotNull();
        assertThat(rule.get("thresholdUnit").asString()).isEqualTo("days");
        assertThat(rule.get("recipientPermission").asString()).isEqualTo(Permissions.INVENTORY_DOC__APPROVE);
        assertThat(call("POST", "/alerts/run", Map.of("alertType", TYPE), weakToken()).status()).isEqualTo(403);
    }
}
