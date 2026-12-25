package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.SalesTargetService;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** SG-11 and SG-12: commission spec examples, return, carry-forward, payout gate; targets, alerts, one revenue logic. */
class SalesCommissionTargetIT extends ApiTestSupport {

    @Autowired
    SalesTargetService targets;

    record Person(String id) {}

    String person() {
        String role = jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? LIMIT 1").param(demoOrg).query(String.class).single();
        return createUser(demoOrg, "sg11-" + UUID.randomUUID() + "@demo.test", "Sales@12345", role);
    }

    String product(int price, int cost) {
        return ok(201, "POST", "/products", Map.of("code", "G11-" + UUID.randomUUID(), "name", "SG11 " + UUID.randomUUID(), "productType", "service", "salesPrice", price, "costPrice", cost))
                .get("id").asString();
    }

    String customer(String salesperson) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"salespersonId\", \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, now())")
                .params(id, demoOrg, "G11-" + UUID.randomUUID(), "SG11 " + UUID.randomUUID(), salesperson).update();
        return id;
    }

    String invoice(String partner, String product, double amount, int qty) {
        String inv = ok(200, "POST", "/invoices", Map.of("partnerId", partner, "issueDate", demoToday().toString(), "lines", List.of(Map.of("productId", product, "quantity", qty, "unitPrice", amount / qty))))
                .get("id").asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        return inv;
    }

    String rule(String salesperson, String method, double rate, Map<String, Object> extra) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("name", "SG11 " + UUID.randomUUID(), "salespersonId", salesperson, "basis", "invoiced", "method", method, "rate", rate, "priority", 10));
        b.putAll(extra);
        return ok(201, "POST", "/sales/commissions/rules", b).get("id").asString();
    }

    double previewTotal(String sp) {
        JsonNode s = ok(200, "GET", "/sales/commissions/preview?salespersonId=" + sp, null).get("salespeople");
        for (JsonNode n : s) {
            if (sp.equals(n.get("salespersonId").asString())) {
                return n.get("total").asDouble();
            }
        }
        return 0;
    }

    @Test
    @DisplayName("spec examples: 50M × 2% and 10M gross profit × 10% both give 1M")
    void specExamples() {
        String a = person();
        rule(a, "percent_revenue", 2, Map.of());
        invoice(customer(a), product(1000, 0), 50000000, 1);
        assertThat(previewTotal(a)).isEqualTo(1000000);
        String b = person();
        rule(b, "percent_margin", 10, Map.of());
        invoice(customer(b), product(30000000, 20000000), 30000000, 1);
        assertThat(previewTotal(b)).isEqualTo(1000000);
    }

    @Test
    @DisplayName("marginal tiers, product and customer rules, and splits")
    void tiersAndSplits() {
        String a = person();
        String p = product(100, 0);
        rule(a, "percent_revenue", 0, Map.of("productId", p, "tiers", List.of(Map.of("from", 0, "rate", 1), Map.of("from", 1000, "rate", 2))));
        invoice(customer(a), p, 3000, 1);
        assertThat(previewTotal(a)).as("1% of 1000 + 2% of 2000").isEqualTo(50);
        assertThat(as("POST", "/sales/commissions/rules", Map.of("name", "bad", "rate", 1, "tiers", List.of(Map.of("from", 5, "rate", 1)))).status()).isEqualTo(400);

        String lead = person();
        String helper = person();
        String c = customer(lead);
        rule(lead, "percent_revenue", 10, Map.of("partnerId", c, "splits", List.of(Map.of("salespersonId", helper, "percent", 25))));
        invoice(c, product(100, 0), 1000, 1);
        assertThat(previewTotal(lead)).isEqualTo(75);
        assertThat(previewTotal(helper)).isEqualTo(25);
    }

    @Test
    @DisplayName("collected basis puts the payment on the line; invoiced basis does not pay on an unpaid invoice")
    void collected() {
        String a = person();
        rule(a, "percent_revenue", 10, Map.of("basis", "paid"));
        String c = customer(a);
        String inv = invoice(c, product(100, 0), 1000, 1);
        assertThat(previewTotal(a)).as("nothing collected yet").isZero();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        Res pay = call("POST", "/payments", Map.of("partnerId", c, "paymentDate", demoToday().toString(), "amount", 1000, "paymentMethod", "cash", "allocations",
                List.of(Map.of("documentId", inv, "amount", 1000))), h);
        assertThat(pay.status()).as(pay.raw().body()).isLessThan(300);
        JsonNode lines = ok(200, "GET", "/sales/commissions/preview?salespersonId=" + a, null).get("lines");
        assertThat(lines.get(0).get("amount").asDouble()).isEqualTo(100);
        assertThat(lines.get(0).get("paymentId").asString()).isNotBlank();
    }

    @Test
    @DisplayName("a return reverses; a negative month carries forward; adjustments and disputes; no payout before approval")
    void statements() {
        String a = person();
        rule(a, "percent_revenue", 10, Map.of());
        String c = customer(a);
        String p = product(100, 0);
        invoice(c, p, 1000, 1);
        String month = demoToday().toString().substring(0, 7);
        String st = ok(200, "POST", "/sales/commissions/statements", Map.of("month", month, "salespersonId", a)).get(0).get("id").asString();
        Res paidEarly = call("POST", "/sales/commissions/statements/" + st + "/paid", Map.of(), Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(paidEarly.status()).as("no payout before approval").isEqualTo(400);

        ok(200, "POST", "/sales/commissions/statements/" + st + "/adjustments", Map.of("amount", 5, "reason", "Bonus"));
        JsonNode adjusted = ok(200, "GET", "/sales/commissions/statements/" + st, null);
        assertThat(adjusted.get("total").asDouble()).isEqualTo(105);
        String dispute = ok(200, "POST", "/sales/commissions/statements/" + st + "/disputes", Map.of("reason", "Rate is wrong")).get("disputes").get(0).get("id").asString();
        assertThat(as("POST", "/sales/commissions/statements/" + st + "/approve", Map.of()).status()).as("open dispute").isEqualTo(400);
        ok(200, "POST", "/sales/commissions/disputes/" + dispute + "/resolve", Map.of("resolution", "Rate correct"));

        // A full credit note makes the month negative for a new statement next run.
        JsonNode cn = call("POST", "/sales/credit-notes", Map.of("partnerId", c, "type", "billing_error", "reason", "Return", "lines", List.of(Map.of("productId", p, "quantity", 3, "unitPrice", 1000))),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString())).body();
        assertThat(cn.get("id")).isNotNull();
        JsonNode regenerated = ok(200, "POST", "/sales/commissions/statements", Map.of("month", month, "salespersonId", a)).get(0);
        assertThat(regenerated.get("total").asDouble()).as("1000 − 3000 at 10% + 5").isEqualTo(-195);
        JsonNode approved = ok(200, "POST", "/sales/commissions/statements/" + st + "/approve", Map.of());
        assertThat(approved.get("status").asString()).isEqualTo("approved");
        assertThat(approved.get("payrollInputId").isNull()).isTrue();

        String next = demoToday().plusMonths(1).toString().substring(0, 7);
        JsonNode carried = ok(200, "POST", "/sales/commissions/statements", Map.of("month", next, "salespersonId", a)).get(0);
        assertThat(carried.get("carriedIn").asDouble()).as("the negative carries").isEqualTo(-195);
        assertThat(carried.get("total").asDouble()).isEqualTo(-195);
    }

    @Test
    @DisplayName("Targets tab and report center agree; gross profit, new customers and a quarter period; alerts fire once")
    void targetsAndAlerts() {
        String a = person();
        String c = customer(a);
        invoice(c, product(100, 40), 1000, 10);
        String month = demoToday().toString().substring(0, 7);
        ok(201, "POST", "/sales/targets", Map.of("month", month, "salespersonId", a, "amount", 1000));
        JsonNode tab = ok(200, "GET", "/sales/targets/achievement?month=" + month, null);
        JsonNode mine = null;
        for (JsonNode t : tab) {
            if (a.equals(t.path("salespersonId").asString())) {
                mine = t;
            }
        }
        assertThat(mine).isNotNull();
        assertThat(mine.get("actualAmount").asDouble()).isEqualTo(1000);
        JsonNode report = ok(200, "GET", "/sales/report-center/run/target-vs-actual?salespersonId=" + a + "&from=" + demoToday().withDayOfMonth(1) + "&to=" + demoToday(), null);
        assertThat(report.get("totals").get("actual").asDouble()).isEqualTo(mine.get("actualAmount").asDouble());

        ok(201, "POST", "/sales/targets", Map.of("periodStart", demoToday().withDayOfMonth(1).toString(), "periodType", "quarter", "metric", "gross_profit", "salespersonId", a, "amount", 600));
        ok(201, "POST", "/sales/targets", Map.of("month", month, "metric", "new_customers", "salespersonId", a, "amount", 1));
        assertThat(as("POST", "/sales/targets", Map.of("month", month, "metric", "nope", "amount", 1)).status()).isEqualTo(400);
        JsonNode all = ok(200, "GET", "/sales/targets/achievement?month=" + month, null);
        for (JsonNode t : all) {
            if (a.equals(t.path("salespersonId").asString()) && "gross_profit".equals(t.path("metric").asString())) {
                assertThat(t.get("actualAmount").asDouble()).isEqualTo(600);
            }
            if (a.equals(t.path("salespersonId").asString()) && "new_customers".equals(t.path("metric").asString())) {
                assertThat(t.get("actualAmount").asDouble()).isEqualTo(1);
            }
        }
        int first = TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> targets.runAlerts(demoToday()));
        assertThat(first).isGreaterThan(0);
        int second = TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> targets.runAlerts(demoToday()));
        assertThat(second).as("alerts fire once").isZero();
        JsonNode kpis = ok(200, "GET", "/sales/analytics/kpis", null);
        assertThat(kpis.has("averageOrderValue")).isTrue();
        assertThat(kpis.has("lifetimeValue")).isTrue();
        assertThat(kpis.has("badDebt")).isTrue();
    }

    @Test
    @DisplayName("report center: every target is compared with its own measure, and unlike measures are never added up")
    void targetReportByMeasure() {
        String a = person();
        invoice(customer(a), product(100, 40), 1000, 10);
        invoice(customer(a), product(100, 0), 500, 5);
        LocalDate first = demoToday().withDayOfMonth(1);
        String month = first.toString().substring(0, 7);
        ok(201, "POST", "/sales/targets", Map.of("month", month, "salespersonId", a, "amount", 2000));
        ok(201, "POST", "/sales/targets", Map.of("month", month, "metric", "new_customers", "salespersonId", a, "amount", 4));
        ok(201, "POST", "/sales/targets", Map.of("periodStart", first.toString(), "periodType", "quarter", "metric",
                "gross_profit", "salespersonId", a, "amount", 2200));
        String query = "?salespersonId=" + a + "&from=" + first + "&to=" + demoToday();
        JsonNode r = ok(200, "GET", "/sales/report-center/run/target-vs-actual" + query, null);
        assertThat(r.get("rows").size()).isEqualTo(3);
        assertRow(r, "Revenue", 2000, 1500, 75);
        assertRow(r, "New customers", 4, 2, 50);
        assertRow(r, "Gross profit", 2200, 1100, 50);
        assertThat(r.at("/totals/target").asDouble()).as("money only, not plus 4 customers").isEqualTo(2000);
        assertThat(r.at("/totals/actual").asDouble()).isEqualTo(1500);
        assertThat(r.get("notes").toString()).contains("Totals and chart cover the revenue targets only");

        // the same figures as the Targets tab
        for (JsonNode t : ok(200, "GET", "/sales/targets/achievement?month=" + month, null)) {
            if (a.equals(t.path("salespersonId").asString())) {
                double expected = switch (t.get("metric").asString()) {
                    case "new_customers" -> 2;
                    case "gross_profit" -> 1100;
                    default -> 1500;
                };
                assertThat(t.get("actualAmount").asDouble()).isEqualTo(expected);
            }
        }
        // a plan by month knows no month for the quarter's target, and the budget of sales is money
        JsonNode plan = ok(200, "GET", "/sales/report-center/run/target-achievement" + query, null);
        assertThat(plan.get("rows").size()).isEqualTo(3);
        // both targets of the month are in the plan, the money in its total, and it says so
        JsonNode planned = ok(200, "GET", "/sales/report-center/run/target-planning" + query, null);
        assertThat(planned.get("rows").size()).isEqualTo(2);
        assertThat(planned.at("/totals/total").asDouble()).isEqualTo(2000);
        assertThat(planned.get("notes").toString()).contains("Totals and chart cover the revenue targets only");
    }

    @Test
    @DisplayName("what remains in total: sales above one target make up for another, and the report says so")
    void remainingOfSeveral() {
        String a = person();
        String b = person();
        invoice(customer(a), product(100, 0), 1500, 15);
        invoice(customer(b), product(100, 0), 400, 4);
        String month = demoToday().toString().substring(0, 7);
        for (String who : List.of(a, b)) {
            ok(201, "POST", "/sales/targets", Map.of("month", month, "salespersonId", who, "amount", 1000));
        }
        String query = "/sales/report-center/run/target-achievement?from=" + month + "-01&to=" + demoToday()
                + "&salespersonId=";
        String offset = "sales above one target make up for what is missing on another";
        JsonNode both = ok(200, "GET", query + a + "," + b, null);
        assertThat(both.get("rows").valueStream().map(r -> r.get("remaining").asDouble()).sorted().toList())
                .containsExactly(0d, 600d);
        assertThat(both.at("/totals/remaining").asDouble()).as("2,000 − 1,900").isEqualTo(100);
        assertThat(both.get("notes").toString()).contains(offset);
        JsonNode one = ok(200, "GET", query + b, null);
        assertThat(one.at("/totals/remaining").asDouble()).isEqualTo(600);
        assertThat(one.get("notes").toString()).doesNotContain(offset);
    }

    @Test
    @DisplayName("a target says what the days so far should have brought and whether it is on track, met or missed")
    void targetStatus() {
        String a = person();
        invoice(customer(a), product(100, 0), 1000, 10);
        LocalDate first = demoToday().withDayOfMonth(1);
        LocalDate last = first.plusMonths(1).minusDays(1);
        String month = first.toString().substring(0, 7);
        Map<String, Double> amounts = Map.of("achieved", 1000d, "behind", 100_000_000d);
        amounts.values().forEach(x -> ok(201, "POST", "/sales/targets", Map.of("month", month, "salespersonId", a, "amount", x)));
        ok(201, "POST", "/sales/targets", Map.of("month", first.minusMonths(1).toString().substring(0, 7), "salespersonId", a,
                "amount", 500));
        double passed = (double) demoToday().getDayOfMonth() / last.getDayOfMonth();
        int seen = 0;
        for (JsonNode t : ok(200, "GET", "/sales/targets/achievement?month=" + month, null)) {
            if (a.equals(t.path("salespersonId").asString())) {
                double amount = t.get("amount").asDouble();
                assertThat(t.get("dueAmount").asDouble()).as("due by today").isCloseTo(amount * passed, org.assertj.core.data
                        .Offset.offset(amount * 0.0001 + 0.01));
                assertThat(t.get("status").asString()).isEqualTo(amount == 1000 ? "achieved" : passed == 1 ? "missed" : "behind");
                seen++;
            }
        }
        assertThat(seen).isEqualTo(2);
        JsonNode before = ok(200, "GET", "/sales/targets/achievement?month=" + first.minusMonths(1).toString().substring(0, 7),
                null).valueStream().filter(t -> a.equals(t.path("salespersonId").asString())).findFirst().orElseThrow();
        assertThat(before.get("status").asString()).as("a month that is over").isEqualTo("missed");
        assertThat(before.get("dueAmount").asDouble()).isEqualTo(500);
    }

    @Test
    @DisplayName("targets about the same sales are not added up: a year beside its months, a quarter where nothing else is set")
    void overlappingTargets() {
        String a = person();
        String b = person();
        invoice(customer(a), product(100, 0), 1000, 10);
        invoice(customer(b), product(100, 0), 400, 4);
        LocalDate year = demoToday().withDayOfYear(1);
        String month = demoToday().toString().substring(0, 7);
        LocalDate quarter = demoToday().withDayOfMonth(1).withMonth((demoToday().getMonthValue() - 1) / 3 * 3 + 1);
        ok(201, "POST", "/sales/targets", Map.of("month", month, "salespersonId", a, "amount", 2000));
        ok(201, "POST", "/sales/targets", Map.of("periodStart", year.toString(), "periodType", "year", "salespersonId", a, "amount",
                9000));
        ok(201, "POST", "/sales/targets", Map.of("periodStart", quarter.toString(), "periodType", "quarter", "salespersonId", b,
                "amount", 800));
        String query = "?salespersonId=" + a + "," + b + "&from=" + month + "-01&to=" + demoToday();
        JsonNode people = ok(200, "GET", "/sales/report-center/run/target-achievement" + query, null);
        assertThat(people.get("rows").size()).as("somebody with a quarter's target only is there too").isEqualTo(2);
        assertThat(people.at("/totals/target").asDouble()).as("the month of one, the quarter of the other").isEqualTo(2800);
        assertThat(people.at("/totals/actual").asDouble()).isEqualTo(1400);
        assertThat(people.get("notes").toString()).contains("Targets about the same sales are not added together");
        // the list of targets shows all three and says which of them are in the total
        JsonNode all = ok(200, "GET", "/sales/report-center/run/target-vs-actual" + query, null);
        assertThat(all.get("rows").size()).isEqualTo(3);
        List<String> counted = all.get("rows").valueStream().map(r -> r.get("inTotal").asString() + " " + (long) r.get("target")
                .asDouble()).sorted().toList();
        assertThat(counted.stream().filter(x -> x.startsWith("Yes")).mapToLong(x -> Long.parseLong(x.substring(4))).sum())
                .as("the total is that of the rows marked").isEqualTo((long) all.at("/totals/target").asDouble());
        assertThat(counted).anyMatch(x -> x.startsWith("No"));
        // a month typed as its own dates is that month
        String c = person();
        LocalDate first = demoToday().withDayOfMonth(1);
        ok(201, "POST", "/sales/targets", Map.of("periodStart", first.toString(), "periodType", "month", "periodEnd", first
                .plusMonths(1).minusDays(1).toString(), "salespersonId", c, "amount", 700));
        JsonNode plan = ok(200, "GET", "/sales/report-center/run/target-planning?salespersonId=" + c + "&from=" + first + "&to="
                + demoToday(), null);
        assertThat(plan.at("/totals/total").asDouble()).isEqualTo(700);
        JsonNode budget = ok(200, "GET", "/sales/report-center/run/budget-vs-actual?salespersonId=" + c + "&from=" + first + "&to="
                + demoToday(), null);
        assertThat(budget.at("/totals/budget").asDouble()).isEqualTo(700);
    }

    @Test
    @DisplayName("a target that is moved keeps its kind of period and never ends before it starts")
    void movedTarget() {
        String a = person();
        LocalDate first = demoToday().withDayOfMonth(1);
        String id = ok(201, "POST", "/sales/targets", Map.of("periodStart", first.toString(), "periodType", "month", "periodEnd",
                first.plusMonths(1).minusDays(1).toString(), "salespersonId", a, "amount", 700)).get("id").asString();
        ok(200, "PUT", "/sales/targets/" + id, Map.of("periodStart", first.plusMonths(2).toString()));
        assertThat(ends(id)).as("a month ends by itself").isNull();
        // dates of its own have to be given both
        ok(200, "PUT", "/sales/targets/" + id, Map.of("periodStart", first.toString(), "periodType", "custom", "periodEnd", first
                .plusDays(9).toString()));
        assertThat(ends(id)).isEqualTo(first.plusDays(9));
        Res bad = as("PUT", "/sales/targets/" + id, Map.of("periodStart", first.plusMonths(3).toString()));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.raw().body()).contains("The period end cannot be before its start");
        ok(200, "PUT", "/sales/targets/" + id, Map.of("amount", 900));
        assertThat(ends(id)).as("the amount alone leaves the period").isEqualTo(first.plusDays(9));
    }

    LocalDate ends(String target) {
        return jdbc.sql("SELECT \"periodEnd\" FROM \"SalesTarget\" WHERE id = ?").param(target).query((rs, n) -> java.util.Optional
                .ofNullable(rs.getObject(1, LocalDate.class))).single().orElse(null);
    }

    @Test
    @DisplayName("a target for a category of the till menu names it")
    void menuCategoryTarget() {
        String name = "Drinks " + UUID.randomUUID().toString().substring(0, 6);
        String category = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"MenuCategory\" (id, \"organizationId\", name, \"updatedAt\") VALUES (?, ?, ?, now())").params(
                category, demoOrg, name).update();
        String month = demoToday().toString().substring(0, 7);
        String id = ok(201, "POST", "/sales/targets", Map.of("month", month, "productCategoryId", category, "amount", 10)).get("id")
                .asString();
        assertThat(ok(200, "GET", "/sales/targets/achievement?month=" + month, null).valueStream().filter(t -> id.equals(t.get(
                "id").asString())).findFirst().orElseThrow().get("productCategoryName").asString()).isEqualTo(name + " (menu)");
    }

    JsonNode money(String path, Object body) {
        Res r = call("POST", path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID()
                .toString()));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    String credited(String partner, String product, int qty, int price, String invoice) {
        Map<String, Object> b = new LinkedHashMap<>(Map.of("partnerId", partner, "type", "billing_error", "reason", "Return",
                "lines", List.of(Map.of("productId", product, "quantity", qty, "unitPrice", price))));
        if (invoice != null) {
            b.put("invoiceId", invoice);
        }
        return money("/sales/credit-notes", b).get("id").asString();
    }

    @Test
    @DisplayName("a credit note takes the commission back from whoever earned it, not from the customer's own salesperson")
    void creditOfSomebodyElsesSale() {
        String seller = person();
        String owner = person();
        rule(seller, "percent_revenue", 10, Map.of());
        rule(owner, "percent_revenue", 10, Map.of());
        String p = product(100, 0);
        String c = customer(owner);
        String inv = ok(200, "POST", "/invoices", Map.of("partnerId", c, "issueDate", demoToday().toString(), "salespersonId",
                seller, "lines", List.of(Map.of("productId", p, "quantity", 10, "unitPrice", 100)))).get("id").asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        assertThat(previewTotal(seller)).isEqualTo(100);
        credited(c, p, 4, 100, inv);
        assertThat(previewTotal(seller)).as("of the 600 that stay").isEqualTo(60);
        assertThat(previewTotal(owner)).as("sold nothing, loses nothing").isZero();
    }

    @Test
    @DisplayName("a credit note takes back the commission on the profit it takes back: the cost of work, not of goods the"
            + " customer keeps")
    void profitOfCreditedWork() {
        for (boolean goods : new boolean[] {false, true}) {
            String a = person();
            rule(a, "percent_margin", 10, Map.of());
            String p = product(100, 40);
            jdbc.sql("UPDATE \"Product\" SET \"trackInventory\" = ? WHERE id = ?").params(goods, p).update();
            String c = customer(a);
            String inv = invoice(c, p, 1000, 10);
            assertThat(previewTotal(a)).as("10 % of 1,000 less 10 × 40").isEqualTo(60);
            credited(c, p, 4, 100, inv);
            assertThat(previewTotal(a)).as(goods ? "10 % of 600 less 10 × 40" : "10 % of 600 less 6 × 40").isEqualTo(goods ? 20
                    : 36);
        }
    }

    @Test
    @DisplayName("commission on collected money of an invoice in another currency is worked out at the rate of the invoice")
    void collectedInAnotherCurrency() {
        String a = person();
        rule(a, "percent_revenue", 10, Map.of("basis", "paid"));
        String code;
        do {
            code = "V" + (char) ('A' + (int) (Math.random() * 26)) + (char) ('A' + (int) (Math.random() * 26));
        } while (jdbc.sql("SELECT count(*) FROM \"Currency\" WHERE code = ?").param(code).query(Long.class).single() > 0);
        ok(201, "POST", "/currencies", Map.of("code", code, "symbol", code, "name", "SG11 " + code));
        String base = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(demoOrg).query(String.class)
                .single();
        ok(201, "POST", "/currencies/rates", Map.of("fromCode", code, "toCode", base, "asOf", demoToday().minusDays(1)
                .toString(), "rate", 3800));
        String c = customer(a);
        String inv = ok(200, "POST", "/invoices", Map.of("partnerId", c, "issueDate", demoToday().toString(), "currencyId",
                code, "exchangeRate", 3700, "lines", List.of(Map.of("productId", product(100, 0), "quantity", 1, "unitPrice",
                        100)))).get("id").asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        money("/payments", Map.of("partnerId", c, "paymentDate", demoToday().toString(), "amount", 50, "currencyCode", code,
                "exchangeRate", 3800, "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", inv, "amount", 50))));
        assertThat(previewTotal(a)).as("10 % of 50 at 3,700").isEqualTo(18500);
    }

    @Test
    @DisplayName("commission on collected money counts the cost of a box as that of all its pieces")
    void collectedBoxes() {
        String a = person();
        rule(a, "percent_margin", 10, Map.of("basis", "paid"));
        String p = product(100, 40);
        String[] units = new String[2];
        for (int i = 0; i < 2; i++) {
            units[i] = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                    + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, ?, 'unit', 1, 1, 1, now())").params(units[i], demoOrg,
                            "SG11-" + units[i].substring(0, 8), "SG11 " + i).update();
        }
        jdbc.sql("UPDATE \"Product\" SET \"uomId\" = ? WHERE id = ?").params(units[0], p).update();
        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of(Map.of("uomId", units[1], "factor", 12, "isPurchase", true,
                "isSales", true))));
        String c = customer(a);
        String inv = ok(200, "POST", "/invoices", Map.of("partnerId", c, "issueDate", demoToday().toString(), "lines", List.of(
                Map.of("productId", p, "quantity", 2, "unitPrice", 1000, "uomId", units[1])))).get("id").asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        money("/payments", Map.of("partnerId", c, "paymentDate", demoToday().toString(), "amount", 2000, "paymentMethod",
                "cash", "allocations", List.of(Map.of("documentId", inv, "amount", 2000))));
        assertThat(previewTotal(a)).as("10 % of 2,000 less 24 pieces at 40").isEqualTo(104);
    }

    @Test
    @DisplayName("the commission report of several months is the sum of their statements, tiers starting again each month")
    void monthByMonth() {
        String a = person();
        String p = product(100, 0);
        rule(a, "percent_revenue", 0, Map.of("productId", p, "tiers", List.of(Map.of("from", 0, "rate", 1), Map.of("from", 1000,
                "rate", 2))));
        String c = customer(a);
        LocalDate first = demoToday().withDayOfMonth(1);
        for (LocalDate day : List.of(first.minusMonths(1), first)) {
            String inv = ok(200, "POST", "/invoices", Map.of("partnerId", c, "issueDate", day.toString(), "lines", List.of(Map.of(
                    "productId", p, "quantity", 1, "unitPrice", 3000)))).get("id").asString();
            ok(200, "POST", "/invoices/" + inv + "/post", null);
        }
        double sum = 0;
        for (LocalDate day : List.of(first.minusMonths(1), first)) {
            sum += ok(200, "POST", "/sales/commissions/statements", Map.of("month", day.toString().substring(0, 7),
                    "salespersonId", a)).get(0).get("total").asDouble();
        }
        assertThat(sum).as("twice 1 % of 1,000 and 2 % of 2,000").isEqualTo(100);
        assertThat(ok(200, "GET", "/sales/report-center/run/commissions?salespersonId=" + a + "&from=" + first.minusMonths(1)
                + "&to=" + demoToday(), null).at("/totals/amount").asDouble()).isEqualTo(sum);
        assertThat(ok(200, "GET", "/sales/analytics/profitability?partnerId=" + c + "&from=" + first.minusMonths(1) + "&to="
                + demoToday(), null).toString()).as("what the profit of the customer is charged with").contains("100");
    }

    @Test
    @DisplayName("a draft statement is worked out again when nothing it was made of is left")
    void emptiedDraft() {
        String a = person();
        String p = product(100, 0);
        String id = rule(a, "percent_revenue", 10, Map.of("productId", p));
        invoice(customer(a), p, 1000, 1);
        String month = demoToday().toString().substring(0, 7);
        ok(200, "POST", "/sales/commissions/statements", Map.of("month", month, "salespersonId", a));
        assertThat(statementTotal(a, month)).isEqualTo(100);
        jdbc.sql("UPDATE \"SalesCommissionRule\" SET \"isActive\" = false WHERE id = ?").param(id).update();
        ok(200, "POST", "/sales/commissions/statements", Map.of("month", month)); // everyone's
        assertThat(statementTotal(a, month)).as("the rule is gone, so is the commission").isZero();
    }

    double statementTotal(String salesperson, String month) {
        return jdbc.sql("SELECT total FROM \"CommissionStatement\" WHERE \"salespersonId\" = ? AND to_char(\"periodStart\","
                + " 'YYYY-MM') = ?").params(salesperson, month).query(Double.class).single();
    }

    @Test
    @DisplayName("a commission rule names its product, customer and customer type")
    void ruleNames() {
        String a = person();
        String c = customer(a);
        String p = product(100, 0);
        String id = rule(a, "percent_revenue", 1, Map.of("productId", p, "partnerId", c));
        JsonNode r = ok(200, "GET", "/sales/commissions/rules", null).valueStream().filter(x -> id.equals(x.get("id")
                .asString())).findFirst().orElseThrow();
        assertThat(r.get("productName").asString()).startsWith("SG11 ");
        assertThat(r.get("partnerName").asString()).startsWith("SG11 ");
        assertThat(r.get("partnerCategoryName").isNull()).isTrue();
    }

    static void assertRow(JsonNode report, String measure, double target, double actual, double percent) {
        JsonNode row = report.get("rows").valueStream().filter(x -> measure.equals(x.get("measure").asString()))
                .findFirst().orElseThrow();
        assertThat(row.get("target").asDouble()).as(measure + " target").isEqualTo(target);
        assertThat(row.get("actual").asDouble()).as(measure + " actual").isEqualTo(actual);
        assertThat(row.get("achievement").asDouble()).as(measure + " achieved").isEqualTo(percent);
    }

    @Test
    @DisplayName("an invoice that names an employee counts for the login of that employee, in every sales figure")
    void employeeAsSalesperson() {
        String login = person();
        String name = "Eve" + UUID.randomUUID().toString().substring(0, 6);
        String employee = ok(201, "POST", "/hr/employees", Map.of("firstName", name, "lastName", "Seller")).get("id").asString();
        ok(201, "POST", "/hr/employees/" + employee + "/link-user", Map.of("userId", login));
        String noLogin = ok(201, "POST", "/hr/employees", Map.of("firstName", name, "lastName", "Nologin")).get("id").asString();

        String byEmployee = draft(employee, 700);
        String byLogin = draft(login, 300);
        String without = draft(noLogin, 50);
        assertThat(salesperson(byEmployee)).containsExactly(login, name + " Seller");
        assertThat(salesperson(byLogin)).containsExactly(login, name + " Seller");
        assertThat(salesperson(without)).as("nobody to sign in: the employee stays named").containsExactly(noLogin,
                name + " Nologin");

        String month = demoToday().toString().substring(0, 7);
        ok(201, "POST", "/sales/targets", Map.of("month", month, "salespersonId", login, "amount", 1000));
        JsonNode report = ok(200, "GET", "/sales/report-center/run/target-vs-actual?salespersonId=" + login + "&from="
                + demoToday().withDayOfMonth(1) + "&to=" + demoToday(), null);
        assertRow(report, "Revenue", 1000, 1000, 100);
        JsonNode analysis = ok(200, "GET", "/reports/ar/sales-analysis?groupBy=salesperson", null);
        assertThat(analysis.toString()).contains(name + " Seller", name + " Nologin");
    }

    /** A posted invoice of this amount with this salesperson on the form. */
    String draft(String salesperson, int amount) {
        String inv = ok(200, "POST", "/invoices", Map.of("partnerId", customer(null), "issueDate", demoToday().toString(),
                "salespersonId", salesperson, "lines", List.of(Map.of("productId", product(amount, 0), "quantity", 1,
                        "unitPrice", amount)))).get("id").asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        return inv;
    }

    List<String> salesperson(String invoice) {
        return jdbc.sql("SELECT \"salespersonId\", \"salespersonName\" FROM \"Document\" WHERE id = ?").param(invoice)
                .query((rs, n) -> List.of(rs.getString(1), rs.getString(2))).single();
    }
}
