package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S115: full packs have the pack price. The rule itself is in the examples a till shares with the server
 * ({@code SyncOfflineTillIT}); here is what a till does not do: lines in a pack unit, discounts of a customer,
 * promotions, documents of the back office, and the switch.
 */
class PackPricingIT extends ApiTestSupport {

    String bottle;
    String carton;
    String crate;
    String cola;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    @BeforeAll
    void fixtures() {
        bottle = unit("Bottle");
        carton = unit("Carton");
        crate = unit("Crate");
        cola = product("0.75", null, pack(carton, 12, "8.40"), pack(crate, 24, "15.60"));
    }

    @BeforeEach
    void switchOn() {
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", true));
    }

    @AfterEach
    void defaults() {
        jdbc.sql("DELETE FROM \"PricingPolicy\" WHERE \"organizationId\" = ?").param(demoOrg).update();
    }

    String unit(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, 'unit', 1, 1, 1, now())")
                .params(id, demoOrg, "PKU-" + sfx(), name).update();
        return id;
    }

    static Map<String, Object> pack(String uom, int size, String price) {
        return Map.of("uomId", uom, "factor", size, "isPurchase", true, "isSales", true, "salePrice",
                new BigDecimal(price));
    }

    @SafeVarargs
    final String product(String price, String salesUom, Map<String, Object>... packs) {
        String id = ok(201, "POST", "/products", Map.of("code", "PKP-" + sfx(), "name", "Packed " + sfx(), "productType",
                "service", "salesPrice", 1, "costPrice", 0, "uomId", bottle)).get("id").asString();
        ok(200, "PATCH", "/products/" + id, Map.of("units", List.of(packs)));
        jdbc.sql("UPDATE \"Product\" SET \"salesPrice\" = ?, \"salesUomId\" = ? WHERE id = ?")
                .params(new BigDecimal(price), salesUom, id).update();
        return id;
    }

    String customer(int discount) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\","
                + " \"discountPercentOverride\", \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, now())")
                .params(id, demoOrg, "PKC-" + sfx(), "Pack customer " + sfx(), discount).update();
        return id;
    }

    JsonNode priced(String partner, String product, String quantity, String uom) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("productId", product, "quantity", new BigDecimal(quantity)));
        if (uom != null) {
            line.put("uomId", uom);
        }
        Map<String, Object> body = new LinkedHashMap<>(Map.of("lines", List.of(line)));
        if (partner != null) {
            body.put("partnerId", partner);
        }
        return ok(200, "POST", "/sales/pricing/resolve", body).get("lines").get(0);
    }

    /** What the whole line costs, to the cent. */
    static BigDecimal total(JsonNode line) {
        return line.get("breakdown").get("lineNet").decimalValue();
    }

    @Test
    @DisplayName("the same goods cost the same, however they were entered")
    void byThePieces() {
        for (String partner : new String[] {null, customer(0)}) {
            assertThat(total(priced(partner, cola, "24", bottle))).isEqualByComparingTo("15.60");
            assertThat(total(priced(partner, cola, "2", carton))).as("two cartons are a crate").isEqualByComparingTo("15.60");
            assertThat(total(priced(partner, cola, "1", crate))).isEqualByComparingTo("15.60");
            assertThat(total(priced(partner, cola, "1", carton))).isEqualByComparingTo("8.40");
            assertThat(total(priced(partner, cola, "6", bottle))).isEqualByComparingTo("4.50");
            assertThat(total(priced(partner, cola, "0.5", carton))).as("half a carton is six bottles")
                    .isEqualByComparingTo("4.50");
            assertThat(total(priced(partner, cola, "1.5", carton))).isEqualByComparingTo("12.90");
        }
        assertThat(priced(null, cola, "13", bottle).get("source").asString()).isEqualTo("pack_price");
        assertThat(priced(null, cola, "11", bottle).get("source").asString()).isEqualTo("list");
    }

    @Test
    @DisplayName("a pack dearer than single pieces keeps the price somebody gave it, and never counts for loose ones")
    void dearerPack() {
        String box = unit("Gift box");
        String gift = product("2", null, pack(box, 6, "13"));
        assertThat(total(priced(null, gift, "1", box))).isEqualByComparingTo("13");
        assertThat(total(priced(null, gift, "6", bottle))).isEqualByComparingTo("12");
    }

    @Test
    @DisplayName("a product sold by the carton: its price is the carton's, and larger packs count")
    void soldByTheCarton() {
        String p = product("9", carton, pack(carton, 12, "9"), pack(crate, 24, "15.60"));
        assertThat(total(priced(null, p, "1", null))).isEqualByComparingTo("9");
        assertThat(total(priced(null, p, "2", null))).isEqualByComparingTo("15.60");
        assertThat(total(priced(null, p, "3", null))).isEqualByComparingTo("24.60");
    }

    @Test
    @DisplayName("standing discounts, percentages and promotions are taken from the normal price of the quantity")
    void discounts() {
        assertThat(total(priced(customer(10), cola, "13", bottle))).isBetween(new BigDecimal("8.23"),
                new BigDecimal("8.24"));
        assertThat(total(priced(customer(10), cola, "12", bottle))).isEqualByComparingTo("7.56");
        String p = product("0.75", null, pack(carton, 12, "8.40"));
        String id = ok(201, "POST", "/sales/promotions", Map.of("name", "Half " + sfx(), "kind", "percent", "value", 50,
                "productId", p, "startDate", LocalDate.now().minusDays(2).toString(), "endDate",
                LocalDate.now().plusDays(2).toString())).get("id").asString();
        JsonNode half = priced(null, p, "12", bottle);
        as("DELETE", "/sales/promotions/" + id, null);
        assertThat(half.get("source").asString()).isEqualTo("promotion");
        assertThat(total(half)).isEqualByComparingTo("4.20");
    }

    @Test
    @DisplayName("invoices and orders of the back office have the pack price, not their own catalogue price")
    void documents() {
        String c = customer(0);
        JsonNode inv = ok(200, "POST", "/invoices", Map.of("partnerId", c, "issueDate", LocalDate.now().toString(),
                "lines", List.of(Map.of("productId", cola, "quantity", 13))));
        assertThat(new BigDecimal(inv.get("lines").get(0).get("unitPrice").asString()))
                .isEqualByComparingTo("0.703846");
        JsonNode o = ok(200, "POST", "/orders", Map.of("partnerId", c, "paymentMethod", "cash", "lines",
                List.of(Map.of("productId", cola, "quantity", 12))));
        jdbc.sql("UPDATE \"Order\" SET status = 'cancelled', \"cancelledAt\" = now() WHERE id = ?")
                .param(o.get("id").asString()).update();
        assertThat(new BigDecimal(o.get("items").get(0).get("unitPrice").asString())).isEqualByComparingTo("0.7");
    }

    @Test
    @DisplayName("sales orders and quotations keep a line with full packs, and say where its price is from")
    void salesDocuments() {
        for (String path : List.of("/sales/orders", "/sales/quotations")) {
            JsonNode line = ok(201, "POST", path, Map.of("partnerId", customer(0), "lines", List.of(Map.of("productId",
                    cola, "quantity", 13)))).get("lines").get(0);
            assertThat(new BigDecimal(line.get("unitPrice").asString())).as(path).isEqualByComparingTo("0.703846");
            assertThat(line.get("priceSource").asString()).as(path).isEqualTo("pack_price");
        }
    }

    @Test
    @DisplayName("on a list, the price of the unit being sold goes before one per stock unit, whichever was entered first")
    void unitBeforeStockUnit() {
        String c = customer(0);
        String list = ok(201, "POST", "/sales/pricelists", Map.of("code", "PKL-" + sfx(), "name", "Trade " + sfx()))
                .get("id").asString();
        ok(201, "POST", "/sales/pricelists/" + list + "/items", Map.of("scope", "product", "productId", cola, "compute",
                "fixed", "value", new BigDecimal("0.65")));
        ok(201, "POST", "/sales/pricelists/" + list + "/items", Map.of("scope", "product", "productId", cola, "compute",
                "fixed", "value", new BigDecimal("7.50"), "uomId", carton));
        ok(200, "POST", "/sales/pricelists/" + list + "/assign", Map.of("partnerIds", List.of(c)));
        assertThat(total(priced(c, cola, "13", bottle))).isEqualByComparingTo("8.15");
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", false));
        assertThat(total(priced(c, cola, "1", carton))).as("also without the rule for packs").isEqualByComparingTo("7.50");
        assertThat(total(priced(c, cola, "13", bottle))).isEqualByComparingTo("8.45");
    }

    @Test
    @DisplayName("the switch: off by default, saved apart from the order of rules, for this company only")
    void theSwitch() {
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", false));
        assertThat(total(priced(null, cola, "13", bottle))).isEqualByComparingTo("9.75");
        assertThat(total(priced(null, cola, "2", carton))).as("as before: twice the carton").isEqualByComparingTo("16.80");
        defaults();
        JsonNode policy = ok(200, "GET", "/sales/pricing/policy", null);
        assertThat(policy.get("packPricing").asBoolean()).isFalse();
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", true));
        ok(200, "PUT", "/sales/pricing/policy", Map.of("precedence", List.of("agreement", "org_default")));
        policy = ok(200, "GET", "/sales/pricing/policy", null);
        assertThat(policy.get("packPricing").asBoolean()).as("saving the order leaves it").isTrue();
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", true));
        assertThat(ok(200, "GET", "/sales/pricing/policy", null).get("precedence")).hasSize(2);
        assertThat(as("PUT", "/sales/pricing/policy", Map.of("packPricing", "yes")).status()).isEqualTo(400);
        assertThat(jdbc.sql("SELECT count(*) FROM \"PricingPolicy\" WHERE \"packPricing\" AND \"organizationId\" <> ?")
                .param(demoOrg).query(Long.class).single()).isZero();
    }
}
