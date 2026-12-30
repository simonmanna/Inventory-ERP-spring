package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.core.application.ProductListPrices;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import tools.jackson.databind.JsonNode;

/** ADR-S115, step 5: the price table of a product, saved with the product: all of it or nothing. */
class ProductPricesIT extends ApiTestSupport {

    @Autowired
    private ProductListPrices port;

    String bottle;
    String carton;
    String wholesale;
    String distributor;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    @BeforeAll
    void fixtures() {
        bottle = unit("Bottle");
        carton = unit("Carton");
        wholesale = list("Wholesale");
        distributor = list("Distributor");
        ok(201, "POST", "/sales/pricelists/" + distributor + "/items", Map.of("scope", "all", "compute", "discount",
                "value", 10));
    }

    String unit(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, ?, 1, 1, 1, now())")
                .params(id, demoOrg, "PPU-" + sfx(), name, "own-" + id).update();
        return id;
    }

    String list(String name) {
        return ok(201, "POST", "/sales/pricelists", Map.of("code", "PPL-" + sfx(), "name", name + " " + sfx()))
                .get("id").asString();
    }

    Map<String, Object> cola(String code) {
        return new LinkedHashMap<>(Map.of("code", code, "name", "Cola " + code, "productType", "service", "salesPrice",
                0.75, "costPrice", 0.45, "uomId", bottle, "units", List.of(carton("8.40"))));
    }

    Map<String, Object> carton(String price) {
        return Map.of("uomId", carton, "factor", 12, "isPurchase", true, "isSales", true, "salePrice",
                new BigDecimal(price));
    }

    String product() {
        return ok(201, "POST", "/products", cola("PPP-" + sfx())).get("id").asString();
    }

    static Map<String, Object> price(String list, String uom, Object price, Object was) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pricelistId", list);
        out.put("uomId", uom);
        out.put("price", price);
        out.put("was", was);
        return out;
    }

    JsonNode cell(String product, String variant, String list, String uom) {
        JsonNode table = ok(200, "GET", "/sales/pricing/product-prices?productId=" + product
                + (variant == null ? "" : "&variantId=" + variant), null);
        for (JsonNode l : table.get("levels")) {
            if (l.get("id").asString().equals(list)) {
                for (JsonNode c : l.get("cells")) {
                    if (c.get("uomId").asString().equals(uom)) {
                        return c;
                    }
                }
            }
        }
        throw new AssertionError("no cell for " + list + " / " + uom + " in " + table);
    }

    long count(String sql, Object... params) {
        return jdbc.sql(sql).params(List.of(params)).query(Long.class).single();
    }

    long events(String product) {
        return count("SELECT count(*) FROM \"EventOutbox\" WHERE payload::text LIKE ?", "%" + product + "%");
    }

    long audits(String product) {
        return count("SELECT count(*) FROM \"AuditLog\" WHERE \"entityId\" = ? OR \"newValues\"::text LIKE ?", product,
                "%" + product + "%");
    }

    /** Everything that is known of a product and its prices, as text. */
    List<String> all(String product) {
        List<String> out = new ArrayList<>();
        for (String sql : List.of("SELECT p::text FROM \"Product\" p WHERE id = ?",
                "SELECT u::text FROM \"ProductUom\" u WHERE \"productId\" = ? ORDER BY id",
                "SELECT i::text FROM \"PricelistItem\" i WHERE \"productId\" = ? ORDER BY id",
                "SELECT h::text FROM \"SalesPriceHistory\" h WHERE \"productId\" = ? ORDER BY id")) {
            out.addAll(jdbc.sql(sql).param(product).query(String.class).list());
        }
        out.add(audits(product) + " audit rows, " + events(product) + " events");
        return out;
    }

    /** The events and the audit of a product are written after the answer; those of a refused one never. */
    void arrived(String product) throws InterruptedException {
        arrived(product, 1, 1);
    }

    void arrived(String product, int events, int audits) throws InterruptedException {
        Instant end = Instant.now().plus(Duration.ofSeconds(20));
        while ((events(product) < events || audits(product) < audits) && Instant.now().isBefore(end)) {
            Thread.sleep(50);
        }
        assertThat(events(product)).as("the product's events").isGreaterThanOrEqualTo(events);
        assertThat(audits(product)).as("the product's audit").isGreaterThanOrEqualTo(audits);
    }

    // ------------------------------------------------------------------ all or nothing

    @Test
    @DisplayName("MUST PASS: one price of three is refused, and the product, its packs, prices, history, audit and events are as before")
    void nothingOfAChange() throws InterruptedException {
        String p = product();
        ok(200, "PATCH", "/products/" + p, Map.of("listPrices", List.of(price(wholesale, bottle, 0.65, null))));
        arrived(p, 2, 3); // created and changed; the audit of the list too
        List<String> before = all(p);

        Map<String, Object> change = new LinkedHashMap<>(Map.of("name", "Renamed", "salesPrice", 0.8, "units",
                List.of(carton("9.00"))));
        change.put("listPrices", List.of(price(wholesale, bottle, 0.6, 0.65), price(wholesale, carton, 7.5, null),
                price(distributor, bottle, 0.7, 0.99)));
        Res r = as("PATCH", "/products/" + p, change);
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.raw().body()).contains("Distributor").contains("changed by somebody else");

        String marker = product();
        arrived(marker);
        assertThat(all(p)).isEqualTo(before);
    }

    @Test
    @DisplayName("MUST PASS: a new product with a refused price does not exist")
    void nothingOfANewProduct() throws InterruptedException {
        String code = "PPN-" + sfx();
        Map<String, Object> body = cola(code);
        body.put("listPrices", List.of(price(wholesale, bottle, 0.65, null), price(wholesale, carton, 7.5, null),
                price(UUID.randomUUID().toString(), bottle, 0.6, null)));
        long rules = count("SELECT count(*) FROM \"PricelistItem\" WHERE \"pricelistId\" = ?", wholesale);
        assertThat(as("POST", "/products", body).status()).isEqualTo(404);
        arrived(product());
        assertThat(count("SELECT count(*) FROM \"Product\" WHERE code = ?", code)).isZero();
        assertThat(count("SELECT count(*) FROM \"PricelistItem\" WHERE \"pricelistId\" = ?", wholesale)).isEqualTo(rules);
        assertThat(count("SELECT count(*) FROM \"EventOutbox\" WHERE payload::text LIKE ?", "%" + code + "%")).isZero();
        assertThat(count("SELECT count(*) FROM \"AuditLog\" WHERE \"newValues\"::text LIKE ?", "%" + code + "%")).isZero();
    }

    @Test
    @DisplayName("without a transaction of the product the prices are not saved at all")
    void joinsTheTransaction() {
        assertThatThrownBy(() -> port.save("any", List.of())).isInstanceOf(IllegalTransactionStateException.class);
    }

    // ------------------------------------------------------------------ the table

    @Test
    @DisplayName("own, worked-out and inherited prices, a new product included; an emptied one shows what then holds")
    void table() {
        Map<String, Object> body = cola("PPT-" + sfx());
        body.put("listPrices", List.of(price(wholesale, bottle, 0.65, null), price(distributor, carton, 7, null)));
        String p = ok(201, "POST", "/products", body).get("id").asString();

        JsonNode own = cell(p, null, wholesale, bottle);
        assertThat(own.get("own").asDouble()).isEqualTo(0.65);
        assertThat(own.get("price").asDouble()).isEqualTo(0.65);
        assertThat(own.get("inherited").asDouble()).as("without it the list says nothing: the normal price").isEqualTo(0.75);
        JsonNode worked = cell(p, null, wholesale, carton);
        assertThat(worked.get("own").isNull()).isTrue();
        assertThat(worked.get("price").asDouble()).isEqualTo(7.8);
        assertThat(worked.get("source").get("plain").asBoolean()).isTrue();
        assertThat(worked.get("inherited").asDouble()).isEqualTo(8.4);
        JsonNode percent = cell(p, null, distributor, bottle);
        assertThat(percent.get("price").asDouble()).isEqualTo(0.675);
        assertThat(percent.get("source").get("compute").asString()).isEqualTo("discount");
        assertThat(cell(p, null, distributor, carton).get("inherited").asDouble()).isEqualTo(7.56);

        ok(200, "PATCH", "/products/" + p, Map.of("listPrices", List.of(price(distributor, carton, null, 7),
                price(wholesale, bottle, 0.6, 0.65))));
        assertThat(cell(p, null, distributor, carton).get("price").asDouble()).isEqualTo(7.56);
        assertThat(cell(p, null, wholesale, carton).get("price").asDouble()).isEqualTo(7.2);
        assertThat(count("SELECT count(*) FROM \"PricelistItem\" WHERE \"pricelistId\" = ? AND scope = 'all'", distributor))
                .as("the general rule is never touched").isEqualTo(1);
    }

    @Test
    @DisplayName("a special rule is listed beside the table and is no own price")
    void specialRules() {
        String p = product();
        ok(201, "POST", "/sales/pricelists/" + wholesale + "/items", Map.of("scope", "product", "productId", p, "compute",
                "fixed", "value", 0.5, "minQuantity", 100));
        assertThat(cell(p, null, wholesale, bottle).get("own").isNull()).isTrue();
        JsonNode levels = ok(200, "GET", "/sales/pricing/product-prices?productId=" + p, null).get("levels");
        for (JsonNode l : levels) {
            assertThat(l.get("special").size()).isEqualTo(l.get("id").asString().equals(wholesale) ? 1 : 0);
        }
        Res r = as("POST", "/sales/pricelists/" + wholesale + "/items", Map.of("scope", "product", "productId", p,
                "compute", "fixed", "value", 5, "uomId", unit("Pallet")));
        assertThat(r.status()).as("a unit that says nothing about this product").isEqualTo(400);
    }

    @Test
    @DisplayName("the lists of a new product, and a check of a price with a chosen list and its packs")
    void newProductAndCheck() {
        JsonNode empty = ok(200, "GET", "/sales/pricing/product-prices", null);
        assertThat(empty.get("levels").toString()).contains(wholesale).doesNotContain("\"cells\"");
        String p = product();
        ok(200, "PATCH", "/products/" + p, Map.of("listPrices", List.of(price(wholesale, bottle, 0.65, null),
                price(wholesale, carton, 7.5, null))));
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", true));
        try {
            JsonNode line = ok(200, "POST", "/sales/pricing/resolve", Map.of("pricelistId", wholesale, "lines",
                    List.of(Map.of("productId", p, "uomId", bottle, "quantity", 13)))).get("lines").get(0);
            assertThat(line.get("breakdown").get("lineNet").asDouble()).isEqualTo(8.15);
            assertThat(line.get("madeOf")).hasSize(2);
            assertThat(line.get("madeOf").get(0).get("uomId").asString()).isEqualTo(carton);
            assertThat(line.get("madeOf").get(0).get("unitPrice").asDouble()).isEqualTo(7.5);
            assertThat(line.get("madeOf").get(1).get("quantity").asInt()).isEqualTo(1);
        } finally {
            jdbc.sql("DELETE FROM \"PricingPolicy\" WHERE \"organizationId\" = ?").param(demoOrg).update();
        }
    }

    // ------------------------------------------------------------------ variants

    @Test
    @DisplayName("a variant has its own normal price, pack price and list price; the other sizes keep theirs")
    void variants() {
        String p = product();
        String large = variant(p, "Large");
        String small = variant(p, "Small");
        Map<String, Object> single = new LinkedHashMap<>(Map.of("variantId", large, "price", 1));
        Map<String, Object> packed = new LinkedHashMap<>(Map.of("variantId", large, "uomId", carton, "price", 11));
        Map<String, Object> onList = price(wholesale, bottle, 0.9, null);
        onList.put("variantId", large);
        ok(200, "PATCH", "/products/" + p, Map.of("variantPrices", List.of(single, packed), "listPrices", List.of(onList)));

        JsonNode table = ok(200, "GET", "/sales/pricing/product-prices?productId=" + p + "&variantId=" + large, null);
        assertThat(table.get("variant").get("salesPrice").asDouble()).isEqualTo(1);
        assertThat(table.get("variant").get("packs").get(0).get("salePrice").asDouble()).isEqualTo(11);
        assertThat(cell(p, large, wholesale, bottle).get("own").asDouble()).isEqualTo(0.9);
        assertThat(cell(p, small, wholesale, bottle).get("own").isNull()).isTrue();
        assertThat(cell(p, null, wholesale, bottle).get("own").isNull()).isTrue();

        assertThat(as("PATCH", "/products/" + p, Map.of("variantPrices", List.of(packed))).status())
                .as("it is 11 already, not nothing").isEqualTo(409);
        packed.put("was", 11);
        packed.put("price", null);
        ok(200, "PATCH", "/products/" + p, Map.of("variantPrices", List.of(packed)));
        assertThat(count("SELECT count(*) FROM \"ProductVariantUomPrice\" WHERE \"variantId\" = ?", large)).isZero();
        Map<String, Object> strange = Map.of("variantId", variant(product(), "Other"), "price", 1);
        assertThat(as("PATCH", "/products/" + p, Map.of("variantPrices", List.of(strange))).status()).isEqualTo(404);
    }

    String variant(String product, String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, now())").params(id, demoOrg, product, name).update();
        return id;
    }

    // ------------------------------------------------------------------ rights and companies

    @Test
    @DisplayName("who may edit products but not prices is refused list prices, and only those; another company sees nothing")
    void rights() {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, "Catalogue " + sfx(),
                        new String[] {"product:read", "product:update", "sales:pricing:read"}).update();
        String email = "pp-" + sfx().toLowerCase() + "@demo.test";
        createUser(demoOrg, email, "Prices@12345", role);
        String token = login("DEMO", email, "Prices@12345");
        String p = product();
        assertThat(call("PATCH", "/products/" + p, Map.of("salesPrice", 0.8), token).status()).isEqualTo(200);
        assertThat(call("GET", "/sales/pricing/product-prices?productId=" + p, null, token).status()).isEqualTo(200);
        Res r = call("PATCH", "/products/" + p, Map.of("salesPrice", 0.9, "listPrices", List.of(price(wholesale, bottle,
                0.6, null))), token);
        assertThat(r.status()).isEqualTo(403);
        assertThat(ok(200, "GET", "/products/" + p, null).get("salesPrice").asDouble()).isEqualTo(0.8);

        assertThat(call("GET", "/sales/pricing/product-prices?productId=" + p, null, otherToken).status()).isEqualTo(404);
        assertThat(call("GET", "/sales/pricing/product-prices", null, otherToken).raw().body()).doesNotContain(wholesale);
    }

    @Test
    @DisplayName("the same cell twice and a negative price are refused")
    void refusals() {
        String p = product();
        assertThat(as("PATCH", "/products/" + p, Map.of("listPrices", List.of(price(wholesale, bottle, 0.6, null),
                price(wholesale, null, 0.5, null)))).status()).as("no unit is the stock unit").isEqualTo(400);
        assertThat(as("PATCH", "/products/" + p, Map.of("listPrices", List.of(price(wholesale, bottle, -1, null))))
                .status()).isEqualTo(400);
        assertThat(cell(p, null, wholesale, bottle).get("own").isNull()).isTrue();
    }
}
