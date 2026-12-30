package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** ADR-S115, step 4: every change of a selling price is written down once, whatever changed it, and nothing else is. */
class PriceHistoryIT extends ApiTestSupport {

    String bottle;
    String carton;
    String crate;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    @BeforeAll
    void units() {
        bottle = unit("Bottle");
        carton = unit("Carton");
        crate = unit("Crate");
    }

    String unit(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, 'unit', 1, 1, 1, now())")
                .params(id, demoOrg, "PHU-" + sfx(), name).update();
        return id;
    }

    static Map<String, Object> pack(String uom, int size, Object price) {
        Map<String, Object> out = new LinkedHashMap<>(Map.of("uomId", uom, "factor", size));
        out.put("salePrice", price);
        return out;
    }

    String product(int price, List<Map<String, Object>> packs) {
        return ok(201, "POST", "/products", Map.of("code", "PHP-" + sfx(), "name", "History " + sfx(), "productType",
                "service", "salesPrice", price, "costPrice", 0, "uomId", bottle, "units", packs)).get("id").asString();
    }

    /** The changes of one product, oldest first. */
    List<JsonNode> changes(String product) {
        List<JsonNode> out = new ArrayList<>();
        ok(200, "GET", "/sales/pricing/history?productId=" + product, null).forEach(out::addFirst);
        return out;
    }

    static double price(JsonNode change, String side) {
        return change.get(side).get("price").asDouble();
    }

    @Test
    @DisplayName("product and pack: who, when, unit, currency, before and after; saving the same prices adds nothing")
    void productAndPacks() {
        List<Map<String, Object>> packs = List.of(pack(carton, 12, 100), pack(crate, 24, null));
        String p = product(10, packs);
        List<JsonNode> first = changes(p);
        assertThat(first).as("a pack without a price is no price").extracting(c -> c.get("system").asString())
                .containsExactlyInAnyOrder("product", "pack");
        for (JsonNode c : first) {
            assertThat(c.get("action").asString()).isEqualTo("insert");
            assertThat(c.get("oldValue").isNull()).isTrue();
            assertThat(c.get("userName").asString()).isNotBlank();
            assertThat(c.get("currency").asString()).isEqualTo(jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\""
                    + " WHERE id = ?").param(demoOrg).query(String.class).single());
        }

        ok(200, "PATCH", "/products/" + p, Map.of("salesPrice", 10, "name", "Another name " + sfx(), "units", packs));
        assertThat(changes(p)).as("the same prices").hasSize(2);

        ok(200, "PATCH", "/products/" + p, Map.of("salesPrice", 11, "units", List.of(pack(carton, 12, 95),
                pack(crate, 24, null))));
        List<JsonNode> after = changes(p).subList(2, 4);
        JsonNode single = after.get(0).get("system").asString().equals("product") ? after.get(0) : after.get(1);
        JsonNode box = single == after.get(0) ? after.get(1) : after.get(0);
        assertThat(price(single, "oldValue")).isEqualTo(10);
        assertThat(price(single, "newValue")).isEqualTo(11);
        assertThat(single.get("uomId").asString()).isEqualTo(bottle);
        assertThat(price(box, "oldValue")).isEqualTo(100);
        assertThat(price(box, "newValue")).isEqualTo(95);
        assertThat(box.get("uomId").asString()).isEqualTo(carton);

        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of()));
        JsonNode gone = changes(p).getLast();
        assertThat(gone.get("action").asString()).isEqualTo("delete");
        assertThat(price(gone, "oldValue")).isEqualTo(95);
        assertThat(gone.get("newValue").isNull()).isTrue();
    }

    @Test
    @DisplayName("a unit keeps its row when the product is saved, and takes its variant prices with it when it goes")
    void unitsStayInPlace() {
        String p = product(10, List.of(pack(carton, 12, 100)));
        String sql = "SELECT id FROM \"ProductUom\" WHERE \"productId\" = ? AND \"uomId\" = ?";
        String row = jdbc.sql(sql).params(p, carton).query(String.class).single();
        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of(pack(crate, 24, 180), pack(carton, 10, 90))));
        assertThat(jdbc.sql(sql).params(p, carton).query(String.class).single()).isEqualTo(row);
        assertThat(jdbc.sql("SELECT factor FROM \"ProductUom\" WHERE id = ?").param(row)
                .query(java.math.BigDecimal.class).single()).isEqualByComparingTo("10");

        String v = variant(p);
        jdbc.sql("INSERT INTO \"ProductVariantUomPrice\" (\"organizationId\", \"variantId\", \"uomId\", \"salePrice\")"
                + " VALUES (?, ?, ?, 88)").params(demoOrg, v, carton).update();
        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of(pack(crate, 24, 180))));
        assertThat(jdbc.sql("SELECT count(*) FROM \"ProductVariantUomPrice\" WHERE \"variantId\" = ?").param(v)
                .query(Long.class).single()).isZero();
    }

    String variant(String product) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"updatedAt\")"
                + " VALUES (?, ?, ?, 'Large', now())").params(id, demoOrg, product).update();
        return id;
    }

    @Test
    @DisplayName("variants and their packs; a change in the database itself has no person")
    void variants() {
        String p = product(10, List.of());
        String v = variant(p);
        assertThat(changes(p)).as("a variant at the product's price").hasSize(1);
        ok(200, "PATCH", "/products/" + p + "/variants/" + v, Map.of("salesPrice", 14));
        JsonNode own = changes(p).getLast();
        assertThat(own.get("system").asString()).isEqualTo("variant");
        assertThat(own.get("variantName").asString()).isEqualTo("Large");
        assertThat(price(own, "newValue")).isEqualTo(14);
        assertThat(own.get("userName").asString()).isNotBlank();

        jdbc.sql("INSERT INTO \"ProductVariantUomPrice\" (\"organizationId\", \"variantId\", \"uomId\", \"salePrice\")"
                + " VALUES (?, ?, ?, 150)").params(demoOrg, v, carton).update();
        JsonNode packed = changes(p).getLast();
        assertThat(packed.get("system").asString()).isEqualTo("variant_pack");
        assertThat(packed.get("uomId").asString()).isEqualTo(carton);
        assertThat(price(packed, "newValue")).isEqualTo(150);
        assertThat(packed.get("userName").isNull()).isTrue();
    }

    @Test
    @DisplayName("a rule of a pricelist: its price and its terms, not its note")
    void rules() {
        String p = product(10, List.of());
        String list = customerPricelist(p, 9);
        String item = ok(200, "GET", "/sales/pricelists/" + list, null).get("items").get(0).get("id").asString();
        ok(200, "PUT", "/sales/pricelists/" + list + "/items/" + item, Map.of("notes", "Agreed by phone"));
        assertThat(changes(p)).hasSize(2);
        ok(200, "PUT", "/sales/pricelists/" + list + "/items/" + item, Map.of("value", 8));
        ok(200, "PUT", "/sales/pricelists/" + list + "/items/" + item, Map.of("validTo", "2099-12-31"));
        List<JsonNode> all = changes(p);
        assertThat(all).hasSize(4);
        assertThat(all.get(2).get("listId").asString()).isEqualTo(list);
        assertThat(all.get(2).get("listName").asString()).startsWith("Contract");
        assertThat(all.get(2).get("uomId").asString()).as("the price is per piece").isEqualTo(bottle);
        assertThat(all.get(2).get("oldValue").get("value").asDouble()).isEqualTo(9);
        assertThat(all.get(2).get("newValue").get("value").asDouble()).isEqualTo(8);
        assertThat(all.get(3).get("newValue").get("validTo").asString()).isEqualTo("2099-12-31");
        assertThat(ok(200, "GET", "/sales/pricing/history?listId=" + list, null)).hasSize(3);
    }

    @Test
    @DisplayName("nobody reads the prices of another company")
    void otherCompany() {
        String p = product(10, List.of());
        assertThat(call("GET", "/sales/pricing/history?productId=" + p, null, otherToken).body()).isEmpty();
    }
}
