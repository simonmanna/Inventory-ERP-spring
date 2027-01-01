package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Why an order in another currency needs approval: list prices, price limits, margin floors and the approval amount are in
 * the company's currency (UGX), the order's prices are not. The item lists at 5,000 UGX, 1.351351 USD at 3,700.
 */
class SalesForeignOrderApprovalIT extends SaleTestBase {

    String item;

    @BeforeEach
    void item() {
        defaults();
        item = ok(201, "POST", "/products", Map.of("code", "FOA-" + UUID.randomUUID().toString().substring(0, 8), "name",
                "Foreign approval item", "productType", "service", "salesPrice", 5000, "costPrice", 3000)).get("id")
                .asString();
    }

    @AfterEach
    void defaults() {
        ok(200, "PUT", "/sales/settings", Map.of("roleDiscountLimits", List.of(), "orderMaxDiscountPercent", 10,
                "orderApprovalAmount", 0, "orderApprovalAlways", false));
    }

    JsonNode usd(double quantity, double unitPrice) {
        return ok(201, "POST", "/sales/orders", Map.of("partnerId", customer(), "currencyCode", "USD", "exchangeRate",
                3700, "lines", List.of(Map.of("productId", item, "quantity", quantity, "unitPrice", unitPrice))));
    }

    static List<String> reasons(JsonNode order) {
        List<String> out = new ArrayList<>();
        order.get("approvalReasons").forEach(r -> out.add(r.asString()));
        return out;
    }

    @Test
    @DisplayName("a price above the list price is no discount; one 26 % below it is, and says so")
    void discount() {
        JsonNode above = usd(1, 100);
        assertThat(reasons(above)).isEmpty();
        assertThat(above.get("approvalStatus").asString()).isEqualTo("not_required");
        assertThat(reasons(usd(1, 1))).containsExactly("Discount 26% exceeds the 10% limit");
    }

    @Test
    @DisplayName("the list price itself is no discount, also when no discount at all is allowed")
    void listPrice() {
        ok(200, "PUT", "/sales/settings", Map.of("orderMaxDiscountPercent", 0));
        JsonNode order = ok(201, "POST", "/sales/orders", Map.of("partnerId", customer(), "currencyCode", "USD",
                "exchangeRate", 3700, "lines", List.of(Map.of("productId", item, "quantity", 1))));
        assertThat(order.get("lines").get(0).get("unitPrice").asDouble()).isEqualTo(1.351351);
        assertThat(reasons(order)).isEmpty();
    }

    @Test
    @DisplayName("a price from a list in the order's own currency is compared as it stands")
    void listInTheOrdersCurrency() {
        String list = ok(201, "POST", "/sales/pricelists", Map.of("code", "FOA-" + UUID.randomUUID(), "name", "USD list "
                + UUID.randomUUID(), "type", "wholesale", "currencyCode", "USD")).get("id").asString();
        String buyer = customer();
        ok(201, "POST", "/sales/pricelists/" + list + "/items", Map.of("scope", "product", "productId", item, "compute",
                "fixed", "value", 2, "partnerId", buyer));
        for (double[] priceAndReasons : new double[][] {{2, 0}, {1, 1}}) {
            JsonNode order = ok(201, "POST", "/sales/orders", Map.of("partnerId", buyer, "currencyCode", "USD",
                    "exchangeRate", 3700, "lines", List.of(Map.of("productId", item, "quantity", 1, "unitPrice",
                            priceAndReasons[0]))));
            assertThat(reasons(order)).as("at " + priceAndReasons[0]).hasSize((int) priceAndReasons[1]);
        }
    }

    @Test
    @DisplayName("the approval amount is in the company's currency: 200 USD is 740,000, over 500,000; 100 USD is not")
    void approvalAmount() {
        ok(200, "PUT", "/sales/settings", Map.of("orderApprovalAmount", 500000));
        assertThat(reasons(usd(2, 100))).containsExactly("Total exceeds the approval amount of 500000");
        assertThat(reasons(usd(1, 100))).isEmpty();
    }

    @Test
    @DisplayName("lowest and highest prices are compared, and named, in the order's currency")
    void priceLimits() {
        ok(200, "PUT", "/sales/price-limits", Map.of("productId", item, "minPrice", 4625, "maxPrice", 7400));
        assertThat(reasons(usd(1, 1.3))).isEmpty();
        assertThat(reasons(usd(1, 1.24))).containsExactly("Price of Foreign approval item is below the minimum of 1.25 USD");
        assertThat(reasons(usd(1, 3))).containsExactly("Price of Foreign approval item is above the maximum of 2 USD");
    }

    @Test
    @DisplayName("the smallest margin: cost 3,000 and 20 % make 3,750, 1.013514 USD")
    void marginFloor() {
        ok(200, "PUT", "/sales/settings", Map.of("orderMaxDiscountPercent", 90));
        String floor = ok(201, "POST", "/sales/margin-floors", Map.of("productId", item, "minMarginPercent", 20)).get("id")
                .asString();
        try {
            assertThat(reasons(usd(1, 1.02))).isEmpty();
            assertThat(reasons(usd(1, 1.01))).containsExactly("Price of Foreign approval item is below the 20% margin floor");
        } finally {
            ok(200, "DELETE", "/sales/margin-floors/" + floor, null);
        }
    }

    @Test
    @DisplayName("an order in the company's currency is judged as before")
    void companyCurrency() {
        JsonNode order = ok(201, "POST", "/sales/orders", Map.of("partnerId", customer(), "lines", List.of(Map.of(
                "productId", item, "quantity", 1, "unitPrice", 4000))));
        assertThat(reasons(order)).containsExactly("Discount 20% exceeds the 10% limit");
    }
}
