package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.PerfNightlyService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * An approved performance result and the documents behind it (docs/spec/performance.md LIF-5), with an invoice and a credit
 * note that are posted through the ordinary routes.
 */
class SalesLateCreditNoteIT extends SaleTestBase {

    static final String CARDS = "/performance/scorecards/";

    @Autowired
    PerfNightlyService nightly;

    void night() {
        TenantContext.run(TenantStore.organization(demoOrg), nightly::run);
    }

    String post(String path, Map<String, Object> body) {
        String id = ok(200, "POST", path, body).get("id").asString();
        ok(200, "POST", path + "/" + id + "/post", null);
        return id;
    }

    String employee(String name, String department, String userId) {
        String id = ok(201, "POST", "/hr/employees", Map.of("firstName", name, "lastName", sfx, "departmentId", department,
                "hireDate", "2020-01-06")).get("id").asString();
        ok(201, "POST", "/hr/employees/" + id + "/link-user", Map.of("userId", userId));
        return id;
    }

    /** Sends the scorecard on and has the department manager approve it. */
    void approved(String id, String command, String approver) {
        int version = ok(200, "GET", CARDS + id, null).get("version").asInt();
        String request = ok(200, "POST", CARDS + id + command, Map.of("version", version)).get("requestId").asString();
        Res r = call("POST", "/approvals/" + request + "/decide", Map.of("status", "approved"), approver);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
    }

    static void num(JsonNode value, String expected) {
        assertThat(value.decimalValue()).isEqualByComparingTo(expected);
    }

    /** What the salesperson report says for the month. */
    BigDecimal reported(LocalDate month, String userId) {
        for (JsonNode r : ok(200, "GET", "/sales/report-center/run/sales-by-salesperson?from=" + month + "&to=" + month
                .plusMonths(1).minusDays(1), null).get("rows")) {
            if (!r.path("k0").isMissingNode() && userId.equals(r.get("k0").asString())) {
                return new BigDecimal(r.get("revenue").asString());
            }
        }
        throw new AssertionError("no sales of this person in the report");
    }

    @Test
    @DisplayName("LIF-5: a credit note posted after closing leaves the approved result as it is and is shown beside it")
    void lateCreditNote() {
        LocalDate month = demoToday().minusMonths(1).withDayOfMonth(1);
        String role = ok(201, "POST", "/roles", Map.of("name", "Own goals " + sfx, "description", "Own goals", "permissions",
                List.of("performance:self"))).get("id").asString();
        String seller = createUser(demoOrg, "late-ann-" + sfx + "@demo.test", "Orders@12345", role);
        String chiefEmail = "late-chief-" + sfx + "@demo.test";
        String chiefUser = createUser(demoOrg, chiefEmail, "Orders@12345", role);
        String chiefToken = login("DEMO", chiefEmail, "Orders@12345");
        String department = ok(201, "POST", "/hr/departments", Map.of("code", "LC" + sfx, "name", "Late " + sfx)).get("id")
                .asString();
        String chief = employee("Chief", department, chiefUser);
        String ann = employee("Ann", department, seller);
        ok(200, "PATCH", "/hr/departments/" + department, Map.of("managerId", chief));

        String customer = partner("Late customer " + sfx, null);
        jdbc.sql("UPDATE \"Partner\" SET \"salespersonId\" = ? WHERE id = ?").params(seller, customer).update();
        String service = ok(201, "POST", "/products", Map.of("code", "LATE-" + sfx, "name", "Survey " + sfx, "productType",
                "service", "salesPrice", 1000, "costPrice", 400, "categoryId", category)).get("id").asString();
        String invoice = post("/invoices", Map.of("partnerId", customer, "issueDate", month.plusDays(4).toString(), "dueDate",
                month.plusDays(34).toString(), "lines", List.of(Map.of("productId", service, "quantity", 10, "unitPrice",
                        1000))));

        String kpi = null;
        for (JsonNode k : ok(200, "GET", "/performance/kpis?pageSize=200", null).get("data")) {
            kpi = "sales.net_sales".equals(k.path("sourceKey").asString()) ? k.get("id").asString() : kpi;
        }
        String id = ok(201, "POST", "/performance/scorecards", Map.of("level", "employee", "ownerId", ann, "periodType",
                "month", "date", month.toString(), "goals", List.of(Map.of("kpiId", kpi, "target", 10000)))).get("id")
                .asString();
        approved(id, "/submit", chiefToken);
        night();
        JsonNode review = ok(200, "GET", CARDS + id, null);
        assertThat(review.get("status").asString()).isEqualTo("review");
        num(review.get("goals").get(0).get("actual"), "10000");
        approved(id, "/evaluation/submit", chiefToken);
        JsonNode closed = ok(200, "GET", CARDS + id, null);
        assertThat(closed.get("status").asString()).isEqualTo("closed");
        num(closed.get("overall"), "100");
        assertThat(reported(month, seller)).isEqualByComparingTo("10000");

        // two of the ten come back in the books of that month, after the result was approved
        post("/credit-notes", Map.of("partnerId", customer, "issueDate", month.plusDays(20).toString(), "reversedDocumentId",
                invoice, "lines", List.of(Map.of("productId", service, "quantity", 2, "unitPrice", 1000))));
        assertThat(reported(month, seller)).isEqualByComparingTo("8000");
        night();
        JsonNode later = ok(200, "GET", CARDS + id, null);
        num(later.get("overall"), "100");
        assertThat(later.get("rating").asString()).isEqualTo(closed.get("rating").asString());
        JsonNode goal = later.get("evaluations").get(0).get("goals").get(0);
        num(goal.get("actual"), "10000");
        num(goal.get("achievement"), "100");
        num(goal.get("now").get("actual"), "8000");
        num(goal.get("now").get("achievement"), "80");
    }
}
