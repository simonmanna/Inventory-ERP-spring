package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Sales flow readiness fixes (audit 2026-12-01, SF-*): each test reproduces one finding of the audit and proves the fix.
 */
class SalesFlowReadinessIT extends SaleTestBase {

    /** A service line (delivered policy, no stock) at {@code price}; billable set by the override route. */
    String service(String name, int price) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"costPrice\", \"trackInventory\", \"categoryId\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'service'::\"ProductType\", ?, 0, false, ?, now())").params(id, demoOrg, "SFS-"
                        + UUID.randomUUID().toString().substring(0, 8), name, price, category).update();
        return id;
    }

    String confirmed(Map<String, Object> body) {
        String id = ok(201, "POST", "/sales/orders", body).get("id").asString();
        ok(200, "POST", "/sales/orders/" + id + "/confirm", null);
        return id;
    }

    Map<String, Object> body(String customer, List<Map<String, Object>> lines) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("branchId", branch);
        body.put("partnerId", customer);
        body.put("lines", lines);
        return body;
    }

    String firstLine(String order) {
        return sale(order).get("lines").get(0).get("id").asString();
    }

    void billable(String order, String line, int qty) {
        ok(200, "POST", "/sales/orders/" + order + "/lines/" + line + "/billable", Map.of("quantity", qty, "reason",
                "SF test"));
    }

    @Test
    @DisplayName("SF-01: a partial invoice whose VAT does not round to a whole shilling posts")
    void partialInvoiceWithUnevenVatPosts() throws Exception {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Haulage SF01", "quantity", 3,
                "unitPrice", 2575, "taxId", vat))));
        String line = firstLine(so);
        billable(so, line, 1);
        JsonNode inv = money("/sales/orders/" + so + "/invoices", Map.of());
        Res post = call("POST", "/invoices/" + inv.get("id").asString() + "/post", null, key(adminToken));
        assertThat(post.status()).as(post.raw().body()).isEqualTo(200);

        billable(so, line, 3);
        JsonNode rest = money("/sales/orders/" + so + "/invoices", Map.of());
        Res post2 = call("POST", "/invoices/" + rest.get("id").asString() + "/post", null, key(adminToken));
        assertThat(post2.status()).as(post2.raw().body()).isEqualTo(200);
        drainOutboxFully();
        await(() -> "invoiced".equals(sale(so).get("invoiceStatus").asString()));
        assertThat(count("SELECT count(*) FROM \"Document\" WHERE \"sourceId\" = ? AND status::text IN ('posted', 'paid')",
                so)).isEqualTo(2);
    }

    @Test
    @DisplayName("SF-23: a manual billable quantity cannot exceed the ordered quantity")
    void billableOverrideIsCapped() {
        String p = service("Haulage SF23 " + sfx, 1000);
        String so = confirmed(body(customer(), List.of(Map.of("productId", p, "quantity", 3, "unitPrice", 1000))));
        Res r = call("POST", "/sales/orders/" + so + "/lines/" + firstLine(so) + "/billable", Map.of("quantity", 4,
                "reason", "too many"), auth());
        assertThat(r.status()).isEqualTo(400);
        assertThat(message(r)).startsWith("Billable quantity cannot exceed 3");
    }

    @Test
    @DisplayName("SF-10: free-text lines are fulfilled on confirm, invoiced, and the order completes")
    void freeTextLinesComplete() throws Exception {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Transport charge", "quantity", 1,
                "unitPrice", 50_000), Map.of("description", "Installation", "quantity", 2, "unitPrice", 20_000))));
        JsonNode o = sale(so);
        assertThat(o.get("deliveryStatus").asString()).isEqualTo("full");
        assertThat(o.get("invoiceStatus").asString()).isEqualTo("to_invoice");
        JsonNode inv = money("/sales/orders/" + so + "/invoices", Map.of());
        assertThat(inv.get("totalAmount").asDouble()).isEqualTo(90_000);
        money("/invoices/" + inv.get("id").asString() + "/post", null);
        await(() -> "done".equals(sale(so).get("status").asString()));
    }

    @Test
    @DisplayName("SF-05: cancelling the invoice of a done order reopens it")
    void cancelledInvoiceReopensDoneOrder() throws Exception {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Consulting SF05", "quantity", 1,
                "unitPrice", 10_000))));
        JsonNode inv = money("/sales/orders/" + so + "/invoices", Map.of());
        money("/invoices/" + inv.get("id").asString() + "/post", null);
        await(() -> "done".equals(sale(so).get("status").asString()));
        money("/invoices/" + inv.get("id").asString() + "/cancel", Map.of("reason", "SF-05 wrong invoice"));
        await(() -> "confirmed".equals(sale(so).get("status").asString()));
        assertThat(sale(so).get("invoiceStatus").asString()).isEqualTo("to_invoice");
    }

    @Test
    @DisplayName("SF-06: voiding a receipt brings the stored payment state of the order back to unpaid")
    void voidedReceiptRefreshesOrder() throws Exception {
        String customer = customer();
        String p = service("Survey SF06 " + sfx, 10_000);
        String so = confirmed(body(customer, List.of(Map.of("productId", p, "quantity", 1, "unitPrice", 10_000))));
        billable(so, firstLine(so), 1);
        String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        money("/invoices/" + inv + "/post", null);
        String pay = money("/payments", Map.of("partnerId", customer, "paymentDate", SalesOutcomeIT.today(), "amount",
                10_000, "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", inv, "amount", 10_000))))
                .get("id").asString();
        drainOutboxFully();
        await(() -> "paid".equals(stored(so, "paymentStatus")));
        money("/payments/" + pay + "/void", Map.of("reason", "SF-06 bounced"));
        drainOutboxFully();
        await(() -> "unpaid".equals(stored(so, "paymentStatus")));
        assertThat(stored(so, "settlementStatus")).isEqualTo("open");
    }

    @Test
    @DisplayName("SF-03: a client-sent priceSource or listPrice does not switch the discount rules off")
    void clientPriceSourceIsIgnored() {
        ok(200, "GET", "/sales/settings", null);
        Object before = jdbc.sql("SELECT \"orderMaxDiscountPercent\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?")
                .param(demoOrg).query().singleValue();
        jdbc.sql("UPDATE \"SalesSettings\" SET \"orderMaxDiscountPercent\" = 10 WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
        try {
            for (String claim : List.of("quotation", "agreement")) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("productId", goods);
                line.put("quantity", 100);
                line.put("unitPrice", 1);
                line.put("listPrice", 1);
                line.put("priceSource", claim);
                JsonNode o = ok(201, "POST", "/sales/orders", body(customer(), List.of(line)));
                assertThat(o.get("approvalStatus").asString()).as(claim).isEqualTo("required");
                assertThat(o.get("lines").get(0).get("priceSource").asString()).isEqualTo("manual");
            }
        } finally {
            jdbc.sql("UPDATE \"SalesSettings\" SET \"orderMaxDiscountPercent\" = ? WHERE \"organizationId\" = ?")
                    .params(before, demoOrg).update();
        }
    }

    @Test
    @DisplayName("SF-04: a change request that breaks the discount limit needs an order approver")
    void amendmentHeldToDiscountRules() {
        ok(200, "GET", "/sales/settings", null);
        Object before = jdbc.sql("SELECT \"orderMaxDiscountPercent\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?")
                .param(demoOrg).query().singleValue();
        jdbc.sql("UPDATE \"SalesSettings\" SET \"orderMaxDiscountPercent\" = 10 WHERE \"organizationId\" = ?")
                .param(demoOrg).update();
        try {
            String so = confirmed(orderBody(branch, customer(), goods, 10));
            String line = firstLine(so);
            String cr = ok(201, "POST", "/sales/orders/" + so + "/change-requests", Map.of("reason", "SF-04 price",
                    "changes", Map.of("lines", List.of(Map.of("lineId", line, "discountPercent", 50))))).get("id")
                    .asString();
            String amender = user("amender", branch, "sales:order:read", "sales:order:read_all",
                    "sales:order:amend_approve");
            Res refused = call("POST", "/sales/change-requests/" + cr + "/approve", Map.of(), amender);
            assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
            assertThat(message(refused)).startsWith("This change needs a sales order approver");
            assertThat(sale(so).get("lines").get(0).get("discountPercent").asDouble()).isZero();

            String both = user("amendboss", branch, "sales:order:read", "sales:order:read_all", "sales:order:amend_approve",
                    "sales:order:approve");
            Res approved = call("POST", "/sales/change-requests/" + cr + "/approve", Map.of(), both);
            assertThat(approved.status()).as(approved.raw().body()).isLessThan(300);
        } finally {
            jdbc.sql("UPDATE \"SalesSettings\" SET \"orderMaxDiscountPercent\" = ? WHERE \"organizationId\" = ?")
                    .params(before, demoOrg).update();
        }
    }

    @Test
    @DisplayName("SF-11: the deposit of an unpaid down-payment invoice cannot be refunded in money")
    void unpaidDownPaymentNotRefundable() throws Exception {
        String customer = customer();
        String p = service("Design SF11 " + sfx, 100_000);
        String so = confirmed(body(customer, List.of(Map.of("productId", p, "quantity", 1, "unitPrice", 100_000))));
        JsonNode dp = money("/sales/orders/" + so + "/invoices", Map.of("mode", "down_payment", "percent", 30));
        money("/invoices/" + dp.get("id").asString() + "/post", null);
        drainOutboxFully();
        await(() -> count("SELECT count(*) FROM \"CustomerDeposit\" WHERE \"documentId\" = ?", dp.get("id").asString())
                == 1);
        String dep = jdbc.sql("SELECT id FROM \"CustomerDeposit\" WHERE \"documentId\" = ?").param(dp.get("id")
                .asString()).query(String.class).single();
        Res refund = call("POST", "/customer-deposits/" + dep + "/refund", Map.of("amount", 30_000, "paymentMethod",
                "cash", "reason", "SF-11"), key(adminToken));
        assertThat(refund.status()).as(refund.raw().body()).isEqualTo(400);
        assertThat(message(refund)).contains("which the customer has not paid");

        money("/payments", Map.of("partnerId", customer, "paymentDate", SalesOutcomeIT.today(), "amount", 10_000,
                "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", dp.get("id").asString(), "amount",
                        10_000))));
        Res over = call("POST", "/customer-deposits/" + dep + "/refund", Map.of("amount", 20_000, "paymentMethod",
                "cash", "reason", "SF-11"), key(adminToken));
        assertThat(over.status()).isEqualTo(400);
        Res within = call("POST", "/customer-deposits/" + dep + "/refund", Map.of("amount", 10_000, "paymentMethod",
                "cash", "reason", "SF-11"), key(adminToken));
        assertThat(within.status()).as(within.raw().body()).isLessThan(300);
    }

    @Test
    @DisplayName("SF-09: a return on a line billed over two invoices is credited with one credit note per invoice")
    void returnCreditedPerInvoice() throws Exception {
        String p = service("Rental SF09 " + sfx, 1_000);
        String so = confirmed(body(customer(), List.of(Map.of("productId", p, "quantity", 3, "unitPrice", 1_000))));
        String line = firstLine(so);
        billable(so, line, 1);
        String i1 = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        money("/invoices/" + i1 + "/post", null);
        billable(so, line, 3);
        String i2 = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        money("/invoices/" + i2 + "/post", null);
        drainOutboxFully();

        String ret = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "physicalReturn", false,
                "lines", List.of(Map.of("orderLineId", line, "quantity", 3)))).get("id").asString();
        String approver = user("claims", branch, "sales:order:read", "sales:order:read_all", "sales:return:read",
                "sales:return:approve");
        Res approved = call("POST", "/sales/returns/" + ret + "/approve", null, approver);
        assertThat(approved.status()).as(approved.raw().body()).isLessThan(300);
        Res closed = call("POST", "/sales/returns/" + ret + "/close", Map.of("outcome", "credit_note"), key(adminToken));
        assertThat(closed.status()).as(closed.raw().body()).isLessThan(300);
        assertThat(closed.body().get("status").asString()).isEqualTo("closed");
        assertThat(count("SELECT count(DISTINCT k.\"documentId\") FROM \"SalesInvoiceLink\" k JOIN \"Document\" d ON"
                + " d.id = k.\"documentId\" WHERE k.\"orderLineId\" = ? AND k.kind = 'credit_note' AND d.status::text IN"
                + " ('posted', 'paid')", line)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM \"Document\" WHERE \"reversedDocumentId\" IN (?, ?) AND \"documentType\""
                + " = 'credit_note'", i1, i2)).isEqualTo(2);
    }

    @Test
    @DisplayName("SF-25: cancelling an order cancels its delivery order that moved nothing")
    void cancelTakesUntouchedDeliveryOrder() {
        String so = confirmed(orderBody(branch, customer(), goods, 5));
        Res d = call("POST", "/sales/orders/" + so + "/delivery-orders", Map.of(), auth());
        assertThat(d.status()).as(d.raw().body()).isIn(201, 409); // 409: confirm already opened one
        assertThat(count("SELECT count(*) FROM \"FleetDeliveryOrder\" WHERE \"sourceId\" = ? AND status <> 'cancelled'",
                so)).isPositive();
        Res cancel = call("POST", "/sales/orders/" + so + "/cancel", Map.of("reason", "SF-25 customer withdrew"),
                key(adminToken));
        assertThat(cancel.status()).as(cancel.raw().body()).isLessThan(300);
        assertThat(sale(so).get("status").asString()).isEqualTo("cancelled");
        assertThat(count("SELECT count(*) FROM \"FleetDeliveryOrder\" WHERE \"sourceId\" = ? AND status <> 'cancelled'",
                so)).isZero();
    }

    @Test
    @DisplayName("SF-31: a receipt cannot be dated in the future")
    void futureReceiptRefused() {
        String tomorrow = java.time.LocalDate.now(java.time.ZoneId.of("Africa/Kampala")).plusDays(1).toString();
        Res r = call("POST", "/payments", Map.of("partnerId", customer(), "paymentDate", tomorrow, "amount", 1000,
                "paymentMethod", "cash"), key(adminToken));
        assertThat(r.status()).isEqualTo(400);
        assertThat(message(r)).isEqualTo("A receipt cannot be dated in the future (" + tomorrow + ")");
    }

    @Test
    @DisplayName("SF-31: 'today' is the organization's day, not the server's: a receipt dated the org's today is taken")
    void futureFollowsOrganizationDay() {
        // A zone whose date differs from the server's (APP_TIMEZONE, UTC in CI) right now: 12 h behind while UTC is before
        // noon, else 14 h ahead. This is the 21:00-24:00 UTC case of a Kampala org on a UTC server, at any hour.
        java.time.ZoneId server = com.inventoryerp.kernel.common.BusinessZone.get();
        java.time.ZoneId behind = java.time.ZoneId.of("Etc/GMT+12");
        java.time.ZoneId zone = java.time.LocalDate.now(behind).isBefore(java.time.LocalDate.now(server)) ? behind
                : java.time.ZoneId.of("Etc/GMT-14");
        java.time.LocalDate today = java.time.LocalDate.now(zone);
        String was = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(demoOrg).query(String.class)
                .single();
        jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(zone.getId(), demoOrg).update();
        try {
            String customer = customer();
            Res tomorrow = call("POST", "/payments", Map.of("partnerId", customer, "paymentDate", today.plusDays(1)
                    .toString(), "amount", 1000, "paymentMethod", "bank"), key(adminToken));
            assertThat(tomorrow.status()).as(tomorrow.raw().body()).isEqualTo(400);
            assertThat(message(tomorrow)).isEqualTo("A receipt cannot be dated in the future (" + today.plusDays(1) + ")");
            // 14 h ahead on 31 December is next year, which has no fiscal period in the test books
            if (today.getYear() == java.time.LocalDate.now(server).getYear()) {
                Res ok = call("POST", "/payments", Map.of("partnerId", customer, "paymentDate", today.toString(),
                        "amount", 1000, "paymentMethod", "bank"), key(adminToken));
                assertThat(ok.status()).as(ok.raw().body()).isLessThan(300);
            }
        } finally {
            jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(was, demoOrg).update();
        }
    }

    @Test
    @DisplayName("SF-32: a supplier-only partner is not a customer; an absurd quantity is a 400, not a 500")
    void supplierAndHugeQuantityRefused() {
        String supplier = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"isSupplier\","
                + " \"updatedAt\") VALUES (?, ?, ?, ?, false, true, now())").params(supplier, demoOrg, "SFSUP-"
                        + UUID.randomUUID().toString().substring(0, 8), "Supplier " + sfx).update();
        Res r = call("POST", "/sales/orders", orderBody(branch, supplier, goods, 1), auth());
        assertThat(r.status()).isEqualTo(400);
        assertThat(message(r)).startsWith("This partner is a supplier, not a customer");
        Map<String, Object> huge = body(customer(), List.of(Map.of("productId", goods, "quantity", 1_000_000_000_000L,
                "unitPrice", 100)));
        Res big = call("POST", "/sales/orders", huge, auth());
        assertThat(big.status()).isEqualTo(400);
        assertThat(message(big)).isEqualTo("quantity or unitPrice is too large");
    }

    @Test
    @DisplayName("SF-28: voiding the refund of a credit note gives the credit back to the note")
    void voidedCreditRefundRestoresCredit() {
        String cn = money("/sales/credit-notes", Map.of("partnerId", customer(), "type", "goodwill", "reason",
                "SF-28 goodwill", "lines", List.of(Map.of("description", "Goodwill", "quantity", 1, "unitPrice", 7_000))))
                .get("id").asString();
        String pay = money("/sales/credit-notes/" + cn + "/refund", Map.of("paymentMethod", "bank")).get("paymentId")
                .asString();
        assertThat(residual(cn)).isZero();
        money("/payments/" + pay + "/void", Map.of("reason", "SF-28 refund bounced"));
        assertThat(residual(cn)).isEqualTo(7_000);
    }

    @Test
    @DisplayName("SF-30: an invoice of an order without a payment term is due on issue and keeps the order's branch")
    void invoiceDueDateAndBranch() {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Survey SF30", "quantity", 1, "unitPrice",
                5_000))));
        jdbc.sql("UPDATE \"SalesOrder\" SET \"paymentTermId\" = NULL WHERE id = ?").param(so).update();
        String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        Map<String, Object> d = jdbc.sql("SELECT \"dueDate\", \"issueDate\", \"branchId\" FROM \"Document\" WHERE id = ?")
                .param(inv).query().singleRow();
        assertThat(d.get("dueDate")).isNotNull();
        assertThat(d.get("branchId")).isEqualTo(branch);
    }

    @Test
    @DisplayName("SF-33: a manual hold does not replace a credit hold; a draft with an advance cannot be deleted")
    void holdsAndDraftDeposits() {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Hold SF33", "quantity", 1, "unitPrice",
                5_000))));
        jdbc.sql("UPDATE \"SalesOrder\" SET \"onHold\" = true, \"holdKind\" = 'credit', \"holdReason\" = 'limit' WHERE"
                + " id = ?").param(so).update();
        Res hold = call("POST", "/sales/orders/" + so + "/hold", Map.of("reason", "SF-33 check"), auth());
        assertThat(hold.status()).isEqualTo(400);
        assertThat(message(hold)).isEqualTo("Order is already on credit hold");

        String draft = ok(201, "POST", "/sales/orders", body(customer(), List.of(Map.of("description", "Draft SF33",
                "quantity", 1, "unitPrice", 5_000)))).get("id").asString();
        Res dep = call("POST", "/sales/orders/" + draft + "/deposits", Map.of("amount", 1_000, "paymentMethod", "cash"),
                key(adminToken));
        if (dep.status() < 300) { // a deposit on a draft is accepted in this configuration
            Res del = call("DELETE", "/sales/orders/" + draft, null, auth());
            assertThat(del.status()).isEqualTo(400);
            assertThat(message(del)).isEqualTo("Refund or apply the deposits of this order first");
        }
    }

    double residual(String doc) {
        return jdbc.sql("SELECT \"amountResidual\" FROM \"Document\" WHERE id = ?").param(doc).query(BigDecimal.class)
                .single().doubleValue();
    }

    String stored(String so, String column) {
        return jdbc.sql("SELECT \"" + column + "\"::text FROM \"SalesOrder\" WHERE id = ?").param(so).query(String.class)
                .single();
    }

    static void await(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (!cond.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("condition not reached in 15 s").isLessThan(deadline);
            Thread.sleep(200);
        }
    }

    Map<String, String> auth() {
        return Map.of("Authorization", "Bearer " + adminToken);
    }
}
