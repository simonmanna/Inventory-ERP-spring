package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.core.web.PriceListController;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The price lookup of the forms, and the lists behind it: applied only to lines without a price. */
class PriceListIT extends ApiTestSupport {

    String ton;
    String truck;
    String sand;
    String customer;
    String other;

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    @BeforeAll
    void fixtures() {
        ton = jdbc.sql("SELECT id FROM \"UnitOfMeasure\" WHERE \"organizationId\" = ? AND code = 'TON'").param(demoOrg)
                .query(String.class).single();
        truck = jdbc.sql("SELECT id FROM \"UnitOfMeasure\" WHERE \"organizationId\" = ? AND code = 'TRUCK'").param(demoOrg)
                .query(String.class).single();
        sand = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costPrice\", \"salesPrice\", \"uomId\", \"salesUomId\", \"updatedAt\") VALUES (?, ?, ?, ?, 'service',"
                + " false, 0, 100, ?, ?, now())").params(sand, demoOrg, "PL-" + sfx(), "List sand " + sfx(), ton, ton)
                .update();
        ok(200, "PUT", "/products/" + sand + "/unit-profile", Map.of("tonnesPerTruckload", 30));
        customer = partner();
        other = partner();
    }

    String partner() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, now())").params(id, demoOrg, "PLC-" + sfx(), "List cust " + sfx()).update();
        return id;
    }

    JsonNode resolve(String partner, Object qty, String uomId) {
        return ok(200, "POST", "/price-lists/resolve", uomId == null ? Map.of("partnerId", partner, "productId", sand,
                "quantity", qty) : Map.of("partnerId", partner, "productId", sand, "quantity", qty, "uomId", uomId));
    }

    @Test
    @DisplayName("a contract list prices its customer, a quantity break wins, others keep the catalogue price")
    void tiersAndBreaks() {
        String list = customerPricelist(sand, 90, customer);
        ok(201, "POST", "/sales/pricelists/" + list + "/items", Map.of("scope", "product", "productId", sand, "compute",
                "fixed", "minQuantity", 100, "value", 80));
        assertThat(resolve(customer, 10, null).get("unitPrice").decimalValue()).isEqualByComparingTo("90");
        assertThat(resolve(customer, 100, null).get("unitPrice").decimalValue()).isEqualByComparingTo("80");
        assertThat(resolve(other, 10, null).get("matched").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("a rule per stock unit scales to the line's unit; a rule in that unit is exact")
    void unitPrices() {
        String c = partner();
        String list = customerPricelist(sand, 90, c);
        assertThat(resolve(c, 1, truck).get("unitPrice").decimalValue()).isEqualByComparingTo("2700");
        ok(201, "POST", "/sales/pricelists/" + list + "/items", Map.of("scope", "product", "productId", sand, "compute",
                "fixed", "uomId", truck, "value", 2500));
        assertThat(resolve(c, 1, truck).get("unitPrice").decimalValue()).isEqualByComparingTo("2500");
    }

    @Test
    @DisplayName("invoices and orders: a line with no price takes the list, a typed price wins")
    void applied() {
        String c = partner();
        customerPricelist(sand, 70, c);
        JsonNode inv = ok(200, "POST", "/invoices", Map.of("partnerId", c, "issueDate", LocalDate.now().toString(),
                "lines", List.of(Map.of("productId", sand, "quantity", 2), Map.of("productId", sand, "quantity", 2,
                        "unitPrice", 95))));
        assertThat(new BigDecimal(inv.get("lines").get(0).get("unitPrice").asString())).isEqualByComparingTo("70");
        assertThat(new BigDecimal(inv.get("lines").get(1).get("unitPrice").asString())).isEqualByComparingTo("95");
        JsonNode order = ok(200, "POST", "/orders", Map.of("partnerId", c, "lines", List.of(Map.of("productId", sand,
                "quantity", 2))));
        assertThat(new BigDecimal(order.get("items").get(0).get("unitPrice").asString())).isEqualByComparingTo("70");
        ok(200, "POST", "/orders/" + order.get("id").asString() + "/cancel", Map.of("reason", "test"));
    }

    @Test
    @DisplayName("an expired list prices nothing")
    void expired() {
        String c = partner();
        String list = customerPricelist(sand, 1, c);
        ok(200, "PUT", "/sales/pricelists/" + list, Map.of("validTo", "2020-01-01"));
        assertThat(resolve(c, 1, null).get("matched").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("another company finds no price for this product; the lookup needs its right")
    void guards() {
        String c = partner();
        customerPricelist(sand, 90, c);
        assertThat(call("POST", "/price-lists/resolve", Map.of("partnerId", c, "productId", sand, "quantity", 1),
                otherToken).body().get("matched").asBoolean()).isFalse();
        assertThat(assertAuthorizationMatrix(PriceListController.class)).isEqualTo(1);
    }
}
