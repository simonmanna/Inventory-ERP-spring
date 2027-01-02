package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/** {@code price.change} (ADR-S119, docs/spec/sync.md): each kind of price, its version check, rights and history. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncPriceChangeIT extends ApiTestSupport {

    String admin;
    String deviceId;
    String token;
    String bottle;
    String carton;
    String wholesale;
    int seq;

    @BeforeAll
    void setUp() {
        admin = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        JsonNode d = ok(201, "POST", "/sync/devices/register", Map.of("name", "Price phone " + sfx(), "platform",
                "android"));
        deviceId = d.get("id").asString();
        token = d.get("deviceToken").asString();
        bottle = unit("Bottle");
        carton = unit("Carton");
        wholesale = ok(201, "POST", "/sales/pricelists", Map.of("code", "PCL-" + sfx(), "name", "Wholesale " + sfx()))
                .get("id").asString();
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    String unit(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, ?, 1, 1, 1, now())")
                .params(id, demoOrg, "PCU-" + sfx(), name, "own-" + id).update();
        return id;
    }

    String product() {
        String code = "PCP-" + sfx();
        return ok(201, "POST", "/products", Map.of("code", code, "name", "Cola " + code, "productType", "service",
                "salesPrice", 0.75, "costPrice", 0.45, "uomId", bottle, "units", List.of(Map.of("uomId", carton, "factor",
                        12, "isPurchase", true, "isSales", true, "salePrice", new BigDecimal("8.40"), "purchasePrice",
                        5)))).get("id").asString();
    }

    String variant(String product) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", sku, name, \"updatedAt\") VALUES"
                + " (?, ?, ?, ?, 'Cherry', now())").params(id, demoOrg, product, "PCV-" + sfx()).update();
        return id;
    }

    static Map<String, Object> change(String product, String list, String variant, String uom, Object price, Object was) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("productId", product);
        p.put("pricelistId", list);
        p.put("variantId", variant);
        p.put("uomId", uom);
        p.put("price", price);
        p.put("was", was);
        return p;
    }

    JsonNode push(String actor, Map<String, Object> payload) {
        return push(actor, "price.change", payload, Instant.now().minusSeconds(86_400));
    }

    JsonNode push(String actor, String type, Map<String, Object> payload, Instant at) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(Map.of("opId", UUID.randomUUID()
                .toString(), "deviceSeq", ++seq, "type", type, "actorUserId", actor, "occurredAt",
                at.toString(), "payload", payload))), Map.of("X-Device-Token", token,
                        "X-Sync-Protocol", "2.0"));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    void applied(String state, Map<String, Object> payload) {
        JsonNode r = push(admin, payload);
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        assertThat(r.get("outcome").get("state").asString()).isEqualTo(state);
    }

    void refused(int status, String code, Map<String, Object> payload) {
        JsonNode r = push(admin, payload);
        assertThat(r.get("httpStatus").asInt()).as(r.toString()).isEqualTo(status);
        assertThat(r.get("code").asString()).isEqualTo(code);
        assertThat(r.get("retryable").asBoolean()).isFalse();
    }

    BigDecimal value(String sql, Object... params) {
        return jdbc.sql(sql).params(Arrays.asList(params)).query(BigDecimal.class).optional().orElse(null);
    }

    JsonNode pulled(String scope, String key, String value) {
        for (JsonNode row : call("GET", "/sync/pull?scopes=" + scope, null, Map.of("X-Device-Token", token)).body()
                .get("data").get(scope)) {
            if (row.get(key).asString().equals(value)) {
                return row;
            }
        }
        throw new AssertionError("no " + scope + " row with " + key + " " + value);
    }

    @Test
    @DisplayName("every kind of price: changed when nobody else did, refused when somebody did, unchanged when it is that already")
    void everyKind() {
        String p = product();
        String v = variant(p);
        String retail = "SELECT \"salesPrice\" FROM \"Product\" WHERE id = ?";
        String pack = "SELECT \"salePrice\" FROM \"ProductUom\" WHERE \"productId\" = ? AND \"uomId\" = ?";
        String ofVariant = "SELECT \"salesPrice\" FROM \"ProductVariant\" WHERE id = ?";
        String ofVariantPack = "SELECT \"salePrice\" FROM \"ProductVariantUomPrice\" WHERE \"variantId\" = ? AND \"uomId\" = ?";
        String onList = "SELECT value FROM \"PricelistItem\" WHERE \"productId\" = ? AND \"pricelistId\" = ? AND"
                + " \"variantId\" IS NOT DISTINCT FROM ?::text AND \"uomId\" IS NOT DISTINCT FROM ?::text";

        applied("changed", change(p, null, null, null, "0.80", 0.75));
        applied("changed", change(p, null, null, bottle, 0.85, "0.8"));
        assertThat(value(retail, p)).isEqualByComparingTo("0.85");
        applied("unchanged", change(p, null, null, null, "0.850", "0.75"));
        refused(409, "PRICE_CONFLICT", change(p, null, null, null, "0.9", "0.75"));
        assertThat(value(retail, p)).isEqualByComparingTo("0.85");

        applied("changed", change(p, null, null, carton, "9", "8.40"));
        refused(409, "PRICE_CONFLICT", change(p, null, null, carton, "9.5", "8.40"));
        assertThat(value(pack, p, carton)).isEqualByComparingTo("9");
        assertThat(value("SELECT \"purchasePrice\" FROM \"ProductUom\" WHERE \"productId\" = ? AND \"uomId\" = ?", p,
                carton)).as("the rest of the unit").isEqualByComparingTo("5");

        applied("changed", change(p, null, v, null, "0.95", null));
        refused(409, "PRICE_CONFLICT", change(p, null, v, null, "1", null));
        assertThat(value(ofVariant, v)).isEqualByComparingTo("0.95");
        applied("changed", change(p, null, v, carton, "10", null));
        refused(409, "PRICE_CONFLICT", change(p, null, v, carton, "11", "9"));
        assertThat(value(ofVariantPack, v, carton)).isEqualByComparingTo("10");

        applied("changed", change(p, wholesale, null, bottle, "0.65", null));
        applied("changed", change(p, wholesale, null, carton, "7.50", null));
        applied("changed", change(p, wholesale, v, null, "0.7", null));
        refused(409, "PRICE_CONFLICT", change(p, wholesale, null, null, "0.6", null));
        assertThat(value(onList, p, wholesale, null, null)).isEqualByComparingTo("0.65");
        assertThat(value(onList, p, wholesale, null, carton)).isEqualByComparingTo("7.50");
        assertThat(value(onList, p, wholesale, v, null)).isEqualByComparingTo("0.7");
        applied("changed", change(p, wholesale, null, null, null, "0.65"));
        assertThat(value(onList, p, wholesale, null, null)).isNull();

        // What the phone has to send back as `was`, as it is pulled.
        JsonNode units = pulled("uomConversions", "productId", p);
        assertThat(units.get("storedSalePrice").decimalValue()).isEqualByComparingTo("9");
        assertThat(units.get("storedVariantPrices").get(v).decimalValue()).isEqualByComparingTo("10");
        assertThat(pulled("productVariants", "id", v).get("ownPrice").decimalValue()).isEqualByComparingTo("0.95");

        // The same history as from the product page, with the person, at the time it arrived.
        List<Map<String, Object>> history = jdbc.sql("SELECT \"userId\", \"changedAt\" > now() - interval '1 hour' AS"
                + " now FROM \"SalesPriceHistory\" WHERE \"productId\" = ?").param(p).query().listOfRows();
        assertThat(history).hasSizeGreaterThanOrEqualTo(8).allSatisfy(h -> {
            assertThat(h.get("userId")).isEqualTo(admin);
            assertThat(h.get("now")).isEqualTo(true);
        });
    }

    @Test
    @DisplayName("a payload that is not as documented, unknown things and missing rights are refused and change nothing")
    void refusals() {
        String p = product();
        Map<String, Object> without = change(p, null, null, null, "1", null);
        without.remove("was");
        refused(400, "BUSINESS_RULE", without);
        Map<String, Object> more = change(p, null, null, null, "1", "0.75");
        more.put("force", true);
        refused(400, "BUSINESS_RULE", more);
        for (Object bad : new Object[] {"-1", "1.1234567", "1e30", "abc", "", true, "1234567890123"}) {
            refused(400, "BUSINESS_RULE", change(p, null, null, null, bad, "0.75"));
        }
        refused(400, "BUSINESS_RULE", change(p, null, null, unit("Box"), "1", null));
        refused(404, "BUSINESS_RULE", change(UUID.randomUUID().toString(), null, null, null, "1", null));
        refused(404, "BUSINESS_RULE", change(p, null, UUID.randomUUID().toString(), null, "1", null));
        refused(404, "BUSINESS_RULE", change(p, UUID.randomUUID().toString(), null, null, "1", null));

        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES (?,"
                + " ?, ?, false, ?, now())").params(role, demoOrg, "Price-" + role, new String[] {"product:update"})
                .update();
        String clerk = createUser(demoOrg, "price-" + UUID.randomUUID() + "@demo.test", "Some@12345", role);
        JsonNode list = push(clerk, change(p, wholesale, null, null, "0.6", null));
        assertThat(list.get("code").asString()).as(list.toString()).isEqualTo("PERMISSION_DENIED");
        JsonNode own = push(clerk, change(p, null, null, null, "0.77", "0.75"));
        assertThat(own.get("status").asString()).as(own.toString()).isEqualTo("applied");
        assertThat(value("SELECT \"salesPrice\" FROM \"Product\" WHERE id = ?", p)).isEqualByComparingTo("0.77");
        assertThat(jdbc.sql("SELECT count(*) FROM \"PricelistItem\" WHERE \"productId\" = ?").param(p).query(Long.class)
                .single()).isZero();
    }

    /** A product.upsert as phones send it, with every field; `was` only when given. */
    JsonNode upsert(String product, String name, Object price, Object... was) {
        Map<String, Object> p = new LinkedHashMap<>(Map.of("id", product, "name", name, "costPrice", 0.45, "isActive",
                true));
        p.put("salesPrice", price);
        if (was.length > 0) {
            p.put("salesPriceWas", was[0]);
        }
        JsonNode r = push(admin, "product.upsert", p, Instant.now());
        assertThat(r.get("status").asString()).as(r.toString()).isEqualTo("applied");
        return r;
    }

    void stands(String product, String name, String price) {
        Map<String, Object> row = jdbc.sql("SELECT name, \"salesPrice\" FROM \"Product\" WHERE id = ?").param(product).query()
                .singleRow();
        assertThat(row.get("name")).isEqualTo(name);
        assertThat((BigDecimal) row.get("salesPrice")).isEqualByComparingTo(price);
    }

    void pull() {
        assertThat(call("GET", "/sync/pull?scopes=taxes", null, Map.of("X-Device-Token", token)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("product.upsert: an old price on a phone does not come back over a newer one, the other fields are saved")
    void oldPriceInAProduct() {
        String p = product();
        pull();
        ok(200, "PATCH", "/products/" + p, Map.of("salesPrice", 0.9));

        // A phone in use today sends no `salesPriceWas`. It read the product before the shop changed the price.
        JsonNode r = upsert(p, "New name", 0.75);
        assertThat(r.get("outcome").get("salesPrice").asString()).isEqualTo("kept");
        stands(p, "New name", "0.9");

        // Once it has read the new price, what it sends counts, and so does a second change by itself.
        pull();
        assertThat(upsert(p, "New name", 0.95).has("outcome")).isFalse();
        stands(p, "New name", "0.95");
        upsert(p, "New name", 1);
        stands(p, "New name", "1");

        // A phone that says what it saw is taken at its word, whatever it has read.
        ok(200, "PATCH", "/products/" + p, Map.of("salesPrice", 1.1));
        pull();
        assertThat(upsert(p, "Third name", 1.2, 1).get("outcome").get("salesPrice").asString()).isEqualTo("kept");
        stands(p, "Third name", "1.1");
        upsert(p, "Third name", 1.2, "1.10");
        stands(p, "Third name", "1.2");
        assertThat(upsert(p, "Fourth name", 1.2, 1).has("outcome")).as("it is that price already").isFalse();

        // No price sent: the price stays. A new product takes its price.
        Map<String, Object> none = new LinkedHashMap<>(Map.of("id", p, "name", "Fifth name"));
        assertThat(push(admin, "product.upsert", none, Instant.now()).get("status").asString()).isEqualTo("applied");
        stands(p, "Fifth name", "1.2");
        String fresh = UUID.randomUUID().toString();
        upsert(fresh, "From the phone", 3, (Object) null);
        stands(fresh, "From the phone", "3");
    }

    @Test
    @DisplayName("product.upsert: a phone that read again after the edit keeps its edit when the price is older than it may be offline")
    void oldEnough() {
        String p = product();
        jdbc.sql("UPDATE \"SalesPriceHistory\" SET \"changedAt\" = now() - interval '40 days' WHERE \"productId\" = ?").param(p)
                .update();
        Instant used = Instant.now().minusSeconds(60);
        pull();
        Map<String, Object> edit = new LinkedHashMap<>(Map.of("id", p, "name", "Edited", "salesPrice", 0.8));
        push(admin, "product.upsert", edit, used);
        stands(p, "Edited", "0.8");
        ok(200, "PATCH", "/products/" + p, Map.of("salesPrice", 0.9));
        pull();
        push(admin, "product.upsert", edit, used);
        stands(p, "Edited", "0.9");
    }
}
