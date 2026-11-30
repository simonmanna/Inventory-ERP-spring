package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS remediation W5: provisional receipt numbers must not collide between devices. The server issues each device a
 * prefix unique in its organisation and returns it on every pull ({@code devicePrefix}), so a device enrolled by hand
 * (Android defaulted to "D1") or a browser (first 4 hex of its id) adopts the issued prefix.
 */
class SyncDevicePrefixIT extends ApiTestSupport {

    @Test
    @DisplayName("every pull returns the device's server-issued prefix; prefixes are unique per organisation")
    void pullReturnsUniquePrefix() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            JsonNode d = ok(201, "POST", "/sync/devices/register", Map.of("name", "Prefix " + UUID.randomUUID()
                    .toString().substring(0, 6), "platform", "web"));
            String issued = d.get("prefix").asString();
            Res pull = call("GET", "/sync/pull?scopes=taxes", null, Map.of("X-Device-Token", d.get("deviceToken")
                    .asString()));
            assertThat(pull.status()).as(pull.raw().body()).isEqualTo(200);
            assertThat(pull.body().get("devicePrefix")).as("devicePrefix on pull").isNotNull();
            assertThat(pull.body().get("devicePrefix").asString()).isEqualTo(issued);
            assertThat(seen.add(issued)).as("prefix %s is unique", issued).isTrue();
        }
    }
}
