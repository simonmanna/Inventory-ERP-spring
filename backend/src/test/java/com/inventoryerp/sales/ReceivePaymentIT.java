package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.BusinessZone;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * The requests of the Receive payment form (web {@code /payments/new}): one receipt over several invoices, the rest kept
 * on the customer's account and allocated later, and the refusals the form relies on.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReceivePaymentIT extends SaleTestBase {

    /** A posted credit invoice of {@code qty} × 100 + VAT 18 %. */
    private String invoice(String customer, int qty) {
        Map<String, Object> order = orderBody(branch, customer, goods, qty);
        order.put("locationId", location);
        order.put("paymentMode", "credit");
        JsonNode sale = money("/sales/direct-sales", order);
        assertThat(sale.get("directSale").get("stage").asString()).isEqualTo("done");
        return sale.get("directSale").get("invoiceId").asString();
    }

    private static Map<String, Object> on(String invoiceId, int amount) {
        return Map.of("documentId", invoiceId, "amount", amount);
    }

    private Map<String, Object> receipt(String customer, int amount, List<Map<String, Object>> allocations) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("partnerId", customer);
        b.put("paymentDate", LocalDate.now(BusinessZone.get()).toString());
        b.put("amount", amount);
        b.put("paymentMethod", "cash");
        b.put("allocations", allocations);
        return b;
    }

    /** The API writes amounts as text. */
    private static BigDecimal unapplied(JsonNode payment) {
        return new BigDecimal(payment.get("unallocatedAmount").asString());
    }

    private BigDecimal residual(String invoiceId) {
        return jdbc.sql("SELECT \"amountResidual\" FROM \"Document\" WHERE id = ?").param(invoiceId)
                .query(BigDecimal.class).single();
    }

    @Test
    @DisplayName("one receipt pays an invoice in full and another in part; the form then lists only what is still owed")
    void severalInvoices() {
        String c = customer();
        String first = invoice(c, 1);  // 118
        String second = invoice(c, 2); // 236
        JsonNode p = money("/payments", receipt(c, 200, List.of(on(first, 118), on(second, 82))));

        assertThat(p.get("allocations").size()).isEqualTo(2);
        assertThat(unapplied(p)).isEqualByComparingTo("0");
        assertThat(residual(first)).isEqualByComparingTo("0");
        assertThat(residual(second)).isEqualByComparingTo("154");
        String query = "/invoices?partnerId=" + c + "&status=posted&pageSize=200&paymentStatus=";
        assertThat(ok(200, "GET", query + "unpaid", null).get("data").size()).isZero();
        JsonNode partly = ok(200, "GET", query + "partially_paid", null).get("data");
        assertThat(partly.size()).isEqualTo(1);
        assertThat(partly.get(0).get("id").asString()).isEqualTo(second);
    }

    @Test
    @DisplayName("money over the invoices stays unapplied on the receipt and is allocated to a later invoice")
    void remainderOnAccount() {
        String c = customer();
        String first = invoice(c, 1);
        JsonNode p = money("/payments", receipt(c, 300, List.of(on(first, 118))));
        assertThat(unapplied(p)).isEqualByComparingTo("182");
        assertThat(balance(ledger.mapped("accounts_receivable"), c)).isEqualByComparingTo("-182");

        String later = invoice(c, 1);
        JsonNode after = money("/payments/" + p.get("id").asString() + "/allocations",
                Map.of("allocations", List.of(on(later, 118))));
        assertThat(unapplied(after)).isEqualByComparingTo("64");
        assertThat(residual(later)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a customer without invoices: the whole receipt stays on account")
    void nothingOwed() {
        JsonNode p = money("/payments", receipt(customer(), 500, List.of()));
        assertThat(unapplied(p)).isEqualByComparingTo("500");
    }

    @Test
    @DisplayName("more than an invoice owes, more than was received, a future date and another customer's invoice are"
            + " refused and nothing is kept")
    void refusals() {
        String c = customer();
        String inv = invoice(c, 1);
        String other = invoice(customer(), 1);
        Map<String, Object> future = receipt(c, 118, List.of(on(inv, 118)));
        future.put("paymentDate", LocalDate.now(BusinessZone.get()).plusDays(1).toString());
        for (Map<String, Object> body : List.of(receipt(c, 200, List.of(on(inv, 119))),
                receipt(c, 100, List.of(on(inv, 118))), future, receipt(c, 118, List.of(on(other, 118))))) {
            Res r = call("POST", "/payments", body, key(adminToken));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        }
        assertThat(residual(inv)).isEqualByComparingTo("118");
        assertThat(residual(other)).isEqualByComparingTo("118");
        assertThat(count("SELECT count(*) FROM \"Payment\" WHERE \"partnerId\" = ?", c)).isZero();
    }
}
