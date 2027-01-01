package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A quotation in another currency: list prices, price limits, margin floors, the approval amount and credit limits are in
 * the company's currency (UGX), the quotation's prices are not. The item lists at 5,000 UGX, 1.351351 USD at 3,700.
 */
class SalesForeignQuotationIT extends SaleTestBase {

    String item;

    @BeforeEach
    void item() {
        defaults();
        item = ok(201, "POST", "/products", Map.of("code", "FQ-" + UUID.randomUUID().toString().substring(0, 8), "name",
                "Foreign quote item", "productType", "service", "salesPrice", 5000, "costPrice", 3000)).get("id")
                .asString();
    }

    @AfterEach
    void defaults() {
        ok(200, "PUT", "/crm/config/settings", Map.of("quoteMaxDiscountPercent", 10, "quoteApprovalAmount", 0, "creditCheck",
                true));
    }

    Map<String, Object> body(String partner, String currency, Object rate, Map<String, Object> line) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("partnerId", partner, "currencyCode", currency, "lines",
                List.of(line)));
        if (rate != null) {
            b.put("exchangeRate", rate);
        }
        return b;
    }

    JsonNode usd(double quantity, double unitPrice) {
        return ok(201, "POST", "/sales/quotations", body(customer(), "USD", 3700, Map.of("productId", item, "quantity",
                quantity, "unitPrice", unitPrice)));
    }

    List<String> reasons(JsonNode quote) {
        JsonNode q = ok(200, "POST", "/sales/quotations/" + quote.get("id").asString() + "/submit", null);
        List<String> out = new ArrayList<>();
        q.get("approvalReasons").forEach(r -> out.add(r.asString()));
        assertThat(q.get("status").asString()).isEqualTo(out.isEmpty() ? "approved" : "pending_approval");
        return out;
    }

    @Test
    @DisplayName("a line without a price gets the list price in the quotation's currency, and needs no approval")
    void defaultPrice() {
        ok(200, "PUT", "/crm/config/settings", Map.of("quoteMaxDiscountPercent", 0));
        JsonNode q = ok(201, "POST", "/sales/quotations", body(customer(), "USD", 3700, Map.of("productId", item,
                "quantity", 2)));
        JsonNode line = q.get("lines").get(0);
        assertThat(line.get("unitPrice").asDouble()).isEqualTo(1.351351);
        assertThat(line.get("listPrice").asDouble()).isEqualTo(1.351351);
        assertThat(line.get("priceSource").asString()).isEqualTo("list");
        assertThat(reasons(q)).isEmpty();
    }

    @Test
    @DisplayName("the prices shown while editing are the ones saved, with the rate used")
    void preview() {
        Map<String, Object> ask = body(customer(), "USD", 3700, Map.of("productId", item, "quantity", 1));
        JsonNode shown = ok(200, "POST", "/sales/quotations/resolve-prices", ask);
        assertThat(shown.get("exchangeRate").asDouble()).isEqualTo(3700);
        assertThat(shown.get("lines").get(0).get("unitPrice").asDouble()).isEqualTo(1.351351);
    }

    @Test
    @DisplayName("without a rate in the table a foreign quotation asks for one; with one it is used, also for a stored 1")
    void rateTable() {
        Map<String, Object> none = body(customer(), "XAF", null, Map.of("productId", item, "quantity", 1));
        Res refused = call("POST", "/sales/quotations", none, key(adminToken));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        assertThat(refused.body().get("message").asString()).isEqualTo(
                "There is no exchange rate for XAF to UGX: enter the rate on the quotation");
        none.put("exchangeRate", 1);
        assertThat(call("POST", "/sales/quotations", none, key(adminToken)).status()).isEqualTo(400);
        none.put("exchangeRate", 5);
        JsonNode q = ok(201, "POST", "/sales/quotations", none);
        assertThat(q.get("lines").get(0).get("unitPrice").asDouble()).isEqualTo(1000);
    }

    @Test
    @DisplayName("another currency takes its own rate, not the old currency's; back in the company's currency it is 1")
    void currencyChanged() {
        String id = usd(1, 2).get("id").asString();

        Res refused = call("PUT", "/sales/quotations/" + id, Map.of("currencyCode", "XAF"), key(adminToken));
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(400);
        JsonNode home = ok(200, "PUT", "/sales/quotations/" + id, Map.of("currencyCode", "UGX", "lines", List.of(
                Map.of("productId", item, "quantity", 1))));
        JsonNode line = home.get("lines").get(0);
        assertThat(home.get("exchangeRate").asDouble()).isEqualTo(1);
        assertThat(line.get("unitPrice").asDouble()).isEqualTo(5000);
    }

    @Test
    @DisplayName("a price above the list price is no discount; one 26 % below it is, and says so")
    void discount() {
        assertThat(reasons(usd(1, 100))).isEmpty();
        assertThat(reasons(usd(1, 1))).containsExactly("Discount 26% exceeds the 10% limit");
    }

    @Test
    @DisplayName("the approval amount is in the company's currency: 200 USD is 740,000, over 500,000; 100 USD is not")
    void approvalAmount() {
        ok(200, "PUT", "/crm/config/settings", Map.of("quoteApprovalAmount", 500000));
        assertThat(reasons(usd(2, 100))).containsExactly("Total exceeds the approval amount of 500000");
        assertThat(reasons(usd(1, 100))).isEmpty();
    }

    @Test
    @DisplayName("the credit limit is in the company's currency: 300,000 covers 50 USD (185,000), not 100 USD (370,000)")
    void creditLimit() {
        String buyer = customer();
        jdbc.sql("UPDATE \"Partner\" SET \"creditLimit\" = 300000 WHERE id = ?").param(buyer).update();
        for (double price : new double[] {50, 100}) {
            List<String> why = reasons(ok(201, "POST", "/sales/quotations", body(buyer, "USD", 3700, Map.of("productId", item,
                    "quantity", 1, "unitPrice", price))));
            assertThat(why).as("at " + price).hasSize(price > 80 ? 1 : 0);
        }
    }

    @Test
    @DisplayName("lowest prices are compared, and named, in the quotation's currency")
    void priceLimits() {
        ok(200, "PUT", "/sales/price-limits", Map.of("productId", item, "minPrice", 4625));
        assertThat(reasons(usd(1, 1.3))).isEmpty();
        assertThat(reasons(usd(1, 1.24))).containsExactly("Price of Foreign quote item is below the minimum of 1.25 USD");
    }

    @Test
    @DisplayName("it becomes a sales order at the same price and rate, not an order that is always in the company's currency")
    void conversion() {
        JsonNode q = usd(1, 2);
        assertThat(reasons(q)).isEmpty();
        String path = "/sales/quotations/" + q.get("id").asString() + "/convert";
        Res order = call("POST", path, Map.of("target", "order"), key(adminToken));
        assertThat(order.status()).as(order.raw().body()).isEqualTo(400);
        assertThat(order.body().get("message").asString()).contains("convert it into a sales order");
        Res so = call("POST", path, Map.of("target", "sales_order"), key(adminToken));
        assertThat(so.status()).as(so.raw().body()).isLessThan(300);
        JsonNode made = ok(200, "GET", "/sales/orders/" + so.body().get("convertedId").asString(), null);
        assertThat(made.get("exchangeRate").asDouble()).isEqualTo(3700);
        assertThat(made.get("currencyCode").asString()).isEqualTo("USD");
        assertThat(made.get("total").asDouble()).isEqualTo(2);
    }

    @Test
    @DisplayName("a quotation in the company's currency is judged as before")
    void companyCurrency() {
        JsonNode q = ok(201, "POST", "/sales/quotations", body(customer(), "UGX", null, Map.of("productId", item,
                "quantity", 1, "unitPrice", 4000)));
        assertThat(reasons(q)).containsExactly("Discount 20% exceeds the 10% limit");
    }
}
