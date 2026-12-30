package com.inventoryerp.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.common.BusinessZone;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * ADR-S083: wholesale prices and sales on account at a till without a connection. The prices are the shared examples
 * ({@code contract-tests/sync-protocol/parity/till-prices.json}) that the web till's {@code offline-quote.test.ts} also
 * passes. A sale on account that the credit rules refuse online is booked when it comes from an outage (the goods have
 * left the shop) and put up for review.
 */
class SyncOfflineTillIT extends ApiTestSupport {

    static final Path EXAMPLES = Path.of("../contract-tests/sync-protocol/parity/till-prices.json");

    final List<String> registers = new ArrayList<>();
    final List<String> lists = new ArrayList<>();
    String previousMode;
    String previousDefault;
    String token;
    String deviceId;
    String adminId;
    String service;
    String session;
    int seq;

    @BeforeAll
    void fixtures() {
        previousMode = ok(200, "GET", "/pos/settings", null).path("posMode").asString("cafe");
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "retail"));
        for (JsonNode l : ok(200, "GET", "/sales/pricelists", null)) {
            if (l.path("isDefault").asBoolean(false) && l.path("branchId").asString("").isEmpty()) {
                previousDefault = l.get("id").asString();
            }
        }
        JsonNode device = ok(201, "POST", "/sync/devices/register", Map.of("name", "Offline till", "platform", "web"));
        token = device.get("deviceToken").asString();
        deviceId = device.get("id").asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        service = product("Counter service", 100);
        session = openAdminShift("OT-" + sfx(), registers);
    }

    @AfterAll
    void restore() {
        lists.forEach(l -> as("DELETE", "/sales/pricelists/" + l, null));
        if (previousDefault != null) {
            ok(200, "PUT", "/sales/pricelists/" + previousDefault, Map.of("isDefault", true));
        }
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", previousMode));
        jdbc.sql("UPDATE \"SyncOpDeadLetter\" SET status = 'discarded' WHERE \"deviceId\" = ? AND status = 'open'")
                .param(deviceId).update();
        releaseHeldOrders();
        forceCloseSessions(registers);
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    String product(String name, int price) {
        return ok(201, "POST", "/products", Map.of("code", "OT-" + sfx(), "name", name + " " + sfx(), "productType",
                "service", "salesPrice", price, "costPrice", 0)).get("id").asString();
    }

    String customer(int limit) {
        String id = ok(201, "POST", "/partners", Map.of("code", "OT-C-" + sfx(), "name", "Shop " + sfx(), "isCustomer",
                true)).get("id").asString();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = ? WHERE id = ?").params(limit, id).update();
        return id;
    }

    // ------------------------------------------------------------------------------------------------------ prices

    @Test
    @DisplayName("the shared price examples: the server's quote gives the price the offline till shows")
    void prices() throws Exception {
        JsonNode examples = JsonMapper.builder().build().readTree(Files.readString(EXAMPLES));
        Map<String, String> ids = new LinkedHashMap<>();
        for (var p : examples.get("products").properties()) {
            String id = product(p.getKey(), p.getValue().get("salesPrice").asInt());
            ids.put(p.getKey(), id);
            if (p.getValue().has("carton")) {
                String carton = UUID.randomUUID().toString();
                jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                        + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, 'Carton', 'unit', 1, 1, 1, now())")
                        .params(carton, demoOrg, "CT-" + sfx()).update();
                ok(200, "PATCH", "/products/" + id, Map.of("units", List.of(Map.of("uomId", carton, "factor",
                        p.getValue().get("carton").asInt(), "isPurchase", true, "isSales", true))));
                ids.put("carton", carton);
            }
            if (p.getValue().has("variants")) {
                variants(id, p.getValue().get("variants"), ids);
            }
        }
        for (var c : examples.get("customers").properties()) {
            ids.put("customer:" + c.getKey(), customer(0));
        }
        for (var l : examples.get("lists").properties()) {
            Map<String, Object> body = new LinkedHashMap<>(Map.of("code", "OT-" + sfx(), "name", l.getKey(), "isDefault",
                    l.getValue().path("isDefault").asBoolean(false), "tillSelectable",
                    l.getValue().path("offered").asBoolean(false)));
            if (l.getValue().has("base")) {
                body.put("basePricelistId", ids.get("list:" + l.getValue().get("base").asString()));
            }
            dates(l.getValue(), body);
            String list = ok(201, "POST", "/sales/pricelists", body).get("id").asString();
            lists.add(list);
            ids.put("list:" + l.getKey(), list);
            for (JsonNode i : l.getValue().get("items")) {
                ok(201, "POST", "/sales/pricelists/" + list + "/items", rule(i, ids));
            }
        }
        for (var c : examples.get("customers").properties()) {
            if (!c.getValue().isNull()) {
                ok(200, "POST", "/sales/pricelists/" + ids.get("list:" + c.getValue().asString()) + "/assign",
                        Map.of("partnerIds", List.of(ids.get("customer:" + c.getKey()))));
            }
        }
        for (var c : examples.get("categories").properties()) {
            String category = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"PartnerCategory\" (id, \"organizationId\", name, \"updatedAt\")"
                    + " VALUES (?, ?, ?, now())").params(category, demoOrg, "Shops " + sfx()).update();
            ok(200, "POST", "/sales/pricelists/" + ids.get("list:" + c.getValue().asString()) + "/assign",
                    Map.of("partnerCategoryIds", List.of(category)));
            jdbc.sql("UPDATE \"Partner\" SET \"categoryId\" = ? WHERE id = ?").params(category,
                    ids.get("customer:" + c.getKey())).update();
        }
        for (JsonNode c : examples.get("cases")) {
            Map<String, Object> line = new LinkedHashMap<>(Map.of("productId", ids.get(c.get("product").asString()),
                    "description", "x", "quantity", c.get("quantity").asInt(), "unitPrice", 0));
            if (c.has("variant")) {
                line.put("variantId", ids.get(c.get("variant").asString()));
            }
            Map<String, Object> body = new LinkedHashMap<>(Map.of("lines", List.of(line)));
            if (c.has("customer")) {
                body.put("partnerId", ids.get("customer:" + c.get("customer").asString()));
            }
            if (c.has("chosen")) {
                body.put("pricelistId", ids.get("list:" + c.get("chosen").asString()));
            }
            Res quote = as("POST", "/pos/orders/quote", body);
            assertThat(quote.status()).as(quote.raw().body()).isLessThan(300);
            assertThat(quote.body().get("baseLines").get(0).get("unitPrice").decimalValue()).as(c.get("name").asString())
                    .isEqualByComparingTo(c.get("price").decimalValue());
        }

        // a till cannot tell where the goods go, so it never hears of a price for one zone
        Res pull = call("GET", "/sync/pull?scopes=priceLists", null, Map.of("X-Device-Token", token));
        assertThat(pull.status()).as(pull.raw().body()).isEqualTo(200);
        List<BigDecimal> wholesale = new ArrayList<>();
        for (JsonNode l : pull.body().get("data").get("priceLists")) {
            if (ids.get("list:wholesale").equals(l.get("id").asString())) {
                l.get("items").forEach(i -> wholesale.add(i.get("value").decimalValue()));
            }
        }
        assertThat(wholesale).anyMatch(v -> v.compareTo(new BigDecimal("850")) == 0)
                .noneMatch(v -> v.compareTo(new BigDecimal("4")) == 0);
    }

    @Test
    @DisplayName("ADR-S115: the shared examples of full packs, with the company's switch on, and what a till is sent")
    void packPrices() throws Exception {
        JsonNode examples = JsonMapper.builder().build().readTree(Files.readString(EXAMPLES)).get("packs");
        Map<String, String> ids = new LinkedHashMap<>();
        for (var p : examples.get("products").properties()) {
            String id = product(p.getKey(), 1);
            ids.put(p.getKey(), id);
            jdbc.sql("UPDATE \"Product\" SET \"salesPrice\" = ? WHERE id = ?").params(p.getValue().get("salesPrice")
                    .decimalValue(), id).update();
            List<Map<String, Object>> units = new ArrayList<>();
            for (var u : p.getValue().get("packs").properties()) {
                String uom = UUID.randomUUID().toString();
                jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                        + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, 'Pack', 'unit', 1, 1, 1, now())")
                        .params(uom, demoOrg, "PK-" + sfx()).update();
                ids.put(p.getKey() + "." + u.getKey(), uom);
                Map<String, Object> unit = new LinkedHashMap<>(Map.of("uomId", uom, "factor", u.getValue().get("factor")
                        .asInt(), "isPurchase", true, "isSales", u.getValue().path("sold").asBoolean(true)));
                if (u.getValue().has("price")) {
                    unit.put("salePrice", u.getValue().get("price").decimalValue());
                }
                units.add(unit);
            }
            ok(200, "PATCH", "/products/" + id, Map.of("units", units));
            if (p.getValue().has("variants")) {
                variants(id, p.getValue().get("variants"), ids);
                p.getValue().get("variants").properties().forEach(v -> jdbc.sql("UPDATE \"ProductVariant\" SET"
                        + " \"salesPrice\" = ? WHERE id = ?").params(v.getValue().decimalValue(), ids.get(v.getKey()))
                        .update());
                for (var v : p.getValue().get("variantPacks").properties()) {
                    v.getValue().properties().forEach(u -> jdbc.sql("INSERT INTO \"ProductVariantUomPrice\""
                            + " (\"organizationId\", \"variantId\", \"uomId\", \"salePrice\") VALUES (?, ?, ?, ?)")
                            .params(demoOrg, ids.get(v.getKey()), ids.get(p.getKey() + "." + u.getKey()), u.getValue()
                                    .decimalValue()).update());
                }
            }
        }
        for (var l : examples.get("lists").properties()) {
            Map<String, Object> body = new LinkedHashMap<>(Map.of("code", "OT-" + sfx(), "name", l.getKey(),
                    "tillSelectable", true));
            if (l.getValue().has("base")) {
                body.put("basePricelistId", ids.get("list:" + l.getValue().get("base").asString()));
            }
            String list = ok(201, "POST", "/sales/pricelists", body).get("id").asString();
            lists.add(list);
            ids.put("list:" + l.getKey(), list);
            for (JsonNode i : l.getValue().get("items")) {
                ok(201, "POST", "/sales/pricelists/" + list + "/items", rule(i, ids));
            }
        }
        BigDecimal off = packQuote(ids, "cola", null, new BigDecimal("13"), null);
        assertThat(off).as("switched off, bottles have the single price").isEqualByComparingTo("0.75");
        assertThat(cola(ids).get("pack").asBoolean()).isFalse();
        ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", true));
        try {
            for (JsonNode c : examples.get("cases")) {
                BigDecimal quantity = c.get("quantity").decimalValue();
                BigDecimal each = packQuote(ids, c.get("product").asString(), c.path("variant").asString(null), quantity,
                        c.path("chosen").asString(null));
                // one unit price of six decimals for the whole line
                assertThat(each.multiply(quantity)).as(c.get("name").asString()).isCloseTo(c.get("total").decimalValue(),
                        org.assertj.core.api.Assertions.within(quantity.movePointLeft(6)));
            }
            JsonNode sent = cola(ids);
            assertThat(sent.get("pack").asBoolean()).isTrue();
            assertThat(sent.get("salePrice").decimalValue()).isEqualByComparingTo("8.4");
        } finally {
            ok(200, "PUT", "/sales/pricing/policy", Map.of("packPricing", false));
        }
    }

    BigDecimal packQuote(Map<String, String> ids, String product, String variant, BigDecimal quantity, String chosen) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("productId", ids.get(product), "description", "x",
                "quantity", quantity, "unitPrice", 0));
        if (variant != null) {
            line.put("variantId", ids.get(variant));
        }
        Map<String, Object> body = new LinkedHashMap<>(Map.of("lines", List.of(line)));
        if (chosen != null) {
            body.put("pricelistId", ids.get("list:" + chosen));
        }
        Res quote = as("POST", "/pos/orders/quote", body);
        assertThat(quote.status()).as(quote.raw().body()).isLessThan(300);
        return quote.body().get("baseLines").get(0).get("unitPrice").decimalValue();
    }

    /** The case of 12 as a till gets it. */
    JsonNode cola(Map<String, String> ids) {
        Res pull = call("GET", "/sync/pull?scopes=uomConversions", null, Map.of("X-Device-Token", token));
        assertThat(pull.status()).as(pull.raw().body()).isEqualTo(200);
        for (JsonNode u : pull.body().get("data").get("uomConversions")) {
            if (ids.get("cola.case12").equals(u.get("uomId").asString())) {
                return u;
            }
        }
        throw new AssertionError("the case was not sent");
    }

    @Test
    @DisplayName("a price list in another currency never prices a till line, with or without a connection")
    void otherCurrency() {
        String own = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(demoOrg)
                .query(String.class).single();
        String other = "USD".equals(own) ? "EUR" : "USD";
        String gin = product("Gin", 10300);
        String foreign = currencyList(other, null);
        currencyRule(foreign, gin, "fixed", 5, null);
        String ownList = currencyList(own.toLowerCase(java.util.Locale.ROOT), null);
        currencyRule(ownList, gin, "fixed", 9300, null);
        String based = currencyList(own, foreign);
        currencyRule(based, gin, "surcharge", 10, null);

        assertThat(tillPrice(gin, currencyCustomer(foreign))).as("the shelf price, not 5")
                .isEqualByComparingTo("10300");
        assertThat(tillPrice(gin, currencyCustomer(ownList))).as("its own currency, however it is written")
                .isEqualByComparingTo("9300");
        assertThat(tillPrice(gin, currencyCustomer(based))).as("10 % on the shelf price, not on 5")
                .isEqualByComparingTo("11330");
        String bound = customer(0);
        currencyRule(foreign, gin, "fixed", 6, bound);
        assertThat(tillPrice(gin, bound)).as("a rule bound to the customer").isEqualByComparingTo("10300");

        // a till without a connection prices from the lists it was sent
        Res pull = call("GET", "/sync/pull?scopes=priceLists", null, Map.of("X-Device-Token", token));
        assertThat(pull.status()).as(pull.raw().body()).isEqualTo(200);
        List<String> sent = new ArrayList<>();
        pull.body().get("data").get("priceLists").forEach(l -> sent.add(l.get("id").asString()));
        assertThat(sent).contains(ownList, based).doesNotContain(foreign);
    }

    String currencyList(String currency, String base) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("code", "OT-" + sfx(), "name", "List in " + currency,
                "currencyCode", currency));
        if (base != null) {
            body.put("basePricelistId", base);
        }
        String id = ok(201, "POST", "/sales/pricelists", body).get("id").asString();
        lists.add(id);
        return id;
    }

    void currencyRule(String list, String product, String compute, int value, String customer) {
        Map<String, Object> rule = new LinkedHashMap<>(Map.of("scope", "product", "productId", product, "compute",
                compute, "value", value));
        if (customer != null) {
            rule.put("partnerId", customer);
        }
        ok(201, "POST", "/sales/pricelists/" + list + "/items", rule);
    }

    String currencyCustomer(String list) {
        String id = customer(0);
        ok(200, "POST", "/sales/pricelists/" + list + "/assign", Map.of("partnerIds", List.of(id)));
        return id;
    }

    BigDecimal tillPrice(String product, String customer) {
        Res quote = as("POST", "/pos/orders/quote", Map.of("partnerId", customer, "lines", List.of(Map.of("productId",
                product, "description", "x", "quantity", 1, "unitPrice", 0))));
        assertThat(quote.status()).as(quote.raw().body()).isLessThan(300);
        return quote.body().get("baseLines").get(0).get("unitPrice").decimalValue();
    }

    void variants(String product, JsonNode sizes, Map<String, String> ids) {
        List<Map<String, Object>> values = new ArrayList<>();
        sizes.properties().forEach(s -> values.add(Map.of("name", s.getKey())));
        JsonNode attr = ok(201, "POST", "/variant-attributes", Map.of("name", "Size " + sfx(), "values", values));
        List<String> valueIds = new ArrayList<>();
        attr.get("values").forEach(v -> valueIds.add(v.get("id").asString()));
        JsonNode cfg = ok(200, "PUT", "/products/" + product + "/attribute-lines", Map.of("lines", List.of(Map.of(
                "attributeId", attr.get("id").asString(), "valueIds", valueIds))));
        for (JsonNode v : cfg.get("variants")) {
            String name = v.get("name").asString();
            ids.put(name, v.get("id").asString());
            ok(200, "PATCH", "/products/" + product + "/variants/" + v.get("id").asString(), Map.of("salesPrice",
                    sizes.get(name).asInt()));
        }
    }

    static Map<String, Object> rule(JsonNode i, Map<String, String> ids) {
        Map<String, Object> r = new LinkedHashMap<>(Map.of("scope", i.has("product") ? "product" : "all", "compute",
                i.get("compute").asString(), "value", i.get("value").decimalValue()));
        if (i.has("product")) {
            r.put("productId", ids.get(i.get("product").asString()));
        }
        if (i.has("variant")) {
            r.put("variantId", ids.get(i.get("variant").asString()));
        }
        if (i.has("unit")) {
            r.put("uomId", ids.get(i.get("unit").asString()));
        }
        if (i.has("customer")) {
            r.put("partnerId", ids.get("customer:" + i.get("customer").asString()));
        }
        if (i.has("zone")) {
            r.put("siteZone", i.get("zone").asString());
        }
        for (String k : List.of("minQuantity", "priority")) {
            if (i.has(k)) {
                r.put(k, i.get(k).asInt());
            }
        }
        dates(i, r);
        return r;
    }

    static void dates(JsonNode from, Map<String, Object> to) {
        for (String k : List.of("validFrom", "validTo")) {
            if (from.has(k)) {
                to.put(k, BusinessZone.today().plusDays(from.get(k).asInt()).toString());
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------ credit

    Map<String, Object> creditSale(String customer, int quantity, int devicePrice) {
        Map<String, Object> payload = new LinkedHashMap<>(Map.of("clientId", "sale-" + UUID.randomUUID(), "cashSessionId",
                session, "settleMode", "credit", "expectedTotal", quantity * devicePrice, "lines", List.of(Map.of(
                        "productId", service, "description", "Service", "quantity", quantity, "unitPrice", devicePrice))));
        if (customer != null) {
            payload.put("partnerId", customer);
        }
        return op("sale.checkout", payload, adminId);
    }

    Map<String, Object> op(String type, Map<String, Object> payload, String actor) {
        return new LinkedHashMap<>(Map.of("opId", "op-" + UUID.randomUUID(), "deviceSeq", ++seq, "type", type,
                "actorUserId", actor, "occurredAt", Instant.now().toString(), "payload", payload));
    }

    JsonNode push(Map<String, Object> op) {
        Res r = call("POST", "/sync/push", Map.of("deviceId", deviceId, "ops", List.of(op)), Map.of("X-Device-Token",
                token));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("results").get(0);
    }

    String applied(Map<String, Object> op) {
        JsonNode res = push(op);
        assertThat(res.get("status").asString()).as(res.toString()).isIn("applied", "replayed");
        return res.get("mapping").get("invoiceId").asString();
    }

    BigDecimal owes(String invoice) {
        return jdbc.sql("SELECT \"amountResidual\" FROM \"Invoice\" WHERE id = ?").param(invoice).query(BigDecimal.class)
                .single();
    }

    /** The open review items of a bill, through the review list. */
    List<JsonNode> reviews(String invoice) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode r : ok(200, "GET", "/sync/sales-reviews?status=open", null)) {
            if (invoice.equals(r.path("documentId").asString(null))) {
                out.add(r);
            }
        }
        return out;
    }

    Res online(String customer, int quantity) {
        return call("POST", "/pos/checkout", Map.of("partnerId", customer, "cashSessionId", session, "settleMode",
                "credit", "lines", List.of(Map.of("productId", service, "description", "Service", "quantity", quantity,
                        "unitPrice", 100))), Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    @Test
    @DisplayName("within the limit at the right price: booked, nothing to review; sent twice, booked once")
    void plainCreditSale() {
        String c = customer(1000);
        Map<String, Object> op = creditSale(c, 3, 100);
        String invoice = applied(op);
        assertThat(owes(invoice)).isEqualByComparingTo("300");
        assertThat(reviews(invoice)).isEmpty();
        assertThat(applied(op)).isEqualTo(invoice);
        assertThat(jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).isEqualTo(1);
    }

    @Test
    @DisplayName("another price than the till showed: the customer owes the server's price, noted, audited and reviewed")
    void creditPriceDiffers() {
        String invoice = applied(creditSale(customer(1000), 2, 80));
        assertThat(owes(invoice)).isEqualByComparingTo("200");
        assertThat(jdbc.sql("SELECT notes FROM \"Invoice\" WHERE id = ?").param(invoice).query(String.class).single())
                .contains("Offline price difference: device charged 160, catalog price 200");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"entityId\" = ? AND \"newValues\"::text LIKE"
                + " '%offline_price_variance%'").param(invoice).query(Long.class).single()).isEqualTo(1);
        List<JsonNode> r = reviews(invoice);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).get("kind").asString()).isEqualTo("price_variance");
        assertThat(r.get(0).get("expectedAmount").decimalValue()).isEqualByComparingTo("160");
        assertThat(r.get(0).get("actualAmount").decimalValue()).isEqualByComparingTo("200");
    }

    @Test
    @DisplayName("two outages use up one limit: the second sale is booked and reviewed; online it stays refused")
    void overTheLimit() {
        String c = customer(1000);
        applied(creditSale(c, 7, 100));
        Map<String, Object> second = creditSale(c, 4, 100);
        String invoice = applied(second);
        assertThat(applied(second)).isEqualTo(invoice);
        assertThat(owes(invoice)).isEqualByComparingTo("400");
        List<JsonNode> r = reviews(invoice);
        assertThat(r).as("one item, also when sent twice").hasSize(1);
        assertThat(r.get(0).get("kind").asString()).isEqualTo("offline_cap");
        assertThat(r.get(0).get("documentType").asString()).isEqualTo("pos_invoice");
        assertThat(r.get(0).get("reason").asString())
                .isEqualTo("Credit limit exceeded: outstanding 700 + 400 > limit 1000");
        assertThat(r.get(0).get("expectedAmount").decimalValue()).isEqualByComparingTo("1000");
        assertThat(r.get(0).get("actualAmount").decimalValue()).isEqualByComparingTo("1100");

        Res refused = online(c, 1);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
    }

    @Test
    @DisplayName("put on hold, or the limit removed, during the outage: booked and reviewed")
    void onHoldOrWithoutLimit() {
        String held = customer(1000);
        jdbc.sql("UPDATE \"Partner\" SET \"creditHold\" = true WHERE id = ?").param(held).update();
        List<JsonNode> r = reviews(applied(creditSale(held, 1, 100)));
        assertThat(r).hasSize(1);
        assertThat(r.get(0).get("reason").asString()).contains("on credit hold");
        assertThat(online(held, 1).status()).isEqualTo(400);

        String none = customer(0);
        boolean unlimitedRefused = online(none, 1).status() == 400;
        assertThat(reviews(applied(creditSale(none, 1, 100)))).hasSize(unlimitedRefused ? 1 : 0);
    }

    @Test
    @DisplayName("no customer, an unknown one, or a cashier without the credit right: still refused")
    void stillRefused() {
        assertThat(push(creditSale(null, 1, 100)).get("status").asString()).isEqualTo("failed");
        assertThat(push(creditSale(UUID.randomUUID().toString(), 1, 100)).get("status").asString()).isEqualTo("failed");
        String c = customer(1000);
        String noCredit = createUser(demoOrg, "ot-" + sfx().toLowerCase() + "@demo.test", "Passw0rd!" + sfx(), null);
        Map<String, Object> sale = creditSale(c, 1, 100);
        sale.put("actorUserId", noCredit);
        JsonNode res = push(sale);
        assertThat(res.get("status").asString()).as(res.toString()).isEqualTo("failed");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Invoice\" WHERE \"partnerId\" = ?").param(c).query(Long.class)
                .single()).isZero();
    }
}
