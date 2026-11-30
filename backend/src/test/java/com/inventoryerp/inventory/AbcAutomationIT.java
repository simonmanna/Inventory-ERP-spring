package com.inventoryerp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.inventory.application.AbcAutomationService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** IIP E8: opt-in nightly ABC refresh and the {@code cycle_count_due} alert (both off by default). */
class AbcAutomationIT extends ApiTestSupport {

    static final String TYPE = "cycle_count_due";

    @Autowired
    AbcAutomationService automation;

    static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterAll
    void settingsOff() {
        call("DELETE", "/settings/inventory.abcAutoRefresh?scopeType=organization", null, adminToken);
        call("DELETE", "/settings/inventory.cycleCountDueAlerts?scopeType=organization", null, adminToken);
    }

    <T> T tenant(String org, Supplier<T> work) {
        List<T> out = new ArrayList<>(1);
        TenantContext.run(TenantContext.TenantStore.organization(org), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> out.add(work.get())));
        return out.getFirst();
    }

    long events(String org, String loc) {
        return tenant(org, () -> jdbc.sql("SELECT count(*) FROM \"AlertEvent\" WHERE \"organizationId\" = ? AND"
                + " \"subjectKey\" = ?").params(org, "location:" + loc).query(Long.class).single());
    }

    Instant classifiedAt(String loc) {
        return tenant(demoOrg, () -> jdbc.sql("SELECT max(\"classifiedAt\") FROM \"WarehouseAbcClass\" WHERE"
                + " \"organizationId\" = ? AND \"locationId\" = ?").params(demoOrg, loc).query(Timestamp.class).single()
                .toInstant());
    }

    /** A DEMO warehouse with one stocked, never-counted product, classified once. */
    String classifiedLocation() {
        String loc = ok(201, "POST", "/inventory/locations", Map.of("code", "ABC-" + suffix(), "name", "ABC auto "
                + suffix(), "type", "warehouse")).get("id").asString();
        String product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true, 'AVCO', 4,"
                + " now())").params(product, demoOrg, "ABCP-" + suffix(), "ABC item " + suffix()).update();
        String admin = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        ok(200, "POST", "/inventory/direct-stock/in", Map.of("locationId", loc, "responsibleById", admin,
                "approvedById", admin, "items", List.of(Map.of("productId", product, "quantity", 3, "unitCost", 4))));
        Res c = as("POST", "/warehouse/locations/" + loc + "/abc/classify", null);
        assertThat(c.status()).as(c.raw().body()).isLessThan(300);
        return loc;
    }

    @Test
    @DisplayName("nightly refresh: off by default; on, it reclassifies classified locations of that organization only")
    void refresh() {
        settingsOff();
        String loc = classifiedLocation();
        // Push the stored time back so a refresh is visible.
        jdbc.sql("UPDATE \"WarehouseAbcClass\" SET \"classifiedAt\" = now() - interval '3 days' WHERE \"locationId\" = ?")
                .param(loc).update();
        Instant before = classifiedAt(loc);
        int off = TenantContext.run(TenantContext.TenantStore.organization(demoOrg), automation::refreshIfEnabled);
        assertThat(off).as("default off").isZero();
        assertThat(classifiedAt(loc)).isEqualTo(before);

        ok(200, "PUT", "/settings/inventory.abcAutoRefresh", Map.of("value", true, "scopeType", "organization"));
        int on = TenantContext.run(TenantContext.TenantStore.organization(demoOrg), automation::refreshIfEnabled);
        assertThat(on).isGreaterThanOrEqualTo(1);
        assertThat(classifiedAt(loc)).isAfter(before.plus(1, ChronoUnit.DAYS));

        // The other organization did not switch it on: nothing runs there, and DEMO's setting is not theirs.
        int other = TenantContext.run(TenantContext.TenantStore.organization(otherOrg), automation::refreshIfEnabled);
        assertThat(other).isZero();
        assertThat(call("PUT", "/settings/inventory.abcAutoRefresh", Map.of("value", true, "scopeType",
                "organization"), weakToken()).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("cycle_count_due: no alert until switched on; then one per due location, deduped; count holders get it")
    void dueAlert() {
        settingsOff();
        String loc = classifiedLocation();
        ok(200, "PUT", "/alerts/rules/" + TYPE, Map.of("enabled", true, "repeatEvery", "weekly", "channels",
                List.of("in_app")));
        ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(events(demoOrg, loc)).as("setting off").isZero();

        ok(200, "PUT", "/settings/inventory.cycleCountDueAlerts", Map.of("value", true, "scopeType", "organization"));
        JsonNode run = ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(run.get("raised").get(TYPE).asInt()).isGreaterThanOrEqualTo(1);
        assertThat(events(demoOrg, loc)).isEqualTo(1);
        ok(201, "POST", "/alerts/run", Map.of("alertType", TYPE));
        assertThat(events(demoOrg, loc)).as("deduped").isEqualTo(1);
        assertThat(events(otherOrg, loc)).as("tenant isolation").isZero();

        JsonNode rule = null;
        for (JsonNode r : ok(200, "GET", "/alerts/rules", null)) {
            if (TYPE.equals(r.get("alertType").asString())) {
                rule = r;
            }
        }
        assertThat(rule).isNotNull();
        assertThat(rule.get("recipientPermission").asString()).isEqualTo(Permissions.INVENTORY_COUNT__SUBMIT);
        assertThat(call("POST", "/alerts/run", Map.of("alertType", TYPE), weakToken()).status()).isEqualTo(403);
    }
}
