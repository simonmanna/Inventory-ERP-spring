package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.core.web.ProductImportController;
import com.inventoryerp.kernel.security.Permissions;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** IIP E3: product-master import — preview, token, atomic apply, idempotency, permissions, tenancy, Excel reading. */
class ProductImportIT extends ApiTestSupport {

    static final String BASE = "/products/import";
    String category;

    @BeforeAll
    void fixtures() {
        category = jdbc.sql("SELECT name FROM \"ProductCategory\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " ORDER BY \"createdAt\" LIMIT 1").param(demoOrg).query(String.class).optional().orElse(null);
    }

    static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    static Map<String, Object> row(String code, String name) {
        Map<String, Object> m = new HashMap<>();
        m.put("code", code);
        m.put("name", name);
        return m;
    }

    String existing(String code) {
        return ok(201, "POST", "/products", Map.of("code", code, "name", "Old " + code, "salesPrice", 5))
                .get("id").asString();
    }

    JsonNode preview(List<Map<String, Object>> rows) {
        return ok(200, "POST", BASE + "/preview", Map.of("rows", rows));
    }

    Res apply(List<Map<String, Object>> rows, String token, String bearer) {
        Map<String, Object> body = new HashMap<>();
        body.put("rows", rows);
        body.put("previewToken", token);
        body.put("approve", true);
        body.put("fileName", "products.csv");
        return call("POST", BASE + "/apply", body, Map.of("Authorization", "Bearer " + bearer, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    long products(String code) {
        return jdbc.sql("SELECT count(*) FROM \"Product\" WHERE \"organizationId\" = ? AND code = ?")
                .params(demoOrg, code).query(Long.class).single();
    }

    @Test
    @DisplayName("preview → apply: creates and updates in one go; the same file again is 409; stale token is 409")
    void previewAndApply() {
        String oldCode = "PI-" + suffix();
        String oldId = existing(oldCode);
        String newCode = "PI-" + suffix();
        Map<String, Object> create = row(newCode, "Imported widget");
        create.put("uom", "unit");
        create.put("salesPrice", "12.50");
        create.put("costPrice", "7");
        create.put("trackInventory", "yes");
        create.put("barcode", "BC-" + suffix());
        if (category != null) {
            create.put("category", category.toUpperCase());
        }
        Map<String, Object> update = row(oldCode, "Renamed " + oldCode);
        update.put("salesPrice", "6");
        List<Map<String, Object>> rows = List.of(create, update);

        JsonNode pv = preview(rows);
        assertThat(pv.get("valid").asBoolean()).as(pv.toString()).isTrue();
        assertThat(pv.get("createCount").asInt()).isEqualTo(1);
        assertThat(pv.get("updateCount").asInt()).isEqualTo(1);
        assertThat(pv.get("rows").get(1).get("changes").has("name")).isTrue();
        String token = pv.get("previewToken").asString();
        assertThat(products(newCode)).as("preview writes nothing").isZero();

        Res wrong = apply(rows, "nope", adminToken);
        assertThat(wrong.status()).isEqualTo(409);
        assertThat(wrong.body().get("message").asString()).isEqualTo("Preview is stale — preview and import again");
        Map<String, Object> noApprove = new HashMap<>(Map.of("rows", rows, "previewToken", token, "approve", false));
        assertThat(call("POST", BASE + "/apply", noApprove, Map.of("Authorization", "Bearer " + adminToken,
                "Idempotency-Key", UUID.randomUUID().toString())).status()).isEqualTo(400);
        Res noKey = call("POST", BASE + "/apply", Map.of("rows", rows, "previewToken", token, "approve", true),
                Map.of("Authorization", "Bearer " + adminToken, NO_IDEMPOTENCY_KEY, "1"));
        assertThat(noKey.status()).isEqualTo(400);

        Res done = apply(rows, token, adminToken);
        assertThat(done.status()).as(done.raw().body()).isEqualTo(200);
        assertThat(done.body().get("createdCount").asInt()).isEqualTo(1);
        assertThat(done.body().get("updatedCount").asInt()).isEqualTo(1);
        assertThat(done.body().get("runCode").asString()).startsWith("PIM-");
        assertThat(products(newCode)).isEqualTo(1);
        JsonNode renamed = ok(200, "GET", "/products/" + oldId, null);
        assertThat(renamed.get("name").asString()).isEqualTo("Renamed " + oldCode);
        assertThat(new java.math.BigDecimal(renamed.get("salesPrice").asString())).isEqualByComparingTo("6");

        Res again = apply(rows, token, adminToken);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.body().get("message").asString()).startsWith("This file was already imported (run PIM-");

        JsonNode runs = ok(200, "GET", BASE + "/runs", null);
        assertThat(runs.findValuesAsString("runCode")).contains(done.body().get("runCode").asString());
        Res otherRuns = call("GET", BASE + "/runs", null, otherToken);
        assertThat(otherRuns.status()).isEqualTo(200);
        assertThat(otherRuns.body().findValuesAsString("runCode")).doesNotContain(done.body().get("runCode").asString());
    }

    @Test
    @DisplayName("row errors block the import; locked fields cannot change; an input changed after preview is stale")
    void validationAndAtomicity() {
        String oldCode = "PV-" + suffix();
        existing(oldCode);
        Map<String, Object> dup1 = row("PV-DUP-" + suffix(), "A");
        Map<String, Object> dup2 = row((String) dup1.get("code"), "B");
        Map<String, Object> badUnit = row("PV-" + suffix(), "C");
        badUnit.put("uom", "NOPE");
        Map<String, Object> badNumber = row("PV-" + suffix(), "D");
        badNumber.put("salesPrice", "abc");
        Map<String, Object> locked = row(oldCode, null);
        locked.put("costingMethod", "FIFO");
        locked.put("costPrice", "99");
        Map<String, Object> noName = row("PV-" + suffix(), null);
        JsonNode pv = preview(List.of(dup1, dup2, badUnit, badNumber, locked, noName));
        assertThat(pv.get("valid").asBoolean()).isFalse();
        assertThat(pv.get("previewToken").isNull()).isTrue();
        assertThat(pv.get("rows").get(1).get("errors").get(0).asString()).contains("is also on row 1");
        assertThat(pv.get("rows").get(2).get("errors").get(0).asString()).isEqualTo("unit NOPE not found");
        assertThat(pv.get("rows").get(3).get("errors").get(0).asString()).isEqualTo("sales price must be a number");
        assertThat(pv.get("rows").get(4).get("errors").toString()).contains("costing method cannot change by import")
                .contains("cost price cannot change by import");
        assertThat(pv.get("rows").get(5).get("errors").get(0).asString()).isEqualTo("name is required for a new product");

        // Two new codes previewed; the second is then created elsewhere: the apply is stale and writes nothing.
        String first = "PA-" + suffix();
        String second = "PA-" + suffix();
        List<Map<String, Object>> rows = List.of(row(first, "First"), row(second, "Second"));
        String token = preview(rows).get("previewToken").asString();
        existing(second);
        Res stale = apply(rows, token, adminToken);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(products(first)).as("all or nothing").isZero();
    }

    @Test
    @DisplayName("permissions: 403 without product:create; updates need product:update; another org sees its own codes")
    void permissionsAndTenancy() {
        assertThat(call("POST", BASE + "/preview", Map.of("rows", List.of(row("X", "X"))), weakToken()).status())
                .isEqualTo(403);
        String oldCode = "PP-" + suffix();
        existing(oldCode);
        String newCode = "PP-" + suffix();
        List<Map<String, Object>> rows = List.of(row(newCode, "New"), row(oldCode, "Changed"));
        String creator = tokenHolding(Permissions.PRODUCT__CREATE, Permissions.PRODUCT__READ);
        Res pv = call("POST", BASE + "/preview", Map.of("rows", rows), creator);
        assertThat(pv.status()).isEqualTo(200);
        Res denied = apply(rows, pv.body().get("previewToken").asString(), creator);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.body().get("message").asString()).isEqualTo("Missing required permission(s): product:update");
        assertThat(products(newCode)).isZero();

        // The other organization does not see DEMO's product: the same code is a create there.
        Res other = call("POST", BASE + "/preview", Map.of("rows", List.of(row(oldCode, "Theirs"))), otherToken);
        assertThat(other.status()).isEqualTo(200);
        assertThat(other.body().get("rows").get(0).get("action").asString()).isEqualTo("create");
    }

    @Test
    @DisplayName("an .xlsx upload comes back as a table of strings")
    void readsExcel() throws Exception {
        byte[] xlsx;
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("Products");
            var h = sheet.createRow(0);
            h.createCell(0).setCellValue("code");
            h.createCell(1).setCellValue("name");
            h.createCell(2).setCellValue("sales_price");
            var r = sheet.createRow(1);
            r.createCell(0).setCellValue("XL-1");
            r.createCell(1).setCellValue("Excel item");
            r.createCell(2).setCellValue(12.5);
            wb.write(out);
            xlsx = out.toByteArray();
        }
        String boundary = "----iip" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"p.xlsx\"\r\n"
                + "Content-Type: application/vnd.openxmlformats-officedocument.spreadsheetml.sheet\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write(xlsx);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1"
                        + BASE + "/read-xlsx")).header("Authorization", "Bearer " + adminToken)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        JsonNode table = mapper.readTree(res.body()).get("table");
        List<String> header = new ArrayList<>();
        table.get(0).forEach(c -> header.add(c.asString()));
        assertThat(header).containsExactly("code", "name", "sales_price");
        assertThat(table.get(1).get(0).asString()).isEqualTo("XL-1");
        assertThat(table.get(1).get(2).asString()).isEqualTo("12.5");
    }

    @Test
    @DisplayName("authorization matrix: 4 routes")
    void authorizationMatrix() {
        assertThat(assertAuthorizationMatrix(ProductImportController.class)).isEqualTo(4);
    }
}
