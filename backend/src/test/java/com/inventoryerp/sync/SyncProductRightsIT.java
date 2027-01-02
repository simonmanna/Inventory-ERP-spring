package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/** Who may add, change and delete a product from a till or phone (docs/spec/sync.md, "Products from a device"). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncProductRightsIT extends ApiTestSupport {

    String deviceId;
    String token;
    int seq;

    @BeforeAll
    void setUp() {
        JsonNode d = ok(201, "POST", "/sync/devices/register", Map.of("name", "Rights phone " + sfx(), "platform",
                "android"));
        deviceId = d.get("id").asString();
        token = d.get("deviceToken").asString();
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    /** An active person of the company whose only role has these rights. */
    String person(String... rights) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES (?,"
                + " ?, ?, false, ?, now())").params(role, demoOrg, "Rights-" + role, rights).update();
        return createUser(demoOrg, "rights-" + UUID.randomUUID() + "@demo.test", "Some@12345", role);
    }

    JsonNode push(String actor, String type, Map<String, Object> payload) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(Map.of("opId",
                UUID.randomUUID().toString(), "deviceSeq", ++seq, "type", type, "actorUserId", actor, "occurredAt",
                Instant.now().toString(), "payload", payload))),
                Map.of("X-Device-Token", token, "X-Sync-Protocol", "2.0"));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    void refused(String actor, String type, Map<String, Object> payload) {
        JsonNode r = push(actor, type, payload);
        assertThat(r.get("status").asString()).as(type + " " + r).isEqualTo("failed");
        assertThat(r.get("httpStatus").asInt()).isEqualTo(403);
        assertThat(r.get("code").asString()).isEqualTo("PERMISSION_DENIED");
    }

    void applied(String actor, String type, Map<String, Object> payload) {
        JsonNode r = push(actor, type, payload);
        assertThat(r.get("status").asString()).as(type + " " + r).isEqualTo("applied");
    }

    static Map<String, Object> product(String id, String name) {
        return Map.of("id", id, "name", name, "salesPrice", 300, "costPrice", 100, "productType", "service");
    }

    String name(String id) {
        return jdbc.sql("SELECT name FROM \"Product\" WHERE id = ? AND \"deletedAt\" IS NULL").param(id)
                .query(String.class).optional().orElse(null);
    }

    @Test
    @DisplayName("a person who only sells cannot add, change or delete a product")
    void onlySells() {
        String cashier = person("pos:use", "product:read");
        String id = UUID.randomUUID().toString();
        refused(cashier, "product.upsert", product(id, "Not allowed"));
        assertThat(name(id)).isNull();

        applied(person("product:create"), "product.upsert", product(id, "Tea " + id));
        refused(cashier, "product.upsert", product(id, "Changed"));
        refused(cashier, "product.delete", Map.of("id", id));
        assertThat(name(id)).isEqualTo("Tea " + id);
    }

    @Test
    @DisplayName("a new product needs the right to add or to change, as on the phone; a change and a deletion their own right")
    void eachRight() {
        String adds = person("product:create");
        String changes = person("product:update");
        String deletes = person("product:delete");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();

        applied(adds, "product.upsert", product(first, "First " + first));
        applied(changes, "product.upsert", product(second, "Second " + second));
        refused(deletes, "product.upsert", product(UUID.randomUUID().toString(), "Third"));

        refused(adds, "product.upsert", product(first, "Changed"));
        applied(changes, "product.upsert", product(first, "Changed " + first));
        assertThat(name(first)).isEqualTo("Changed " + first);

        refused(changes, "product.delete", Map.of("id", first));
        applied(deletes, "product.delete", Map.of("id", first));
        assertThat(name(first)).isNull();
    }
}
