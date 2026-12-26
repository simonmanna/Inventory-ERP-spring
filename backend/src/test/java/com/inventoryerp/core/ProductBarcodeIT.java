package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The code on the bottle is typed or scanned on the product page (docs/spec/core.md "Deviations", barcode). */
class ProductBarcodeIT extends ApiTestSupport {

    static String code() {
        return "20" + UUID.randomUUID().toString().replaceAll("\\D", "").concat("00000000000").substring(0, 11);
    }

    Map<String, Object> bottle(String barcode) {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> body = new LinkedHashMap<>(Map.of("code", "BAR-" + sfx, "name", "Bottle " + sfx,
                "productType", "stockable", "salesPrice", 5000));
        body.put("barcode", barcode);
        return body;
    }

    JsonNode created(String barcode) {
        return ok(201, "POST", "/products", bottle(barcode));
    }

    JsonNode scanned(String barcode) {
        return as("GET", "/products/resolve-barcode?code=" + barcode, null).body();
    }

    String refused(int status, String method, String path, Map<String, ?> body) {
        Res r = as(method, path, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        return r.body().get("message").asString();
    }

    @Test
    @DisplayName("a new product takes the scanned code; it can be changed, taken off, and stays when it is not sent")
    void ownBarcode() {
        String first = code();
        JsonNode p = created("  " + first + " ");
        String path = "/products/" + p.get("id").asString();
        assertThat(p.get("barcode").asString()).as("no blanks around it").isEqualTo(first);
        assertThat(scanned(first).get("productId").asString()).isEqualTo(p.get("id").asString());

        assertThat(ok(200, "PATCH", path, Map.of("salesPrice", 6000)).get("barcode").asString()).isEqualTo(first);
        assertThat(ok(200, "PATCH", path, Map.of("barcode", first)).get("barcode").asString()).isEqualTo(first);
        String second = code();
        assertThat(ok(200, "PATCH", path, Map.of("barcode", second)).get("barcode").asString()).isEqualTo(second);
        assertThat(scanned(first) == null || scanned(first).isNull() || scanned(first).isMissingNode()).isTrue();

        assertThat(ok(200, "PATCH", path, Map.of("barcode", " ")).get("barcode").isNull()).isTrue();
        assertThat(created(null).get("barcode").isNull()).as("two products without a code").isTrue();
        assertThat(created("").get("barcode").isNull()).isTrue();
        assertThat(as("POST", "/products", bottle("9".repeat(65))).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("a code names one thing: another product, also a switched-off one, or a pack is named in the refusal")
    void takenBarcode() {
        String taken = code();
        JsonNode owner = created(taken);
        String name = owner.get("code").asString() + " " + owner.get("name").asString();
        assertThat(refused(409, "POST", "/products", bottle(taken)))
                .isEqualTo("Barcode " + taken + " is already used by product " + name);
        String other = created(null).get("id").asString();
        assertThat(refused(409, "PATCH", "/products/" + other, Map.of("barcode", taken))).contains(name);
        ok(200, "PATCH", "/products/" + owner.get("id").asString(), Map.of("isActive", false));
        assertThat(refused(409, "PATCH", "/products/" + other, Map.of("barcode", taken)))
                .isEqualTo("Barcode " + taken + " is already used by product " + name + ", which is inactive");

        String crate = code();
        ok(200, "PATCH", "/products/" + other, Map.of("packagings", List.of(Map.of("name", "Crate", "quantity", 25,
                "barcode", crate))));
        assertThat(refused(409, "POST", "/products", bottle(crate))).contains("(Crate)");
        assertThat(refused(409, "PATCH", "/products/" + other, Map.of("barcode", crate)))
                .as("nor may the bottle carry the code of its own crate").contains("(Crate)");
    }

    @Test
    @DisplayName("an import file may hand a code over: a new product takes the one of a pack whose product it retires")
    void codeHandedOverInAFile() {
        String code = code();
        JsonNode old = created(null);
        ok(200, "PATCH", "/products/" + old.get("id").asString(), Map.of("packagings", List.of(Map.of("name", "Large",
                "quantity", 6, "barcode", code))));
        String fresh = "BAR-" + UUID.randomUUID().toString().substring(0, 8);
        List<Map<String, Object>> rows = List.of(
                Map.of("rowNo", 2, "code", fresh, "name", "Large bottle " + fresh, "productType", "stockable", "uom", "unit",
                        "barcode", code, "salesPrice", "9000", "isActive", "true"),
                Map.of("rowNo", 3, "code", old.get("code").asString(), "isActive", "false"));
        JsonNode preview = ok(200, "POST", "/products/import/preview", Map.of("rows", rows, "fileName", "items"));
        assertThat(preview.toString()).doesNotContain("belongs to product");
        ok(200, "POST", "/products/import/apply", Map.of("rows", rows, "fileName", "items", "approve", true,
                "previewToken", preview.get("previewToken").asString()));
        assertThat(scanned(code).get("product").get("code").asString()).isEqualTo(fresh);
    }
}
