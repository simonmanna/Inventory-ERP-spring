package com.inventoryerp.biexport;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.biexport.web.BiExportController;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The reporting views as CSV: every view runs, one organization only, only whitelisted datasets. */
class BiExportIT extends ApiTestSupport {

    HttpResponse<String> csv(String token, String dataset) throws Exception {
        return get(token, dataset + "/export.csv");
    }

    HttpResponse<String> get(String token, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/bi/datasets/" + path))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("every dataset lists its columns without the organization and exports a header")
    void everyDataset() throws Exception {
        JsonNode datasets = ok(200, "GET", "/bi/datasets", null);
        assertThat(datasets.size()).isEqualTo(10);
        for (JsonNode d : datasets) {
            assertThat(d.get("columns").size()).isPositive();
            for (JsonNode c : d.get("columns")) {
                assertThat(c.asString()).isNotEqualTo("organizationId");
            }
            HttpResponse<String> file = csv(adminToken, d.get("key").asString());
            assertThat(file.statusCode()).isEqualTo(200);
            assertThat(file.body()).contains(d.get("columns").get(0).asString());
        }
    }

    @Test
    @DisplayName("a view shows the caller's organization only")
    void tenancy() throws Exception {
        String product = UUID.randomUUID().toString();
        String location = jdbc.sql("SELECT id FROM \"InventoryLocation\" WHERE \"organizationId\" = ? LIMIT 1")
                .param(demoOrg).query(String.class).single();
        String code = "BI-" + product.substring(0, 8);
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"costingMethod\","
                + " \"updatedAt\") VALUES (?, ?, ?, 'BI gravel', 'stockable', 'AVCO'::\"CostingMethod\", now())")
                .params(product, demoOrg, code).update();
        jdbc.sql("INSERT INTO \"StockItem\" (id, \"organizationId\", \"productId\", \"locationId\", quantity,"
                + " \"updatedAt\") VALUES (?, ?, ?, ?, 12, now())")
                .params(UUID.randomUUID().toString(), demoOrg, product, location).update();
        assertThat(csv(adminToken, "stock-on-hand").body()).contains(code);
        assertThat(csv(otherToken, "stock-on-hand").body()).doesNotContain(code);
    }

    String invoice(String customer, LocalDate issued) {
        String id = ok(200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", issued.toString(), "lines",
                List.of(Map.of("description", "Haulage", "quantity", 1, "unitPrice", 40)))).get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        return jdbc.sql("SELECT \"documentNumber\" FROM \"Document\" WHERE id = ?").param(id).query(String.class).single();
    }

    @Test
    @DisplayName("ADR-S105: a range is whole company days — the last day is in the file, the day before the first is not")
    void rangeIsWholeDays() throws Exception {
        String customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\") VALUES (?, ?,"
                + " ?, 'Export customer', true, now())").params(customer, demoOrg, "BIC-" + customer.substring(0, 8))
                .update();
        LocalDate today = demoToday();
        String now = invoice(customer, today);
        String before = invoice(customer, today.minusDays(1));
        // sales_lines keeps the date as a timestamp, sales_register as a plain date.
        for (String dataset : List.of("sales-lines", "sales-register")) {
            assertThat(get(adminToken, dataset + "/export.csv?from=" + today + "&to=" + today).body()).as(dataset)
                    .contains(now).doesNotContain(before);
            assertThat(get(adminToken, dataset + "/export.csv?from=" + today.minusDays(1) + "&to=" + today.minusDays(1))
                    .body()).as(dataset).contains(before).doesNotContain(now);
        }
    }

    @Test
    @DisplayName("an unknown dataset is not found, a bad date is refused")
    void validation() throws Exception {
        assertThat(csv(adminToken, "pg_user").statusCode()).isEqualTo(404);
        assertThat(get(adminToken, "sales-lines/export.csv?from=soon").statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("every route needs its permission")
    void authorization() {
        assertThat(assertAuthorizationMatrix(BiExportController.class)).isEqualTo(2);
    }
}
