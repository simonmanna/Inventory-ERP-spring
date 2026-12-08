package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Owner decision 2026-12-08: the walk-in customer (Partner code WALKIN, the same row the POS uses) is the default
 * customer of a new Sales Order. Nobody in particular can owe money, so a walk-in order is sold for cash only.
 */
class SalesWalkInCustomerIT extends ApiTestSupport {

    static final String CREDIT_REFUSED = "The walk-in customer cannot buy on credit; set the payment mode to Cash or"
            + " select a named customer";

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    String product;
    String customer;

    @BeforeAll
    void fixtures() {
        product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"costPrice\", \"trackInventory\", \"invoicePolicy\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'service'::\"ProductType\", 500, 0, false, 'ordered', now())").params(product, demoOrg, "WI-"
                        + UUID.randomUUID().toString().substring(0, 8), "Walk-in service " + sfx).update();
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"isCompany\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, true, now())").params(customer, demoOrg, "WIC-" + UUID.randomUUID()
                        .toString().substring(0, 8), "Named customer " + sfx).update();
    }

    String walkIn() {
        return ok(200, "POST", "/sales/orders/walk-in-customer", null).get("id").asString();
    }

    Map<String, Object> order(String partnerId, String mode) {
        return mode == null
                ? Map.of("partnerId", partnerId, "lines", List.of(Map.of("productId", product, "quantity", 1)))
                : Map.of("partnerId", partnerId, "paymentMode", mode, "lines",
                        List.of(Map.of("productId", product, "quantity", 1)));
    }

    @Test
    @DisplayName("the walk-in customer is the POS WALKIN partner, created once and returned on every call")
    void walkInCustomerIsStable() {
        JsonNode first = ok(200, "POST", "/sales/orders/walk-in-customer", null);
        JsonNode again = ok(200, "POST", "/sales/orders/walk-in-customer", null);
        assertThat(first.get("code").asString()).isEqualTo("WALKIN");
        assertThat(first.get("name").asString()).isNotBlank();
        assertThat(again.get("id").asString()).isEqualTo(first.get("id").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE \"organizationId\" = ? AND code = 'WALKIN'")
                .param(demoOrg).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    @DisplayName("a walk-in order without a payment mode is a cash order and can be confirmed")
    void walkInDefaultsToCash() {
        JsonNode o = ok(201, "POST", "/sales/orders", order(walkIn(), null));
        assertThat(o.get("paymentMode").asString()).isEqualTo("cash");
        JsonNode confirmed = ok(200, "POST", "/sales/orders/" + o.get("id").asString() + "/confirm", null);
        assertThat(confirmed.get("status").asString()).isEqualTo("confirmed");
    }

    @Test
    @DisplayName("a credit order for the walk-in customer is refused on create, on edit and on confirm")
    void walkInCreditRefused() {
        String walkIn = walkIn();
        Res created = as("POST", "/sales/orders", order(walkIn, "credit"));
        assertThat(created.status()).as(created.raw().body()).isEqualTo(400);
        assertThat(created.raw().body()).contains(CREDIT_REFUSED);

        // a cash walk-in draft cannot be switched to credit
        JsonNode cash = ok(201, "POST", "/sales/orders", order(walkIn, "cash"));
        Res toCredit = as("PUT", "/sales/orders/" + cash.get("id").asString(), Map.of("paymentMode", "credit"));
        assertThat(toCredit.status()).as(toCredit.raw().body()).isEqualTo(400);
        assertThat(toCredit.raw().body()).contains(CREDIT_REFUSED);

        // a named customer's credit draft cannot be moved to the walk-in customer while it stays on credit
        JsonNode credit = ok(201, "POST", "/sales/orders", order(customer, "credit"));
        Res toWalkIn = as("PUT", "/sales/orders/" + credit.get("id").asString(), Map.of("partnerId", walkIn));
        assertThat(toWalkIn.status()).as(toWalkIn.raw().body()).isEqualTo(400);
        assertThat(toWalkIn.raw().body()).contains(CREDIT_REFUSED);

        // a credit walk-in draft written outside the order screen (e.g. a converted quotation) is not confirmed
        jdbc.sql("UPDATE \"SalesOrder\" SET \"partnerId\" = ? WHERE id = ?").params(walkIn, credit.get("id").asString())
                .update();
        Res confirm = as("POST", "/sales/orders/" + credit.get("id").asString() + "/confirm", null);
        assertThat(confirm.status()).as(confirm.raw().body()).isEqualTo(400);
        assertThat(confirm.raw().body()).contains(CREDIT_REFUSED);
    }

    @Test
    @DisplayName("a named customer keeps credit orders")
    void namedCustomerCredit() {
        JsonNode o = ok(201, "POST", "/sales/orders", order(customer, "credit"));
        assertThat(o.get("paymentMode").asString()).isEqualTo("credit");
    }

    @Test
    @DisplayName("the walk-in customer route needs the sales order write permission")
    void walkInNeedsOrderWrite() {
        String reader = tokenHolding(Permissions.SALES__ORDER_READ);
        assertThat(call("POST", "/sales/orders/walk-in-customer", null, reader).status()).isEqualTo(403);
    }
}
