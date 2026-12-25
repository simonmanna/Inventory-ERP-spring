package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.decision.application.DcJobRunner;
import com.inventoryerp.decision.web.DecisionIntelligenceController;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * DC-4 gate (ADR-S107): customer scores reconcile to the invoices and payments behind them, a reorder suggestion is
 * checked by hand, and a draft requisition stays a draft in procurement. Lives in the sales package for the posting
 * fixtures of {@link SaleTestBase}; it reads the Decision Center only through its routes.
 */
class DecisionIntelligenceIT extends SaleTestBase {

    @Autowired
    DcJobRunner runner;

    @Autowired
    CreditService credit;

    @Autowired
    com.inventoryerp.decision.application.DcRetentionService retention;

    final LocalDate today = demoToday();

    String service(String name) {
        return ok(201, "POST", "/products", Map.of("code", "DI-" + UUID.randomUUID().toString().substring(0, 8), "name",
                name, "productType", "service", "salesPrice", 100, "costPrice", 40, "categoryId", category)).get("id")
                .asString();
    }

    String invoice(String customer, String product, int qty, LocalDate issue, LocalDate due) {
        jdbc.sql("UPDATE \"Product\" SET \"invoicePolicy\" = 'ordered' WHERE id = ?").param(product).update();
        String id = ok(200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", issue.toString(), "dueDate",
                due.toString(), "lines", List.of(Map.of("productId", product, "quantity", qty, "unitPrice", 100))))
                .get("id").asString();
        ok(200, "POST", "/invoices/" + id + "/post", null);
        return id;
    }

    void pay(String customer, String invoice, int amount, LocalDate day) {
        money("/payments", Map.of("partnerId", customer, "paymentDate", day.toString(), "amount", amount,
                "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", invoice, "amount", amount))));
    }

    void score() {
        for (int i = 0; i < 20 && runner.runOnce(); i++) {
            // drain the queue
        }
        Res r = call("POST", "/decision/intelligence/runs", null, adminToken);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(202);
        Res again = call("POST", "/decision/intelligence/runs", null, adminToken);
        assertThat(again.status()).isEqualTo(409);
        String id = r.body().get("id").asString();
        for (int i = 0; i < 20 && runner.runOnce(); i++) {
            // run it
        }
        JsonNode job = ok(200, "GET", "/decision/jobs/" + id, null);
        assertThat(job.get("status").asString()).as(job.toString()).isEqualTo("done");
    }

    long booksRows() {
        return count("SELECT (SELECT count(*) FROM \"JournalEntry\") + (SELECT count(*) FROM \"JournalLine\")"
                + " + (SELECT count(*) FROM \"InventoryLedger\") + (SELECT count(*) FROM \"Payment\")");
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    @Test
    @DisplayName("DC-CUS-1..5: a customer's risk points, churn and evidence reconcile to its invoices and payments")
    void customerScore() {
        String customer = customer();
        String p = service("Scored service " + sfx);
        String i1 = invoice(customer, p, 3, today.minusDays(100), today.minusDays(90));
        String i2 = invoice(customer, p, 2, today.minusDays(70), today.minusDays(60));
        String i4 = invoice(customer, p, 4, today.minusDays(50), today.minusDays(20));
        String i3 = invoice(customer, p, 5, today.minusDays(40), today.minusDays(30));
        pay(customer, i1, 300, today.minusDays(80)); // 10 days late
        pay(customer, i2, 200, today.minusDays(60)); // on time
        pay(customer, i3, 500, today.minusDays(10)); // 20 days late
        // a second customer bought 2 and returned 1: its sales are 100, the return lowers them
        String returner = customer();
        String i5 = invoice(returner, p, 2, today.minusDays(30), today);
        String cn = ok(200, "POST", "/credit-notes", Map.of("partnerId", returner, "issueDate", today.minusDays(20)
                .toString(), "reversedDocumentId", i5, "lines", List.of(Map.of("productId", p, "quantity", 1,
                        "unitPrice", 100)))).get("id").asString();
        ok(200, "POST", "/credit-notes/" + cn + "/post", null);
        long books = booksRows();
        score();
        assertThat(booksRows()).as("DC-RULE-1: scoring writes no ledger, stock or payment rows").isEqualTo(books);

        JsonNode c = ok(200, "GET", "/decision/customers/" + customer, null);
        assertThat(c.get("paidInvoices").asInt()).isEqualTo(3);
        // (10 × 300 + 0 × 200 + 20 × 500) ÷ 1 000 = 13.0 days → 10 points; 2 of 3 late → 13; all 400 open is
        // overdue → 20; nothing over 90 days; one earlier invoice only → no trend.
        assertThat(dec(c.get("avgDaysLate"))).isEqualByComparingTo("13.0");
        JsonNode f = c.get("factors");
        assertThat(f.get("pointsAvgDaysLate").asInt()).isEqualTo(10);
        assertThat(f.get("pointsLateShare").asInt()).isEqualTo(13);
        assertThat(f.get("pointsOverdue").asInt()).isEqualTo(20);
        assertThat(f.get("pointsOver90").asInt()).isZero();
        assertThat(f.get("pointsWorsening").asInt()).isZero();
        assertThat(c.get("riskScore").asInt()).isEqualTo(43);
        assertThat(c.get("riskBand").asString()).isEqualTo("medium");
        assertThat(dec(f.get("overdueAmount"))).isEqualByComparingTo("400");
        // purchases on days −100, −70, −50, −40: gaps 30, 20, 10 → median 20; 40 days since → 2.00, slipping
        assertThat(c.get("purchases12m").asInt()).isEqualTo(4);
        assertThat(dec(c.get("revenue12m"))).isEqualByComparingTo("1400");
        assertThat(dec(f.get("medianIntervalDays"))).isEqualByComparingTo("20.0");
        assertThat(f.get("recencyDays").asLong()).isEqualTo(40);
        assertThat(c.get("churnBand").asString()).isEqualTo("slipping");
        // evidence: the late invoices, longest first, and the overdue one
        List<String> late = new ArrayList<>();
        c.get("evidence").get("late").forEach(e -> late.add(e.get("id").asString()));
        assertThat(late).containsExactly(i3, i1);
        assertThat(c.get("evidence").get("overdue").get(0).get("id").asString()).isEqualTo(i4);
        assertThat(c.get("evidence").get("overdue").get(0).get("days").asLong()).isEqualTo(20);
        // exposure is the credit module's own figure
        BigDecimal exposure = asTenant(() -> new BigDecimal(String.valueOf(credit.exposure(customer).get(
                "exposure"))));
        assertThat(dec(c.get("exposure"))).isEqualByComparingTo(exposure);

        assertThat(dec(ok(200, "GET", "/decision/customers/" + returner, null).get("revenue12m")))
                .as("a credit note lowers a customer's sales").isEqualByComparingTo("100");

        JsonNode list = ok(200, "GET", "/decision/customers?band=medium", null);
        assertThat(list.get("customers")).anySatisfy(x -> assertThat(x.get("partnerId").asString())
                .isEqualTo(customer));
        assertThat(call("GET", "/decision/customers/" + UUID.randomUUID(), null, adminToken).status())
                .isEqualTo(404);

        // tenant isolation: another company sees none of DEMO's scores and cannot order DEMO's products
        String code = "dc4-" + UUID.randomUUID().toString().substring(0, 8);
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Other Co", "adminEmail", "owner@" + code + ".test", "adminFirstName", "Owner", "adminPassword",
                "Owner@12345", "timezone", "UTC"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        String other = login(code, "owner@" + code + ".test", "Owner@12345");
        assertThat(call("GET", "/decision/customers/" + customer, null, other).status()).isEqualTo(404);
        JsonNode theirs = call("GET", "/decision/customers", null, other).body();
        assertThat(theirs.get("customers")).isEmpty();
        assertThat(call("GET", "/decision/demand", null, other).body().get("items")).isEmpty();
        assertThat(call("POST", "/decision/demand/requisition", Map.of("lines", List.of(Map.of("productId", p,
                "quantity", 1))), other).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("DC-DEM-1..6: 45 sold in 90 days and 10 on hand → reorder 12; the requisition stays a draft")
    void demandAndRequisition() {
        String p = service("Demand item " + sfx);
        invoice(customer(), p, 45, today, today.plusDays(30));
        jdbc.sql("UPDATE \"Product\" SET \"productType\" = 'stockable' WHERE id = ?").param(p).update();
        jdbc.sql("DELETE FROM \"StockItem\" WHERE \"productId\" = ?").param(p).update(); // exactly 10 on hand
        jdbc.sql("INSERT INTO \"StockItem\" (id, \"organizationId\", \"productId\", \"locationId\", quantity,"
                + " \"updatedAt\") VALUES (?, ?, ?, ?, 10, now())").params(UUID.randomUUID().toString(), demoOrg, p,
                location).update();
        score();

        JsonNode demand = ok(200, "GET", "/decision/demand?status=reorder", null);
        JsonNode row = null;
        for (JsonNode x : demand.get("items")) {
            if (x.get("productId").asString().equals(p)) {
                row = x;
            }
        }
        assertThat(row).as(demand.toString()).isNotNull();
        // 45 ÷ 90 = 0.5 a day; 10 last 20 days (lead time 14: not yet a risk); reorder point 0.5 × 21 = 10.5;
        // order up to 0.5 × (14 + 30) = 22 → 12
        assertThat(dec(row.get("dailyVelocity"))).isEqualByComparingTo("0.5");
        assertThat(dec(row.get("coverDays"))).isEqualByComparingTo("20.0");
        assertThat(row.get("stockOutDate").asString()).isEqualTo(today.plusDays(20).toString());
        assertThat(dec(row.get("reorderPoint"))).isEqualByComparingTo("10.5");
        assertThat(dec(row.get("suggestedQty"))).isEqualByComparingTo("12");
        assertThat(row.get("status").asString()).isEqualTo("reorder");

        Res pr = call("POST", "/decision/demand/requisition", Map.of("lines", List.of(Map.of("productId", p,
                "quantity", 12))), adminToken);
        assertThat(pr.status()).as(pr.raw().body()).isEqualTo(201);
        String prId = pr.body().get("id").asString();
        assertThat(jdbc.sql("SELECT status::text FROM \"PurchaseRequest\" WHERE id = ?").param(prId)
                .query(String.class).single()).as("DC-DEM-6: a draft, for procurement to submit and approve")
                .isEqualTo("draft");
        Map<String, Object> line = jdbc.sql("SELECT \"productId\", quantity, \"demandSource\", \"demandRef\" FROM"
                + " \"PurchaseRequestLine\" WHERE \"purchaseRequestId\" = ?").param(prId).query().singleRow();
        assertThat(line.get("productId")).isEqualTo(p);
        assertThat((BigDecimal) line.get("quantity")).isEqualByComparingTo("12");
        assertThat(line.get("demandSource")).isEqualTo("reorder");
        assertThat(String.valueOf(line.get("demandRef"))).startsWith("decision:");
        assertThat(call("POST", "/decision/demand/requisition", Map.of("lines", List.of()), adminToken).status())
                .isEqualTo(400);
        assertThat(call("POST", "/decision/demand/requisition", Map.of("lines", List.of(Map.of("productId", p,
                "quantity", 0))), adminToken).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("DC-RET-3: old scoring jobs go after 7 days with their rows; the newest finished one always stays")
    void retention() {
        score();
        score();
        List<String> jobs = jdbc.sql("SELECT id FROM \"DcJob\" WHERE \"organizationId\" = ? AND kind = 'scores' AND"
                + " status = 'done' ORDER BY \"finishedAt\" DESC, id DESC").param(demoOrg).query(String.class).list();
        String newest = jobs.get(0);
        String older = jobs.get(1);
        jdbc.sql("UPDATE \"DcJob\" SET \"createdAt\" = now() - interval '400 days' WHERE \"organizationId\" = ? AND"
                + " kind = 'scores'").param(demoOrg).update();
        asTenant(retention::purge);
        assertThat(count("SELECT count(*) FROM \"DcJob\" WHERE id = ?", older)).isZero();
        assertThat(count("SELECT count(*) FROM \"DcItemDemand\" WHERE \"jobId\" = ?", older)).isZero();
        assertThat(count("SELECT count(*) FROM \"DcJob\" WHERE id = ?", newest)).isEqualTo(1);
        assertThat(ok(200, "GET", "/decision/demand", null).get("items")).isNotEmpty();
    }

    @Test
    @DisplayName("Authorization matrix: every demand and customer route refuses a user without the permissions")
    void authorization() {
        assertThat(assertAuthorizationMatrix(DecisionIntelligenceController.class)).isGreaterThanOrEqualTo(1);
    }
}
