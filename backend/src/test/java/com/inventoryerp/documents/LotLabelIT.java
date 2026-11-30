package com.inventoryerp.documents;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** IIP E6: lot labels (lot number + expiry) and prep / use-by labels, PDF and ZPL. */
class LotLabelIT extends ApiTestSupport {

    String sfx;
    String product;
    String lot;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 8);
        product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"batchTracking\","
                        + " \"costingMethod\", \"costPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'stockable', true, 'FIFO', 3,"
                        + " now())")
                .params(product, demoOrg, "LOTL-" + sfx, "Chicken stock " + sfx).update();
        String loc = ok(201, "POST", "/inventory/locations", Map.of("code", "LL-" + sfx, "name", "Label loc", "type",
                "warehouse")).get("id").asString();
        String admin = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        ok(200, "POST", "/inventory/direct-stock/in", Map.of("locationId", loc, "responsibleById", admin, "approvedById",
                admin, "items", List.of(Map.of("productId", product, "quantity", 5, "unitCost", 3, "batchNumber",
                        "B-" + sfx, "expiryDate", "2027-03-31"))));
        lot = jdbc.sql("SELECT id FROM \"InventoryBatch\" WHERE \"productId\" = ? AND \"batchNumber\" = ?")
                .params(product, "B-" + sfx).query(String.class).single();
    }

    HttpResponse<byte[]> render(Map<String, Object> body, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/labels/render"))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    @DisplayName("lot labels: sources by lot number; ZPL carries lot, expiry and the lot barcode; PDF renders")
    void lotLabels() throws Exception {
        JsonNode sources = ok(200, "GET", "/labels/sources/lot?search=B-" + sfx, null);
        assertThat(sources).hasSize(1);
        assertThat(sources.get(0).get("code").asString()).isEqualTo("B-" + sfx);
        assertThat(sources.get(0).get("note").asString()).isEqualTo("EXP 2027-03-31");

        HttpResponse<byte[]> zpl = render(Map.of("type", "lot", "ids", List.of(lot), "format", "zpl", "symbology",
                "code128"), adminToken);
        assertThat(zpl.statusCode()).isEqualTo(200);
        String text = new String(zpl.body(), StandardCharsets.UTF_8);
        assertThat(text).contains("Chicken stock " + sfx).contains("Lot B-" + sfx).contains("EXP 2027-03-31")
                .contains("^BCN").contains("^FDB-" + sfx + "^FS");
        HttpResponse<byte[]> pdf = render(Map.of("type", "lot", "ids", List.of(lot)), adminToken);
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(new String(pdf.body(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        // Another organization cannot print DEMO's lot, nor list it.
        assertThat(render(Map.of("type", "lot", "ids", List.of(lot)), otherToken).statusCode()).isEqualTo(404);
        Res other = call("GET", "/labels/sources/lot?search=B-" + sfx, null, otherToken);
        assertThat(other.status()).isEqualTo(200);
        assertThat(other.body()).isEmpty();
    }

    @Test
    @DisplayName("prep labels: prep date and use-by from days or a date; one of them is required; 403 without label:print")
    void prepLabels() throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("type", "prep", "ids", List.of(product), "format", "zpl",
                "prepDate", "2026-11-30", "useByDays", 3));
        HttpResponse<byte[]> zpl = render(body, adminToken);
        assertThat(zpl.statusCode()).isEqualTo(200);
        assertThat(new String(zpl.body(), StandardCharsets.UTF_8)).contains("Prep 2026-11-30")
                .contains("USE BY 2026-12-03");
        body.remove("useByDays");
        body.put("useBy", "2026-12-01");
        assertThat(new String(render(body, adminToken).body(), StandardCharsets.UTF_8)).contains("USE BY 2026-12-01");
        body.remove("useBy");
        HttpResponse<byte[]> missing = render(body, adminToken);
        assertThat(missing.statusCode()).isEqualTo(400);
        assertThat(new String(missing.body(), StandardCharsets.UTF_8))
                .contains("useBy or useByDays is required for prep labels");
        body.put("useBy", "2026-11-01");
        assertThat(render(body, adminToken).statusCode()).isEqualTo(400);
        body.put("useBy", "2026-12-01");
        body.put("format", "pdf");
        assertThat(render(body, adminToken).statusCode()).isEqualTo(200);
        assertThat(render(body, weakToken()).statusCode()).isEqualTo(403);
    }
}
