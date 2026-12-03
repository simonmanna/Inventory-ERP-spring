package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.TestApprovers;
import com.inventoryerp.sales.application.SalesDeliverySource;
import com.inventoryerp.sales.application.SalesEventRetryService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Sales flow readiness, third round (audit 2026-12-01, SF-18 … SF-22, SF-28): events and audit that survive a crash,
 * cash before delivery, second-person controls on credits and returns, and a reversed credit visible on its return.
 */
class SalesFlowControlsIT extends SaleTestBase {

    @Autowired
    SalesEventRetryService retry;

    @Autowired
    SalesDeliverySource source;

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

    @Test
    @DisplayName("SF-18: the invoice event is written with the invoice; a failed projection is retried and repaired")
    void factEventAndRetry() {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Retry SF18", "quantity", 2, "unitPrice",
                1_000))));
        String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        money("/invoices/" + inv + "/post", null);
        assertThat(count("SELECT count(*) FROM \"EventOutbox\" WHERE \"eventName\" = 'invoice.posted' AND"
                + " payload->>'documentId' = ?", inv)).as("committed with the invoice").isEqualTo(1);
        drainOutboxFully();
        JsonNode timeline = ok(200, "GET", "/sales/orders/" + so + "/timeline", null);
        assertThat(timeline.findValuesAsString("entity").stream().anyMatch(e -> e.equalsIgnoreCase("invoice")
                || e.equals("Document"))).as("the invoice's audit rows are on the order's timeline").isTrue();

        // a projection that failed (and left the order behind) is retried by the job, not only by the nightly run
        jdbc.sql("UPDATE \"SalesOrderLine\" SET \"qtyInvoiced\" = 0 WHERE \"orderId\" = ?").param(so).update();
        String row = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"SalesProcessedEvent\" (id, \"organizationId\", \"eventName\", \"sourceType\", \"sourceId\","
                + " payload, status, error) VALUES (?, ?, 'invoice.posted', 'invoice', ?, ?::jsonb, 'failed', 'test')")
                .params(row, demoOrg, inv, "{\"organizationId\":\"" + demoOrg + "\",\"documentId\":\"" + inv + "\"}")
                .update();
        int repaired = asTenant(() -> retry.retryOrg(demoOrg));
        assertThat(repaired).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT status FROM \"SalesProcessedEvent\" WHERE id = ?").param(row).query(String.class)
                .single()).isEqualTo("applied");
        assertThat(jdbc.sql("SELECT sum(\"qtyInvoiced\") FROM \"SalesOrderLine\" WHERE \"orderId\" = ?").param(so)
                .query(BigDecimal.class).single()).isEqualByComparingTo("2");
    }

    @Test
    @DisplayName("SF-19: the audit row commits with the command, cannot be changed, and shows on the order timeline")
    void auditInTransactionAppendOnly() {
        String so = ok(201, "POST", "/sales/orders", body(customer(), List.of(Map.of("description", "Audit SF19",
                "quantity", 1, "unitPrice", 1_000)))).get("id").asString();
        assertThat(count("SELECT count(*) FROM \"AuditLog\" WHERE entity = 'SalesOrder' AND \"entityId\" = ?", so))
                .as("written in the order's transaction, there when the route answers").isPositive();
        assertThatThrownBy(() -> jdbc.sql("UPDATE \"AuditLog\" SET \"entityId\" = 'x' WHERE entity = 'SalesOrder' AND"
                + " \"entityId\" = ?").param(so).update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM \"AuditLog\" WHERE entity = 'SalesOrder' AND \"entityId\" = ?")
                .param(so).update()).hasMessageContaining("append-only");
        JsonNode timeline = ok(200, "GET", "/sales/orders/" + so + "/timeline", null);
        assertThat(timeline.size()).isPositive();
        assertThat(timeline.get(0).get("entity").asString()).isEqualTo("SalesOrder");
    }

    @Test
    @DisplayName("SF-20: with cash before delivery on, an unpaid cash order's goods cannot leave")
    void cashPaidBeforeDelivery() {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Cash SF20", "quantity", 1, "unitPrice",
                5_000))));
        jdbc.sql("UPDATE \"SalesOrder\" SET \"paymentMode\" = 'cash' WHERE id = ?").param(so).update();
        ok(200, "PUT", "/sales/settings", Map.of("cashPaidBeforeDelivery", true));
        try {
            assertThatThrownBy(() -> inTenant(() -> source.assertReleasable(so)))
                    .hasMessageContaining("is a cash sale and must be paid before its goods leave");
        } finally {
            ok(200, "PUT", "/sales/settings", Map.of("cashPaidBeforeDelivery", false));
        }
        inTenant(() -> source.assertReleasable(so)); // setting off: today's behaviour
    }

    @Test
    @DisplayName("SF-21: with the sales_return pair on, the requester of a claim cannot approve it, even when allowed")
    void returnSeparationOfDuties() throws Exception {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Claim SF21", "quantity", 2, "unitPrice",
                1_000))));
        String line = firstLine(so);
        String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        money("/invoices/" + inv + "/post", null);
        drainOutboxFully();
        String ret = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "physicalReturn", false,
                "lines", List.of(Map.of("orderLineId", line, "quantity", 1)))).get("id").asString();
        ok(200, "PUT", "/sales/settings", Map.of("allowSelfApproval", true));
        String rule = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"SodRule\" (id, \"organizationId\", \"pairKey\", \"isActive\") VALUES (?, ?, 'sales_return',"
                + " true) ON CONFLICT (\"organizationId\", \"pairKey\") DO UPDATE SET \"isActive\" = true").params(rule,
                demoOrg).update();
        try {
            Res own = call("POST", "/sales/returns/" + ret + "/approve", null, adminToken);
            assertThat(own.status()).as(own.raw().body()).isEqualTo(403);
            assertThat(message(own)).startsWith("Separation of duties");
            String other = user("claims21", branch, "sales:order:read", "sales:order:read_all", "sales:return:read",
                    "sales:return:approve");
            Res approved = call("POST", "/sales/returns/" + ret + "/approve", null, other);
            assertThat(approved.status()).as(approved.raw().body()).isLessThan(300);
        } finally {
            jdbc.sql("UPDATE \"SodRule\" SET \"isActive\" = false WHERE \"organizationId\" = ? AND \"pairKey\" ="
                    + " 'sales_return'").param(demoOrg).update();
            ok(200, "PUT", "/sales/settings", Map.of("allowSelfApproval", false));
        }
    }

    @Test
    @DisplayName("SF-22: a goodwill credit a credit_note workflow covers waits as a draft, and posts once approved")
    void creditNoteApproval() {
        String wf = ok(201, "POST", "/approval-workflows", Map.of("name", "SF-22 credits " + sfx, "entityType",
                "credit_note", "minAmount", 50_000, "steps", List.of(Map.of("stepOrder", 1, "name", "Credit controller",
                        "approverPermissions", List.of("approvals:decide"), "requiredCount", 1)))).get("id").asString();
        try {
            String customer = customer();
            JsonNode small = money("/sales/credit-notes", Map.of("partnerId", customer, "type", "goodwill", "reason",
                    "SF-22 small", "lines", List.of(Map.of("description", "Goodwill", "quantity", 1, "unitPrice", 1_000))));
            assertThat(small.get("status").asString()).as("below the workflow's band").isEqualTo("posted");

            JsonNode big = money("/sales/credit-notes", Map.of("partnerId", customer, "type", "goodwill", "reason",
                    "SF-22 big", "lines", List.of(Map.of("description", "Goodwill", "quantity", 1, "unitPrice", 90_000))));
            String cn = big.get("id").asString();
            assertThat(big.get("status").asString()).isEqualTo("draft");
            assertThat(big.get("needsApproval").asBoolean()).isTrue();
            String request = big.get("approvalRequestId").asString();
            assertThat(count("SELECT count(*) FROM \"ApprovalRequest\" WHERE id = ? AND \"entityId\" = ? AND \"entityType\""
                    + " = 'credit_note' AND status = 'pending'", request, cn)).as("committed with the draft").isEqualTo(1);

            Res early = call("POST", "/sales/credit-notes/" + cn + "/post", Map.of(), key(adminToken));
            assertThat(early.status()).as(early.raw().body()).isEqualTo(403);

            String approver = TestApprovers.secondAdmin(this);
            Res decided = call("POST", "/approvals/" + request + "/decide", Map.of("status", "approved"), approver);
            assertThat(decided.status()).as(decided.raw().body()).isLessThan(300);
            JsonNode posted = money("/sales/credit-notes/" + cn + "/post", Map.of());
            assertThat(posted.get("status").asString()).isEqualTo("posted");
        } finally {
            ok(200, "DELETE", "/approval-workflows/" + wf, null);
        }
    }

    @Test
    @DisplayName("SF-28: a reversed credit note of a return is visible on the return")
    void reversedReturnCreditVisible() throws Exception {
        String so = confirmed(body(customer(), List.of(Map.of("description", "Return SF28", "quantity", 2, "unitPrice",
                1_000))));
        String line = firstLine(so);
        String inv = money("/sales/orders/" + so + "/invoices", Map.of()).get("id").asString();
        money("/invoices/" + inv + "/post", null);
        drainOutboxFully();
        String ret = ok(201, "POST", "/sales/returns", Map.of("orderId", so, "reason", "damaged", "physicalReturn", false,
                "lines", List.of(Map.of("orderLineId", line, "quantity", 1)))).get("id").asString();
        String approver = user("claims28", branch, "sales:order:read", "sales:order:read_all", "sales:return:read",
                "sales:return:approve");
        assertThat(call("POST", "/sales/returns/" + ret + "/approve", null, approver).status()).isLessThan(300);
        JsonNode closed = call("POST", "/sales/returns/" + ret + "/close", Map.of("outcome", "credit_note"),
                key(adminToken)).body();
        String cn = closed.get("creditNoteId").asString();
        JsonNode before = ok(200, "GET", "/sales/returns/" + ret, null);
        assertThat(before.get("creditReversed").asBoolean()).isFalse();
        money("/credit-notes/" + cn + "/reverse", Map.of("reason", "Raised in error"));
        JsonNode after = ok(200, "GET", "/sales/returns/" + ret, null);
        assertThat(after.get("creditReversed").asBoolean()).isTrue();
        assertThat(after.get("creditNoteNumber").asString()).isNotBlank();
    }
}
