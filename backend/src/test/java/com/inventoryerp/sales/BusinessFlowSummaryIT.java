package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** {@code GET /reports/flow-summary}: the counts behind the business flow page. */
class BusinessFlowSummaryIT extends SaleTestBase {

    private static final String PATH = "/reports/flow-summary";

    private static final List<String> ALL = List.of("purchaseOrders", "goodsReceipts", "vendorBills", "billsToPay",
            "quotations", "salesOrders", "directSales", "deliveries", "invoices", "invoicesToCollect", "creditNotes",
            "timesheets", "payrollRuns", "payslipsToPay", "expenseClaims", "stockCounts", "bankLines");

    private JsonNode quote(String branchId) {
        return ok(201, "POST", "/sales/quotations", Map.of("partnerId", customer(), "branchId", branchId, "lines",
                List.of(Map.of("productId", goods, "quantity", 1, "unitPrice", 100))));
    }

    private static long quotations(JsonNode summary) {
        return summary.get("counts").get("quotations").asLong();
    }

    /** A user holding only {@code permissions}; returns {id, token}. */
    private String[] person(String name, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, name + " " + sfx, permissions).update();
        String email = name + "-" + sfx + "@demo.test";
        String id = createUser(demoOrg, email, "Flow@12345", role);
        return new String[] {id, login("DEMO", email, "Flow@12345")};
    }

    @Test
    @DisplayName("every step is counted for the admin; a new quotation and a receipt dated today add to their counts")
    void countsFollowTheRecords() {
        JsonNode before = ok(200, "GET", PATH, null);
        assertThat(before.get("counts").propertyNames()).containsExactlyElementsOf(ALL);
        quote(branch);
        String today = LocalDate.now(ZoneId.of("Africa/Kampala")).toString();
        money("/payments", Map.of("partnerId", customer(), "paymentDate", today, "amount", 2500, "paymentMethod",
                "bank"));
        JsonNode after = ok(200, "GET", PATH, null);
        assertThat(quotations(after)).isEqualTo(quotations(before) + 1);
        assertThat(after.get("receiptsToday").get("count").asLong())
                .isEqualTo(before.get("receiptsToday").get("count").asLong() + 1);
        assertThat(new BigDecimal(after.get("receiptsToday").get("amount").asString())
                .subtract(new BigDecimal(before.get("receiptsToday").get("amount").asString())))
                .isEqualByComparingTo("2500");
    }

    @Test
    @DisplayName("a step needs its list permission: a quotation reader sees only quotations; no listed permission is 403")
    void onlyPermittedSteps() {
        String[] reader = person("flow-quotes", Permissions.SALES__QUOTATION_READ);
        Res r = call("GET", PATH, null, reader[1]);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(r.body().get("counts").propertyNames()).containsExactly("quotations");
        assertThat(r.body().has("receiptsToday")).isFalse();

        String[] none = person("flow-none", Permissions.PRODUCTS__VIEW);
        assertThat(call("GET", PATH, null, none[1]).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("a branch-limited user counts only the documents of their branches")
    void branchScope() {
        String other = branch("Flow other " + sfx);
        String[] scoped = person("flow-branch", Permissions.SALES__QUOTATION_READ);
        ok(200, "PUT", "/user-data-scopes/" + scoped[0], Map.of("branchIds", List.of(branch), "locationIds", List.of()));
        long start = quotations(call("GET", PATH, null, scoped[1]).body());
        quote(other);
        assertThat(quotations(call("GET", PATH, null, scoped[1]).body())).isEqualTo(start);
        quote(branch);
        assertThat(quotations(call("GET", PATH, null, scoped[1]).body())).isEqualTo(start + 1);
    }
}
