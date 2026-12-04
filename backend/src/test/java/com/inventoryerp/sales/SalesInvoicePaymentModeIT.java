package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * An invoice made from a sales order carries the order's cash / credit mode, so the Cash Sales and Credit Sales
 * reports classify it by how the order was sold (it was left empty, which the Credit Sales report counted as credit).
 * The sales order list filters by the same mode.
 */
class SalesInvoicePaymentModeIT extends ApiTestSupport {

    final String sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    String product;
    String customer;

    @BeforeAll
    void fixtures() {
        product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"costPrice\", \"trackInventory\", \"invoicePolicy\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'service'::\"ProductType\", 1000, 0, false, 'ordered', now())").params(product, demoOrg, "PM-"
                        + UUID.randomUUID().toString().substring(0, 8), "Pay mode service " + sfx).update();
        customer = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"isCompany\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, true, true, now())").params(customer, demoOrg, "PMC-" + UUID.randomUUID()
                        .toString().substring(0, 8), "Pay mode customer " + sfx).update();
    }

    Map<String, String> key() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    String order(String mode) {
        String id = ok(201, "POST", "/sales/orders", Map.of("partnerId", customer, "paymentMode", mode, "lines",
                List.of(Map.of("productId", product, "quantity", 2)))).get("id").asString();
        ok(200, "POST", "/sales/orders/" + id + "/confirm", null);
        return id;
    }

    /** Invoices the whole order, posts the invoice and returns its id. */
    String invoice(String so) {
        Res r = call("POST", "/sales/orders/" + so + "/invoices", Map.of("mode", "regular"), key());
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        String id = r.body().get("id").asString();
        Res posted = call("POST", "/invoices/" + id + "/post", null, key());
        assertThat(posted.status()).as(posted.raw().body()).isLessThan(300);
        return id;
    }

    List<String> ids(JsonNode rows) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.get("id").asString()));
        return out;
    }

    List<String> report(String key) {
        LocalDate today = LocalDate.now();
        return ids(ok(200, "GET", "/sales/report-center/run/" + key + "?from=" + today.minusDays(7) + "&to="
                + today.plusDays(1) + "&partnerId=" + customer, null).get("rows"));
    }

    @Test
    @DisplayName("a cash order's invoice is a cash sale and a credit order's invoice a credit sale")
    void invoiceCarriesOrderPaymentMode() {
        String cashInvoice = invoice(order("cash"));
        String creditInvoice = invoice(order("credit"));

        assertThat(ok(200, "GET", "/invoices/" + cashInvoice, null).get("paymentMode").asString()).isEqualTo("cash");
        assertThat(ok(200, "GET", "/invoices/" + creditInvoice, null).get("paymentMode").asString())
                .isEqualTo("credit");

        assertThat(report("cash-sales")).contains(cashInvoice).doesNotContain(creditInvoice);
        assertThat(report("credit-sales")).contains(creditInvoice).doesNotContain(cashInvoice);
    }

    @Test
    @DisplayName("the sales order list filters by cash / credit and refuses any other mode")
    void listFiltersByPaymentMode() {
        String cash = order("cash");
        String credit = order("credit");

        List<String> cashOnly = ids(ok(200, "GET", "/sales/orders?paymentMode=cash&partnerId=" + customer, null)
                .get("data"));
        assertThat(cashOnly).contains(cash).doesNotContain(credit);
        List<String> creditOnly = ids(ok(200, "GET", "/sales/orders?paymentMode=credit&partnerId=" + customer, null)
                .get("data"));
        assertThat(creditOnly).contains(credit).doesNotContain(cash);

        Res bad = call("GET", "/sales/orders?paymentMode=card", null, key());
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.raw().body()).contains("paymentMode must be one of: cash, credit");
    }
}
