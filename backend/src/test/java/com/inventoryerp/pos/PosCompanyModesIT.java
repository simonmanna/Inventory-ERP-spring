package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The modes for a company without tills ({@code erp}) and for a hotel ({@code hotel}) are saved, served and used. */
class PosCompanyModesIT extends ApiTestSupport {

    @AfterEach
    void backToCafe() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe", "capabilities", Map.of()));
    }

    @Test
    @DisplayName("ERP sells products and has no tables; its orders take products")
    void erp() {
        JsonNode s = saved("erp");
        assertThat(s.get("capabilities").get("tables").asBoolean()).isFalse();
        assertThat(s.get("capabilities").get("kds").asBoolean()).isFalse();
        ok(200, "PATCH", "/orders/settings", Map.of("lineSource", "auto"));
        assertThat(ok(200, "GET", "/orders/settings", null).get("resolved").asString()).isEqualTo("products");
    }

    @Test
    @DisplayName("a hotel has the restaurant's tables, courses, service charge and tips; its orders take the menu")
    void hotel() {
        JsonNode can = saved("hotel").get("capabilities");
        for (String k : new String[] {"tables", "courses", "kds", "serviceCharge", "tips"}) {
            assertThat(can.get(k).asBoolean()).as(k).isTrue();
        }
        ok(200, "PATCH", "/orders/settings", Map.of("lineSource", "auto"));
        assertThat(ok(200, "GET", "/orders/settings", null).get("resolved").asString()).isEqualTo("menu");
    }

    private JsonNode saved(String mode) {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", mode, "capabilities", Map.of()));
        JsonNode s = ok(200, "GET", "/pos/settings", null);
        assertThat(s.get("posMode").asString()).isEqualTo(mode);
        return s;
    }
}
