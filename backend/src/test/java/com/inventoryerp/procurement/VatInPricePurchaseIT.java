package com.inventoryerp.procurement;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Buying at prices with the VAT in them, as a shop's wholesaler quotes them (docs/spec/procurement.md "Prices that hold
 * their tax"): the bill at the very price of the order is not held up, goods sent back take off the debt what they
 * cost, and a debit note is as much as it says.
 */
class VatInPricePurchaseIT extends ApiTestSupport {

    @Autowired
    SettingResolverService settingResolver;

    String warehouse;
    String vat;

    @BeforeAll
    void fixtures() {
        warehouse = ok(201, "POST", "/inventory/locations", Map.of("code", "VIP-" + suffix(), "name", "VAT in price "
                + suffix(), "type", "warehouse")).get("id").asString();
        vat = ok(201, "POST", "/taxes", Map.of("name", "VAT in the price " + suffix(), "rate", 18, "type", "vat",
                "vatCategory", "standard", "isInclusive", true)).get("id").asString();
    }

    // ------------------------------------------------------------------ helpers

    static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    JsonNode money(String method, String path, Object body) {
        Res r = call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    String partner(String role) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"" + role + "\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, now())").params(id, demoOrg, "VIP-" + suffix(), "Drinks " + suffix())
                .update();
        return id;
    }

    String product() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                        + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                        + " 'stockable', true, 'AVCO', 0, 0, now())")
                .params(id, demoOrg, "VIP-" + suffix(), "Gin " + suffix()).update();
        return id;
    }

    /** One line of {@code qty} × {@code price}, the VAT in it. */
    List<Map<String, Object>> line(String product, int qty, int price) {
        Map<String, Object> line = new LinkedHashMap<>(Map.of("description", "Gin", "quantity", qty, "unitPrice", price,
                "taxId", vat));
        if (product != null) {
            line.put("productId", product);
        }
        return List.of(line);
    }

    /** An order of {@code qty} × 1,300, all of it received. */
    String received(String supplier, String product, int qty) {
        String order = ok(201, "POST", "/procurement/purchase-orders", Map.of("partnerId", supplier, "warehouseId",
                warehouse, "paymentType", "credit", "lines", line(product, qty, 1300))).get("id").asString();
        money("POST", "/procurement/purchase-orders/" + order + "/receive", Map.of("warehouseId", warehouse, "lines",
                List.of(Map.of("productId", product, "description", "Gin", "quantity", qty))));
        return order;
    }

    String bill(String supplier, String order, String product, int qty, int price) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("partnerId", supplier, "issueDate",
                demoToday().toString(), "lines", line(product, qty, price)));
        if (order != null) {
            body.put("purchaseOrderIds", List.of(order));
        }
        return ok(200, "POST", "/vendor-bills", body).get("id").asString();
    }

    Res post(String bill) {
        return as("POST", "/vendor-bills/" + bill + "/post", Map.of());
    }

    JsonNode sendBack(String supplier, String bill, String product, int qty) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("direction", "inbound", "partnerId", supplier, "reason",
                "returned_goods", "locationId", locationOf(product), "lines", line(product, qty, 1300)));
        if (bill != null) {
            body.put("documentId", bill);
        }
        return postedNote(body);
    }

    JsonNode postedNote(Map<String, Object> body) {
        String id = ok(201, "POST", "/procurement/debit-notes", body).get("id").asString();
        money("PATCH", "/procurement/debit-notes/" + id + "/post", null);
        return ok(200, "GET", "/procurement/debit-notes/" + id, null);
    }

    /** Debit − credit of a mapped account, of one partner when given (as the tenant: the tables have row security). */
    BigDecimal balance(String key, String partner) {
        String sql = "SELECT COALESCE(SUM(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"AccountMapping\" m ON m.\"accountId\" = l.\"accountId\" AND m.\"organizationId\" ="
                + " l.\"organizationId\" AND m.key = ? AND m.\"deletedAt\" IS NULL WHERE l.\"organizationId\" = ? AND"
                + " (?::text IS NULL OR l.\"partnerId\" = ?)";
        return TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> new TransactionTemplate(txm)
                .execute(s -> jdbc.sql(sql).params(key, demoOrg, partner, partner).query(BigDecimal.class).single()));
    }

    BigDecimal owed(String supplier) {
        return balance("accounts_payable", supplier).negate();
    }

    /** Where the goods are: an order says it, a bill that receives puts them in the company's first warehouse. */
    String locationOf(String product) {
        return jdbc.sql("SELECT \"locationId\" FROM \"StockItem\" WHERE \"productId\" = ? AND quantity > 0")
                .param(product).query(String.class).single();
    }

    BigDecimal onHand(String product) {
        return jdbc.sql("SELECT COALESCE(SUM(quantity), 0) FROM \"StockItem\" WHERE \"productId\" = ?").param(product)
                .query(BigDecimal.class).single();
    }

    static BigDecimal figure(JsonNode node, String name) {
        return new BigDecimal(node.get(name).asString());
    }

    // ------------------------------------------------------------------ the bill of an order

    @Test
    @DisplayName("the supplier's bill at the price of the order posts, and the debt stays what the goods cost")
    void billAtTheOrderPrice() {
        String supplier = partner("isSupplier");
        String gin = product();
        String order = received(supplier, gin, 10);
        assertThat(owed(supplier)).isEqualByComparingTo("13000");

        String bill = bill(supplier, order, gin, 10, 1300);
        JsonNode match = ok(201, "POST", "/procurement/three-way-match/validate-bill/" + bill, null);
        assertThat(match.get("matches").findValuesAsString("status")).as(match.toString()).containsOnly("matched");
        Res posted = post(bill);
        assertThat(posted.status()).as("nobody has to override a right bill: " + posted.raw().body()).isEqualTo(200);
        assertThat(figure(posted.body(), "totalAmount")).isEqualByComparingTo("13000");
        assertThat(owed(supplier)).isEqualByComparingTo("13000");
    }

    @Test
    @DisplayName("a bill dearer than the order is still held up")
    void dearerBillIsHeldUp() {
        String supplier = partner("isSupplier");
        String gin = product();
        String order = received(supplier, gin, 10);
        Res refused = post(bill(supplier, order, gin, 10, 1600));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        assertThat(refused.body().get("message").asString()).startsWith("Three-way match failed: 1 line(s) blocked");
        assertThat(owed(supplier)).isEqualByComparingTo("13000");
    }

    // ------------------------------------------------------------------ goods sent back

    @Test
    @DisplayName("goods of an order sent back: the debt goes down by their price, with or without the bill named")
    void sentBackFromAnOrder() {
        String supplier = partner("isSupplier");
        String gin = product();
        String order = received(supplier, gin, 10);
        BigDecimal inputTax = balance("tax_receivable", null);

        JsonNode loose = sendBack(supplier, null, gin, 4);
        assertThat(figure(loose, "totalAmount")).as("4 × 1,300, not 18 % more").isEqualByComparingTo("5200");
        assertThat(owed(supplier)).isEqualByComparingTo("7800");

        String bill = bill(supplier, order, gin, 6, 1300);
        Res posted = post(bill);
        assertThat(posted.status()).as(posted.raw().body()).isEqualTo(200);
        assertThat(owed(supplier)).isEqualByComparingTo("7800");
        JsonNode named = sendBack(supplier, bill, gin, 2);
        assertThat(figure(named, "subtotal")).isEqualByComparingTo("2600");
        assertThat(figure(named, "taxAmount")).as("the goods took no input VAT").isEqualByComparingTo("0");
        assertThat(owed(supplier)).isEqualByComparingTo("5200");
        assertThat(balance("tax_receivable", null)).isEqualByComparingTo(inputTax);
        assertThat(onHand(gin)).isEqualByComparingTo("4");
    }

    @Test
    @DisplayName("goods that came with their bill took the VAT back: sent back, the VAT goes with them")
    void sentBackFromABillThatReceived() {
        String setting = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Setting\" (id, \"organizationId\", key, value, \"scopeType\", \"updatedAt\") VALUES"
                + " (?, ?, 'procurement.billWithoutReceipt', '\"auto_receive\"'::jsonb, 'organization', now())")
                .params(setting, demoOrg).update();
        settingResolver.invalidate(demoOrg);
        try {
            String supplier = partner("isSupplier");
            String gin = product();
            BigDecimal inputTax = balance("tax_receivable", null);
            String bill = bill(supplier, null, gin, 10, 1300);
            Res posted = post(bill);
            assertThat(posted.status()).as(posted.raw().body()).isEqualTo(200);
            assertThat(owed(supplier)).isEqualByComparingTo("13000");
            assertThat(balance("tax_receivable", null).subtract(inputTax)).isEqualByComparingTo("1983");

            JsonNode note = sendBack(supplier, bill, gin, 10);
            assertThat(figure(note, "subtotal")).isEqualByComparingTo("11017");
            assertThat(figure(note, "taxAmount")).isEqualByComparingTo("1983");
            assertThat(figure(note, "totalAmount")).isEqualByComparingTo("13000");
            assertThat(owed(supplier)).isEqualByComparingTo("0");
            assertThat(balance("tax_receivable", null)).isEqualByComparingTo(inputTax);
            assertThat(onHand(gin)).isEqualByComparingTo("0");
        } finally {
            jdbc.sql("DELETE FROM \"Setting\" WHERE id = ?").param(setting).update();
            settingResolver.invalidate(demoOrg);
        }
    }

    // ------------------------------------------------------------------ notes without goods

    @Test
    @DisplayName("a note to a customer and one from a supplier are as much as they say, the VAT is a part of it")
    void notesWithoutGoods() {
        String customer = partner("isCustomer");
        BigDecimal outputTax = balance("tax_payable", null);
        JsonNode charge = postedNote(Map.of("direction", "outbound", "partnerId", customer, "reason",
                "price_adjustment", "lines", line(null, 1, 13000)));
        assertThat(figure(charge, "totalAmount")).isEqualByComparingTo("13000");
        assertThat(figure(charge, "taxAmount")).isEqualByComparingTo("1983");
        assertThat(balance("accounts_receivable", customer)).isEqualByComparingTo("13000");
        assertThat(outputTax.subtract(balance("tax_payable", null))).isEqualByComparingTo("1983");

        String supplier = partner("isSupplier");
        JsonNode raised = postedNote(Map.of("direction", "inbound", "partnerId", supplier, "reason", "price_adjustment",
                "lines", line(null, 2, 6500)));
        assertThat(figure(raised, "totalAmount")).isEqualByComparingTo("13000");
        assertThat(owed(supplier)).isEqualByComparingTo("13000");
    }
}
